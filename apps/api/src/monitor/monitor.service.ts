import { Injectable } from "@nestjs/common";
import { ConfigService } from "@nestjs/config";
import { HeartbeatDto } from "./dto/heartbeat.dto";

interface HeartbeatEntry {
  screen: number;
  source: string;
  version: string | null;
  ip: string | null;
  lastSeenMs: number;
}

export interface ScreenStatus {
  screen: number;
  online: boolean;
  lastSeen: string;
  secondsAgo: number;
  source: string;
  version: string | null;
  ip: string | null;
}

export interface MonitorSnapshot {
  screens: ScreenStatus[];
  now: string;
  offlineAfterMs: number;
}

@Injectable()
export class MonitorService {
  private readonly entries = new Map<number, HeartbeatEntry>();
  private readonly offlineAfterMs: number;

  constructor(config: ConfigService) {
    const configured = Number(config.get("MONITOR_OFFLINE_MS"));
    this.offlineAfterMs =
      Number.isFinite(configured) && configured > 0 ? configured : 60_000;
  }

  heartbeat(dto: HeartbeatDto, ip: string | undefined): ScreenStatus {
    const nowMs = Date.now();
    const entry: HeartbeatEntry = {
      screen: dto.screen ?? 1,
      source: dto.source ?? "web",
      version: dto.version?.trim() || null,
      ip: ip?.trim() || null,
      lastSeenMs: nowMs,
    };
    this.entries.set(entry.screen, entry);
    return this.toStatus(entry, nowMs);
  }

  snapshot(): MonitorSnapshot {
    const nowMs = Date.now();
    const screens = [...this.entries.values()]
      .sort((a, b) => a.screen - b.screen)
      .map((entry) => this.toStatus(entry, nowMs));
    return {
      screens,
      now: new Date(nowMs).toISOString(),
      offlineAfterMs: this.offlineAfterMs,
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
    };
  }
}
