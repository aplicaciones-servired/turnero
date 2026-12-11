import { BadRequestException, Injectable, Logger } from "@nestjs/common";
import { ConfigService } from "@nestjs/config";
import type {
  ScreenCommandType,
  ScreenDiagnostics,
  ScreenRemoteCommand,
  ScreenRemoteConfig,
} from "@turnero/shared";
import { randomBytes, randomUUID } from "node:crypto";
import { existsSync, mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { dirname, resolve } from "node:path";
import { ApkService } from "../apk/apk.service";
import { TurnsGateway } from "../realtime/turns.gateway";
import { HeartbeatDto } from "./dto/heartbeat.dto";
import { ScreenCommandDto } from "./dto/screen-command.dto";

const COMMAND_TTL_MS = 5 * 60_000;
const MAX_PENDING_COMMANDS = 10;
const MAX_RECENT_COMMANDS = 5;
const OTA_TOKEN_TTL_MS = 10 * 60_000;

interface HeartbeatEntry {
  screen: number;
  source: string;
  version: string | null;
  ip: string | null;
  lastSeenMs: number;
  diagnostics: ScreenDiagnostics;
}

export interface CommandSummary {
  id: string;
  type: ScreenCommandType;
  createdAt: string;
  acked: boolean;
}

export interface ScreenStatus {
  screen: number;
  online: boolean;
  lastSeen: string;
  secondsAgo: number;
  source: string;
  version: string | null;
  ip: string | null;
  diagnostics: ScreenDiagnostics | null;
  config: ScreenRemoteConfig;
  pendingCount: number;
  lastCommand: CommandSummary | null;
}

export interface MonitorSnapshot {
  screens: ScreenStatus[];
  now: string;
  offlineAfterMs: number;
}

@Injectable()
export class MonitorService {
  private readonly logger = new Logger("Monitor");
  private readonly entries = new Map<number, HeartbeatEntry>();
  private readonly configs = new Map<number, ScreenRemoteConfig>();
  private readonly pendingCommands = new Map<number, ScreenRemoteCommand[]>();
  private readonly recentCommands = new Map<
    number,
    Array<ScreenRemoteCommand & { acked: boolean }>
  >();
  private readonly otaTokens = new Map<string, number>();
  private readonly offlineAfterMs: number;
  private readonly configFile: string;

  constructor(
    config: ConfigService,
    private readonly apk: ApkService,
    private readonly realtime: TurnsGateway
  ) {
    const configured = Number(config.get("MONITOR_OFFLINE_MS"));
    this.offlineAfterMs =
      Number.isFinite(configured) && configured > 0 ? configured : 60_000;
    this.configFile = resolve(
      __dirname,
      "..",
      "..",
      "..",
      "display-android",
      "dist",
      "monitor-screens.json"
    );
    this.loadConfigs();
  }

  heartbeat(dto: HeartbeatDto, ip: string | undefined) {
    const nowMs = Date.now();
    const screen = dto.screen ?? 1;
    const prev = this.entries.get(screen);
    const diagnostics = this.extractDiagnostics(dto, prev?.diagnostics);

    const entry: HeartbeatEntry = {
      screen,
      source: dto.source ?? "web",
      version: dto.version?.trim() || null,
      ip: ip?.trim() || null,
      lastSeenMs: nowMs,
      diagnostics,
    };
    this.entries.set(screen, entry);

    if (dto.ackIds && dto.ackIds.length > 0) {
      this.acknowledgeCommands(screen, dto.ackIds);
    }

    this.pruneExpiredCommands(screen, nowMs);

    return {
      status: this.toStatus(entry, nowMs),
      config: this.getConfig(screen),
      commands: this.getPending(screen),
    };
  }

  dispatchCommand(screen: number, dto: ScreenCommandDto) {
    if (!Number.isInteger(screen) || screen < 1 || screen > 99) {
      throw new BadRequestException("Numero de pantalla invalido (1..99).");
    }

    const cfg = this.getConfig(screen);
    let payload: ScreenRemoteCommand["payload"] | undefined;

    switch (dto.type) {
      case "set_videos": {
        if (typeof dto.videosEnabled !== "boolean") {
          throw new BadRequestException("videosEnabled es obligatorio para set_videos.");
        }
        const next: ScreenRemoteConfig = { ...cfg, videosEnabled: dto.videosEnabled };
        this.saveConfig(screen, next);
        payload = { videosEnabled: dto.videosEnabled };
        break;
      }
      case "set_screen": {
        if (
          typeof dto.targetScreen !== "number" ||
          !Number.isInteger(dto.targetScreen) ||
          dto.targetScreen < 1 ||
          dto.targetScreen > 99
        ) {
          throw new BadRequestException("targetScreen invalido (1..99).");
        }
        const next: ScreenRemoteConfig = { ...cfg, targetScreen: dto.targetScreen };
        this.saveConfig(screen, next);
        payload = { screen: dto.targetScreen };
        break;
      }
      case "set_url": {
        const trimmed = (dto.targetUrl ?? "").trim();
        if (trimmed && !/^https?:\/\//i.test(trimmed)) {
          throw new BadRequestException("La URL debe iniciar por http:// o https://.");
        }
        const next: ScreenRemoteConfig = { ...cfg, targetUrl: trimmed || null };
        this.saveConfig(screen, next);
        payload = { url: trimmed };
        break;
      }
      case "update_apk": {
        const path = this.apk.apkPath();
        if (!path) {
          throw new BadRequestException("Primero genera un APK antes de enviarlo al TV.");
        }
        this.pruneExpiredOtaTokens();
        const token = randomBytes(24).toString("hex");
        this.otaTokens.set(token, Date.now() + OTA_TOKEN_TTL_MS);
        payload = { downloadUrl: `/api/monitor/apk/${token}` };
        break;
      }
      default:
        break;
    }

    const command: ScreenRemoteCommand = {
      id: randomUUID(),
      screen,
      type: dto.type,
      ...(payload ? { payload } : {}),
      createdAt: new Date().toISOString(),
    };

    const nowMs = Date.now();
    this.pruneExpiredCommands(screen, nowMs);

    const pending = [...(this.pendingCommands.get(screen) ?? []), command];
    if (pending.length > MAX_PENDING_COMMANDS) {
      pending.splice(0, pending.length - MAX_PENDING_COMMANDS);
    }
    this.pendingCommands.set(screen, pending);

    const recent = [...(this.recentCommands.get(screen) ?? []), { ...command, acked: false }];
    if (recent.length > MAX_RECENT_COMMANDS) {
      recent.splice(0, recent.length - MAX_RECENT_COMMANDS);
    }
    this.recentCommands.set(screen, recent);

    this.realtime.emitScreenCommand(command);

    return {
      command,
      config: this.getConfig(screen),
    };
  }

  validateOtaToken(token: string): boolean {
    const clean = (token ?? "").trim();
    if (!clean) return false;
    this.pruneExpiredOtaTokens();
    const expiresAt = this.otaTokens.get(clean);
    return expiresAt !== undefined && expiresAt >= Date.now();
  }

  snapshot(): MonitorSnapshot {
    const nowMs = Date.now();
    const screenNumbers = new Set<number>([
      ...this.entries.keys(),
      ...this.configs.keys(),
    ]);

    const screens = [...screenNumbers]
      .sort((a, b) => a - b)
      .map((screen) => {
        this.pruneExpiredCommands(screen, nowMs);
        const entry = this.entries.get(screen);
        if (entry) {
          return this.toStatus(entry, nowMs);
        }
        return {
          screen,
          online: false,
          lastSeen: "",
          secondsAgo: 0,
          source: "",
          version: null,
          ip: null,
          diagnostics: null,
          config: this.getConfig(screen),
          pendingCount: this.getPending(screen).length,
          lastCommand: this.getLastCommand(screen),
        };
      });

    return {
      screens,
      now: new Date(nowMs).toISOString(),
      offlineAfterMs: this.offlineAfterMs,
    };
  }

  private getConfig(screen: number): ScreenRemoteConfig {
    return (
      this.configs.get(screen) ?? {
        videosEnabled: true,
        targetScreen: null,
        targetUrl: null,
      }
    );
  }

  private saveConfig(screen: number, next: ScreenRemoteConfig): void {
    this.configs.set(screen, next);
    try {
      mkdirSync(dirname(this.configFile), { recursive: true });
      const data: Record<string, ScreenRemoteConfig> = {};
      for (const [key, value] of this.configs.entries()) {
        data[String(key)] = value;
      }
      writeFileSync(this.configFile, JSON.stringify(data, null, 2), "utf8");
    } catch (err) {
      this.logger.warn(`No se pudo guardar config remota: ${(err as Error).message}`);
    }
  }

  private loadConfigs(): void {
    try {
      if (!existsSync(this.configFile)) return;
      const raw = JSON.parse(readFileSync(this.configFile, "utf8")) as Record<
        string,
        Partial<ScreenRemoteConfig>
      >;
      for (const [key, val] of Object.entries(raw)) {
        const screen = Number(key);
        if (!Number.isInteger(screen) || screen < 1 || screen > 99) continue;
        this.configs.set(screen, {
          videosEnabled: val.videosEnabled !== false,
          targetScreen:
            typeof val.targetScreen === "number" && Number.isInteger(val.targetScreen)
              ? val.targetScreen
              : null,
          targetUrl: typeof val.targetUrl === "string" && val.targetUrl ? val.targetUrl : null,
        });
      }
    } catch (err) {
      this.logger.warn(`No se pudo leer config remota: ${(err as Error).message}`);
    }
  }

  private extractDiagnostics(
    dto: HeartbeatDto,
    prev?: ScreenDiagnostics
  ): ScreenDiagnostics {
    return {
      versionCode: dto.versionCode ?? prev?.versionCode ?? null,
      androidVersion: dto.androidVersion ?? prev?.androidVersion ?? null,
      sdkInt: dto.sdkInt ?? prev?.sdkInt ?? null,
      deviceModel: dto.deviceModel ?? prev?.deviceModel ?? null,
      ramFreeMb: dto.ramFreeMb ?? prev?.ramFreeMb ?? null,
      ramTotalMb: dto.ramTotalMb ?? prev?.ramTotalMb ?? null,
      lowMemory: dto.lowMemory ?? prev?.lowMemory ?? null,
      canDrawOverlays: dto.canDrawOverlays ?? prev?.canDrawOverlays ?? null,
      ignoringBatteryOptimizations:
        dto.ignoringBatteryOptimizations ?? prev?.ignoringBatteryOptimizations ?? null,
      isDefaultHome: dto.isDefaultHome ?? prev?.isDefaultHome ?? null,
      isDeviceOwner: dto.isDeviceOwner ?? prev?.isDeviceOwner ?? null,
      inLockTaskMode: dto.inLockTaskMode ?? prev?.inLockTaskMode ?? null,
      uptimeSec: dto.uptimeSec ?? prev?.uptimeSec ?? null,
      lastExitReason: dto.lastExitReason ?? prev?.lastExitReason ?? null,
      lastExitDescription: dto.lastExitDescription ?? prev?.lastExitDescription ?? null,
      lastExitAt: dto.lastExitAt ?? prev?.lastExitAt ?? null,
      lastExitRssMb: dto.lastExitRssMb ?? prev?.lastExitRssMb ?? null,
      videosEnabled: dto.videosEnabled ?? prev?.videosEnabled ?? null,
      currentUrl: dto.currentUrl ?? prev?.currentUrl ?? null,
    };
  }

  private acknowledgeCommands(screen: number, ackIds: string[]): void {
    const ackSet = new Set(ackIds);
    const pending = this.pendingCommands.get(screen);
    if (pending) {
      this.pendingCommands.set(
        screen,
        pending.filter((cmd) => !ackSet.has(cmd.id))
      );
    }
    const recent = this.recentCommands.get(screen);
    if (recent) {
      for (const item of recent) {
        if (ackSet.has(item.id)) item.acked = true;
      }
    }
  }

  private pruneExpiredCommands(screen: number, nowMs: number): void {
    const pending = this.pendingCommands.get(screen);
    if (!pending || pending.length === 0) return;
    const filtered = pending.filter((cmd) => {
      const created = Date.parse(cmd.createdAt);
      return Number.isFinite(created) && nowMs - created <= COMMAND_TTL_MS;
    });
    this.pendingCommands.set(screen, filtered);
  }

  private pruneExpiredOtaTokens(): void {
    const nowMs = Date.now();
    for (const [token, expiresAt] of this.otaTokens.entries()) {
      if (expiresAt < nowMs) this.otaTokens.delete(token);
    }
  }

  private getPending(screen: number): ScreenRemoteCommand[] {
    return this.pendingCommands.get(screen) ?? [];
  }

  private getLastCommand(screen: number): CommandSummary | null {
    const recent = this.recentCommands.get(screen);
    if (!recent || recent.length === 0) return null;
    const last = recent[recent.length - 1];
    return {
      id: last.id,
      type: last.type,
      createdAt: last.createdAt,
      acked: last.acked,
    };
  }

  private toStatus(entry: HeartbeatEntry, nowMs: number): ScreenStatus {
    const ageMs = Math.max(0, nowMs - entry.lastSeenMs);
    return {
      screen: entry.screen,
      online: ageMs <= this.offlineAfterMs,
      lastSeen: new Date(entry.lastSeenMs).toISOString(),
      secondsAgo: Math.floor(ageMs / 1000),
      source: entry.source,
      version: entry.version,
      ip: entry.ip,
      diagnostics: entry.diagnostics,
      config: this.getConfig(entry.screen),
      pendingCount: this.getPending(entry.screen).length,
      lastCommand: this.getLastCommand(entry.screen),
    };
  }
}
