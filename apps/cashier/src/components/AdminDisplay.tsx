import { useEffect, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import axios from "axios";
import type {
  ScreenCommandType,
  ScreenDiagnostics,
  ScreenRemoteConfig,
} from "@turnero/shared";
import { api, API_URL, TOKEN_KEY } from "../api";

type ApkState = "idle" | "building" | "ready" | "error";

type ApkStatus = {
  state: ApkState;
  message: string;
  config: { url: string; screen: string };
  startedAt: string | null;
  finishedAt: string | null;
  sizeBytes: number | null;
  file: string | null;
  fileName: string | null;
  log: string[];
};

type CommandSummary = {
  id: string;
  type: ScreenCommandType;
  createdAt: string;
  acked: boolean;
};

type ScreenStatus = {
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
};

type MonitorSnapshot = {
  screens: ScreenStatus[];
  now: string;
  offlineAfterMs: number;
};

const COMMAND_LABELS: Record<ScreenCommandType, string> = {
  reload: "Recargar pantalla",
  clear_cache: "Limpiar caché",
  restart_webview: "Reiniciar WebView",
  set_videos: "Videos",
  set_screen: "Cambiar pantalla",
  set_url: "Cambiar URL",
  open_overlay_settings: "Abrir permiso superposición",
  open_battery_settings: "Abrir ajustes de batería",
  open_home_settings: "Abrir app de inicio",
  update_apk: "Enviar APK al TV",
  exit_kiosk: "Salir de Modo Kiosco",
  enter_kiosk: "Activar Modo Kiosco",
};

function formatUptime(sec: number | null | undefined): string | null {
  if (sec == null || !Number.isFinite(sec)) return null;
  const h = Math.floor(sec / 3600);
  const m = Math.floor((sec % 3600) / 60);
  if (h > 0) return `${h}h ${m}m`;
  return `${m}m`;
}

export function AdminDisplay() {
  const { data, refetch, isFetching } = useQuery<ApkStatus>({
    queryKey: ["apk"],
    queryFn: async () => (await api.get<ApkStatus>("/apk")).data,
    staleTime: 0,
  });

  const monitor = useQuery<MonitorSnapshot>({
    queryKey: ["monitor-screens"],
    queryFn: async () =>
      (await api.get<MonitorSnapshot>("/monitor/screens")).data,
    refetchInterval: 5000,
    staleTime: 0,
  });

  const [url, setUrl] = useState("");
  const [screen, setScreen] = useState("");
  const [loaded, setLoaded] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const [cmdBusy, setCmdBusy] = useState<string | null>(null);
  const [cmdFeedback, setCmdFeedback] = useState<{
    screen: number;
    tone: "ok" | "err";
    text: string;
  } | null>(null);
  const [screenInputs, setScreenInputs] = useState<Record<number, string>>({});
  const [urlInputs, setUrlInputs] = useState<Record<number, string>>({});

  useEffect(() => {
    if (data?.config && !loaded) {
      setUrl(data.config.url);
      setScreen(data.config.screen);
      setLoaded(true);
    }
  }, [data, loaded]);

  // Consulta el estado cada 2 s mientras se construye.
  useEffect(() => {
    if (data?.state !== "building") return;
    const id = window.setInterval(() => void refetch(), 2000);
    return () => window.clearInterval(id);
  }, [data?.state, refetch]);

  const startBuild = async () => {
    if (!url.trim()) {
      setError("Escribe la URL del display antes de generar el APK.");
      return;
    }
    setBusy(true);
    setError(null);
    try {
      await api.post("/apk/build", { url: url.trim(), screen: screen.trim() });
      await refetch();
    } catch (e) {
      setError(
        axios.isAxiosError<{ message?: string | string[] }>(e)
          ? String(e.response?.data?.message ?? "No se pudo iniciar el build.")
          : "No se pudo iniciar el build."
      );
    } finally {
      setBusy(false);
    }
  };

  const saveConfig = async () => {
    setBusy(true);
    setError(null);
    try {
      await api.post("/apk/config", { url: url.trim(), screen: screen.trim() });
      await refetch();
    } catch (e) {
      setError(
        axios.isAxiosError<{ message?: string | string[] }>(e)
          ? String(e.response?.data?.message ?? "No se pudo guardar la configuración.")
          : "No se pudo guardar la configuración."
      );
    } finally {
      setBusy(false);
    }
  };

  const download = () => {
    if (!data?.fileName) {
      setError("Todavia no hay un APK generado. Pulsa \"Generar APK\" primero.");
      return;
    }
    setError(null);
    // Descarga nativa del navegador: evita depender de axios/blobs y funciona
    // al primer clic. El token viaja como parametro porque un enlace no puede
    // enviar la cabecera Authorization.
    const token = localStorage.getItem(TOKEN_KEY);
    const base = API_URL.replace(/\/+$/, "");
    const href = `${base}/apk/download${token ? `?token=${encodeURIComponent(token)}` : ""}`;
    const a = document.createElement("a");
    a.href = href;
    a.download = data.fileName;
    a.rel = "noopener";
    document.body.appendChild(a);
    a.click();
    a.remove();
  };

  const sendCommand = async (
    screenNumber: number,
    body: {
      type: ScreenCommandType;
      videosEnabled?: boolean;
      targetScreen?: number;
      targetUrl?: string;
    }
  ) => {
    const key = `${screenNumber}:${body.type}`;
    setCmdBusy(key);
    setCmdFeedback(null);
    try {
      await api.post(`/monitor/screens/${screenNumber}/command`, body);
      setCmdFeedback({
        screen: screenNumber,
        tone: "ok",
        text: `Comando "${COMMAND_LABELS[body.type]}" enviado a la pantalla ${screenNumber}.`,
      });
      await monitor.refetch();
    } catch (e) {
      const msg = axios.isAxiosError<{ message?: string | string[] }>(e)
        ? Array.isArray(e.response?.data?.message)
          ? e.response?.data?.message.join(" ")
          : String(e.response?.data?.message ?? "No se pudo enviar el comando.")
        : "No se pudo enviar el comando.";
      setCmdFeedback({ screen: screenNumber, tone: "err", text: msg });
    } finally {
      setCmdBusy(null);
    }
  };

  const state = data?.state ?? "idle";
  const building = state === "building";
  const expectedScreen = parseInt(data?.config.screen || "1", 10) || 1;
  const monitorRows: ScreenStatus[] = [...(monitor.data?.screens ?? [])];
  if (!monitorRows.some((item) => item.screen === expectedScreen)) {
    monitorRows.push({
      screen: expectedScreen,
      online: false,
      lastSeen: "",
      secondsAgo: 0,
      source: "",
      version: null,
      ip: null,
      diagnostics: null,
      config: { videosEnabled: true, targetScreen: null, targetUrl: null },
      pendingCount: 0,
      lastCommand: null,
    });
  }
  monitorRows.sort((a, b) => a.screen - b.screen);
  const onlineCount = monitorRows.filter((item) => item.online).length;

  return (
    <div className="mx-auto max-w-4xl p-6">
      <h2 className="text-lg font-semibold text-slate-800">Pantalla (APK)</h2>
      <p className="mt-1 text-sm text-slate-500">
        Genera una APK de la pantalla (navegador WebView) con la URL del display ya
        configurada, revisa el diagnóstico en vivo y envía acciones remotas a cada TV.
      </p>

      <section className="mt-5 rounded-2xl bg-white p-6 shadow-sm ring-1 ring-slate-200">
        <div className="flex flex-wrap items-center justify-between gap-2">
          <h3 className="text-sm font-semibold text-slate-800">
            Pantallas en vivo y control remoto
          </h3>
          <span className="text-xs text-slate-400">
            {monitor.data?.now
              ? `Actualizado ${new Date(monitor.data.now).toLocaleTimeString("es-CO")}`
              : "Sin datos"}
          </span>
        </div>
        <p className="mt-1 text-xs text-slate-500">
          {onlineCount} de {monitorRows.length} online · se considera apagada después de{" "}
          {Math.round((monitor.data?.offlineAfterMs ?? 60_000) / 1000)} s sin señal.
        </p>
        {monitor.isError && (
          <p className="mt-2 text-xs text-red-600">
            No se pudo consultar el monitoreo de pantallas.
          </p>
        )}

        <div className="mt-4 space-y-4">
          {monitorRows.map((item) => {
            const diag = item.diagnostics;
            const isApk = item.source === "apk";
            const uptime = formatUptime(diag?.uptimeSec);
            const ramLow =
              Boolean(diag?.lowMemory) ||
              (diag?.ramFreeMb != null && diag.ramFreeMb < 180);
            const videosOn = item.config.videosEnabled !== false;
            const targetScreenVal =
              screenInputs[item.screen] ??
              String(item.config.targetScreen ?? item.screen);
            const targetUrlVal =
              urlInputs[item.screen] ??
              item.config.targetUrl ??
              diag?.currentUrl ??
              "";

            return (
              <div
                key={item.screen}
                className="space-y-3 rounded-xl border border-slate-200 bg-slate-50/70 p-4 text-xs text-slate-600"
              >
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <div className="flex flex-wrap items-center gap-2">
                    <span className="text-sm font-semibold text-slate-900">
                      Pantalla {item.screen}
                    </span>
                    <span
                      className={`rounded-full px-2 py-0.5 font-semibold ${
                        item.online
                          ? "bg-emerald-100 text-emerald-700"
                          : "bg-red-100 text-red-700"
                      }`}
                    >
                      {item.online ? "Online" : "Offline"}
                    </span>
                    {item.source && (
                      <span className="rounded-full bg-slate-200 px-2 py-0.5 font-medium text-slate-700">
                        {isApk ? "APK" : item.source.toUpperCase()}
                        {item.version ? ` v${item.version}` : ""}
                      </span>
                    )}
                    {uptime && (
                      <span className="text-slate-500">· Activa {uptime}</span>
                    )}
                  </div>
                  <div className="text-slate-500">
                    {item.lastSeen
                      ? `Última señal: ${new Date(item.lastSeen).toLocaleTimeString("es-CO")} (hace ${item.secondsAgo} s)`
                      : "Sin señal registrada"}
                    {item.ip ? ` · ${item.ip}` : ""}
                  </div>
                </div>

                {diag && (
                  <div className="space-y-2 rounded-lg border border-slate-200 bg-white p-3">
                    <div className="flex flex-wrap items-center justify-between gap-2">
                      <span className="font-medium text-slate-700">
                        {diag.deviceModel || "Dispositivo Android"}
                        {diag.androidVersion
                          ? ` · Android ${diag.androidVersion}`
                          : ""}
                        {diag.sdkInt ? ` (API ${diag.sdkInt})` : ""}
                      </span>
                      {diag.ramFreeMb != null && (
                        <span
                          className={`rounded-full px-2 py-0.5 font-semibold ${
                            ramLow
                              ? "bg-red-100 text-red-700"
                              : "bg-emerald-50 text-emerald-700"
                          }`}
                        >
                          RAM libre: {diag.ramFreeMb}
                          {diag.ramTotalMb ? ` / ${diag.ramTotalMb}` : ""} MB
                          {diag.lowMemory ? " (Baja)" : ""}
                        </span>
                      )}
                    </div>

                    <div className="flex flex-wrap gap-1.5">
                      <PermBadge
                        label="Sobre otras apps"
                        ok={diag.canDrawOverlays}
                      />
                      <PermBadge
                        label="Batería sin restricción"
                        ok={diag.ignoringBatteryOptimizations}
                      />
                      <PermBadge
                        label="App de inicio"
                        ok={diag.isDefaultHome}
                        neutralIfFalse
                      />
                      <PermBadge
                        label="Modo Kiosco (Device Owner)"
                        ok={diag.isDeviceOwner}
                        neutralIfFalse
                      />
                      {diag.isDeviceOwner && diag.inLockTaskMode != null && (
                        <span
                          className={`rounded-full px-2 py-0.5 text-[11px] font-medium ring-1 ring-inset ${
                            diag.inLockTaskMode
                              ? "bg-blue-50 text-blue-700 ring-blue-200"
                              : "bg-amber-50 text-amber-700 ring-amber-200"
                          }`}
                        >
                          Lock Task: {diag.inLockTaskMode ? "Activo" : "Pausado"}
                        </span>
                      )}
                    </div>

                    {diag.lastExitReason && (
                      <div className="rounded-lg border border-amber-200 bg-amber-50 p-2.5 text-amber-900">
                        <p className="font-semibold">
                          Último cierre reportado: {diag.lastExitReason}
                          {diag.lastExitRssMb
                            ? ` · RAM usada: ${diag.lastExitRssMb} MB`
                            : ""}
                        </p>
                        {(diag.lastExitDescription || diag.lastExitAt) && (
                          <p className="mt-0.5 text-[11px] text-amber-800">
                            {diag.lastExitDescription}
                            {diag.lastExitDescription && diag.lastExitAt
                              ? " · "
                              : ""}
                            {diag.lastExitAt
                              ? new Date(diag.lastExitAt).toLocaleString("es-CO")
                              : ""}
                          </p>
                        )}
                      </div>
                    )}
                  </div>
                )}

                <div className="flex flex-wrap gap-2">
                  <CmdButton
                    label="Recargar"
                    busy={cmdBusy === `${item.screen}:reload`}
                    disabled={cmdBusy !== null}
                    onClick={() => sendCommand(item.screen, { type: "reload" })}
                  />
                  <CmdButton
                    label="Limpiar caché"
                    busy={cmdBusy === `${item.screen}:clear_cache`}
                    disabled={cmdBusy !== null}
                    onClick={() =>
                      sendCommand(item.screen, { type: "clear_cache" })
                    }
                  />
                  {isApk && (
                    <CmdButton
                      label="Reiniciar WebView"
                      busy={cmdBusy === `${item.screen}:restart_webview`}
                      disabled={cmdBusy !== null}
                      onClick={() =>
                        sendCommand(item.screen, { type: "restart_webview" })
                      }
                    />
                  )}
                  <button
                    type="button"
                    disabled={cmdBusy !== null}
                    onClick={() =>
                      sendCommand(item.screen, {
                        type: "set_videos",
                        videosEnabled: !videosOn,
                      })
                    }
                    className={`rounded-lg border px-2.5 py-1.5 font-semibold transition disabled:opacity-50 ${
                      videosOn
                        ? "border-emerald-300 bg-emerald-50 text-emerald-800 hover:bg-emerald-100"
                        : "border-amber-300 bg-amber-50 text-amber-800 hover:bg-amber-100"
                    }`}
                  >
                    {cmdBusy === `${item.screen}:set_videos`
                      ? "Aplicando..."
                      : videosOn
                        ? "Videos: Activos (clic para pausar)"
                        : "Videos: Pausados (clic para activar)"}
                  </button>
                  {isApk && (
                    <button
                      type="button"
                      disabled={cmdBusy !== null || !data?.fileName}
                      onClick={() =>
                        sendCommand(item.screen, { type: "update_apk" })
                      }
                      className="rounded-lg bg-blue-600 px-3 py-1.5 font-semibold text-white hover:bg-blue-700 disabled:opacity-50"
                      title={
                        data?.fileName
                          ? `Enviar ${data.fileName} al TV`
                          : "Primero genera el APK abajo"
                      }
                    >
                      {cmdBusy === `${item.screen}:update_apk`
                        ? "Enviando APK..."
                        : diag?.isDeviceOwner
                          ? "Actualizar APK (silencioso)"
                          : "Enviar APK al TV"}
                    </button>
                  )}
                </div>

                <details className="rounded-lg border border-slate-200 bg-white p-3">
                  <summary className="cursor-pointer font-semibold text-slate-700">
                    Ajustes remotos en el TV
                  </summary>
                  <div className="mt-3 space-y-3">
                    {isApk && (
                      <div className="flex flex-wrap gap-2">
                        <CmdButton
                          label='Abrir "Sobre otras apps"'
                          busy={
                            cmdBusy === `${item.screen}:open_overlay_settings`
                          }
                          disabled={cmdBusy !== null}
                          onClick={() =>
                            sendCommand(item.screen, {
                              type: "open_overlay_settings",
                            })
                          }
                        />
                        <CmdButton
                          label='Abrir "Batería"'
                          busy={
                            cmdBusy === `${item.screen}:open_battery_settings`
                          }
                          disabled={cmdBusy !== null}
                          onClick={() =>
                            sendCommand(item.screen, {
                              type: "open_battery_settings",
                            })
                          }
                        />
                        <CmdButton
                          label='Abrir "App de inicio"'
                          busy={cmdBusy === `${item.screen}:open_home_settings`}
                          disabled={cmdBusy !== null}
                          onClick={() =>
                            sendCommand(item.screen, {
                              type: "open_home_settings",
                            })
                          }
                        />
                        {diag?.isDeviceOwner && (
                          <CmdButton
                            label={
                              diag.inLockTaskMode
                                ? "Pausar Modo Kiosco"
                                : "Activar Modo Kiosco"
                            }
                            busy={
                              cmdBusy === `${item.screen}:exit_kiosk` ||
                              cmdBusy === `${item.screen}:enter_kiosk`
                            }
                            disabled={cmdBusy !== null}
                            onClick={() =>
                              sendCommand(item.screen, {
                                type: diag.inLockTaskMode
                                  ? "exit_kiosk"
                                  : "enter_kiosk",
                              })
                            }
                          />
                        )}
                      </div>
                    )}

                    <div className="grid gap-2 sm:grid-cols-[120px_auto_1fr_auto_auto] sm:items-center">
                      <input
                        type="number"
                        min={1}
                        max={99}
                        className="input py-1.5 text-xs"
                        value={targetScreenVal}
                        onChange={(e) =>
                          setScreenInputs((prev) => ({
                            ...prev,
                            [item.screen]: e.target.value,
                          }))
                        }
                        placeholder="Pantalla #"
                      />
                      <CmdButton
                        label="Cambiar Nº"
                        busy={cmdBusy === `${item.screen}:set_screen`}
                        disabled={cmdBusy !== null}
                        onClick={() => {
                          const parsed = parseInt(targetScreenVal, 10);
                          if (!Number.isInteger(parsed) || parsed < 1 || parsed > 99) {
                            setCmdFeedback({
                              screen: item.screen,
                              tone: "err",
                              text: "Escribe un numero de pantalla valido (1..99).",
                            });
                            return;
                          }
                          void sendCommand(item.screen, {
                            type: "set_screen",
                            targetScreen: parsed,
                          });
                        }}
                      />
                      <input
                        type="text"
                        className="input py-1.5 text-xs"
                        value={targetUrlVal}
                        onChange={(e) =>
                          setUrlInputs((prev) => ({
                            ...prev,
                            [item.screen]: e.target.value,
                          }))
                        }
                        placeholder="https://turnero.../pantalla/"
                      />
                      <CmdButton
                        label="Cambiar URL"
                        busy={cmdBusy === `${item.screen}:set_url`}
                        disabled={cmdBusy !== null}
                        onClick={() =>
                          sendCommand(item.screen, {
                            type: "set_url",
                            targetUrl: targetUrlVal.trim(),
                          })
                        }
                      />
                      <CmdButton
                        label="URL por defecto"
                        busy={false}
                        disabled={cmdBusy !== null}
                        onClick={() =>
                          sendCommand(item.screen, {
                            type: "set_url",
                            targetUrl: "",
                          })
                        }
                      />
                    </div>
                  </div>
                </details>

                {item.lastCommand && (
                  <p className="text-[11px] text-slate-500">
                    Último comando:{" "}
                    <strong>{COMMAND_LABELS[item.lastCommand.type]}</strong> ·{" "}
                    <span
                      className={
                        item.lastCommand.acked
                          ? "font-semibold text-emerald-700"
                          : "font-semibold text-amber-700"
                      }
                    >
                      {item.lastCommand.acked ? "Ejecutado" : "Pendiente"}
                    </span>{" "}
                    ({new Date(item.lastCommand.createdAt).toLocaleTimeString("es-CO")})
                  </p>
                )}

                {cmdFeedback && cmdFeedback.screen === item.screen && (
                  <p
                    className={`rounded-lg px-2.5 py-1.5 font-medium ${
                      cmdFeedback.tone === "ok"
                        ? "bg-emerald-50 text-emerald-700"
                        : "bg-red-50 text-red-700"
                    }`}
                  >
                    {cmdFeedback.text}
                  </p>
                )}
              </div>
            );
          })}
        </div>
      </section>

      <section className="mt-5 space-y-4 rounded-2xl bg-white p-6 shadow-sm ring-1 ring-slate-200">
        <div className="grid gap-4 sm:grid-cols-[1fr_160px]">
          <div>
            <label className="mb-1 block text-sm font-medium text-slate-600">
              URL del display
            </label>
            <input
              className="input"
              placeholder="http://192.168.1.10:5175/"
              value={url}
              onChange={(e) => setUrl(e.target.value)}
              disabled={building}
            />
          </div>
          <div>
            <label className="mb-1 block text-sm font-medium text-slate-600">
              Pantalla (id)
            </label>
            <input
              className="input"
              placeholder="1"
              value={screen}
              onChange={(e) => setScreen(e.target.value)}
              disabled={building}
            />
          </div>
        </div>
        <p className="text-xs text-slate-400">
          Ej.: <code>http://192.168.1.10:5175/</code> — el id de pantalla agrega{" "}
          <code>?screen=N</code> si lo dejas vacio.
        </p>

        <div className="flex flex-wrap gap-3">
          <button
            onClick={startBuild}
            disabled={busy || building}
            className="rounded-lg bg-blue-600 px-5 py-2.5 font-semibold text-white hover:bg-blue-700 disabled:opacity-60"
          >
            {building ? "Construyendo..." : "Generar APK"}
          </button>
          <button
            onClick={saveConfig}
            disabled={busy || building}
            className="rounded-lg border border-slate-300 px-4 py-2.5 text-sm font-semibold text-slate-700 hover:bg-slate-50 disabled:opacity-60"
          >
            Guardar URL
          </button>
          <button
            onClick={download}
            disabled={!data?.fileName}
            className="rounded-lg bg-emerald-600 px-5 py-2.5 font-semibold text-white hover:bg-emerald-700 disabled:opacity-60"
          >
            Descargar APK
          </button>
        </div>

        {error && <p className="text-sm text-red-600">{error}</p>}

        <div className="rounded-xl border border-slate-200 bg-slate-50 p-4 text-sm text-slate-700">
          <div className="flex items-center gap-2">
            <span className="text-xs font-semibold uppercase tracking-wide text-slate-500">
              Estado:
            </span>
            <StateBadge state={state} />
            {isFetching && state !== "building" && (
              <span className="text-xs text-slate-400">consultando...</span>
            )}
          </div>
          {data?.message && <p className="mt-1 text-slate-600">{data.message}</p>}
          <ul className="mt-2 space-y-0.5 text-xs text-slate-500">
            {data?.startedAt && (
              <li>Inicio: {new Date(data.startedAt).toLocaleString("es-CO")}</li>
            )}
            {data?.finishedAt && <li>Fin: {new Date(data.finishedAt).toLocaleString("es-CO")}</li>}
            {data?.sizeBytes ? (
              <li>Tamano: {(data.sizeBytes / 1024).toFixed(0)} KB</li>
            ) : null}
            {data?.fileName && <li>Archivo: {data.fileName}</li>}
          </ul>
        </div>

        {data?.log?.length ? (
          <details className="rounded-xl border border-slate-200 bg-slate-950 p-3" open={building}>
            <summary className="cursor-pointer text-xs font-semibold uppercase tracking-wide text-slate-400">
              Log del build
            </summary>
            <pre className="mt-2 max-h-72 overflow-auto whitespace-pre-wrap font-mono text-[11px] leading-4 text-slate-200">
              {data.log.join("\n")}
            </pre>
          </details>
        ) : null}

        <div className="rounded-xl border border-amber-200 bg-amber-50 p-4 text-xs text-amber-800">
          <p className="font-semibold">Como instalar</p>
          <ol className="mt-1 list-decimal space-y-1 pl-5">
            <li>Descarga el APK y copialo al TV/Android (USB, correo o red).</li>
            <li>
              En Android: habilita <em>Origenes desconocidos</em> y abre el archivo para
              instalar.
            </li>
            <li>Abre la app "Turnero" — cargara la URL del display en pantalla completa.</li>
            <li>
              En Android TV 10+: en <em>Ajustes → Aplicaciones → Turnero</em> activa{" "}
              <em>Mostrar sobre otras apps</em>, desactiva la optimizacion de bateria y
              desactiva el protector de pantalla (o elige Turnero como app de inicio).
            </li>
          </ol>
          <details className="mt-3 rounded-lg border border-amber-300 bg-white/80 p-3">
            <summary className="cursor-pointer font-semibold text-amber-900">
              Activar Modo Kiosco e instalación silenciosa en TV Box (una sola vez)
            </summary>
            <div className="mt-2 space-y-2 text-[11px] text-slate-700">
              <p>
                Con <strong>Device Owner</strong>, la app queda bloqueada en pantalla
                completa (no se sale al menú) y las actualizaciones desde{" "}
                <em>&quot;Actualizar APK (silencioso)&quot;</em> se instalan solas sin
                tocar el control. El TV Box no debe tener una cuenta Google iniciada al
                ejecutar este paso.
              </p>
              <pre className="overflow-x-auto rounded bg-slate-900 p-2.5 font-mono text-[11px] text-slate-100">
{`adb connect <IP_TV_BOX>:5555
adb install -r turnero.apk
adb shell dpm set-device-owner com.turnero.display/.KioskAdminReceiver
adb shell appops set com.turnero.display SYSTEM_ALERT_WINDOW allow
adb shell dumpsys deviceidle whitelist +com.turnero.display`}
              </pre>
              <p className="text-slate-600">
                Si necesitas salir localmente sin Wi-Fi, presiona <strong>7 veces</strong>{" "}
                rápidas el botón <em>Atrás</em> del control para pausar el Modo Kiosco.
              </p>
            </div>
          </details>
        </div>
      </section>
    </div>
  );
}

function CmdButton({
  label,
  busy,
  disabled,
  onClick,
}: {
  label: string;
  busy: boolean;
  disabled: boolean;
  onClick: () => void;
}) {
  return (
    <button
      type="button"
      disabled={disabled}
      onClick={onClick}
      className="rounded-lg border border-slate-300 bg-white px-2.5 py-1.5 font-semibold text-slate-700 hover:bg-slate-100 disabled:opacity-50"
    >
      {busy ? "Enviando..." : label}
    </button>
  );
}

function PermBadge({
  label,
  ok,
  neutralIfFalse = false,
}: {
  label: string;
  ok: boolean | null | undefined;
  neutralIfFalse?: boolean;
}) {
  if (ok == null) return null;
  const cls = ok
    ? "bg-emerald-50 text-emerald-700 ring-emerald-200"
    : neutralIfFalse
      ? "bg-slate-100 text-slate-600 ring-slate-200"
      : "bg-red-50 text-red-700 ring-red-200";
  return (
    <span className={`rounded-full px-2 py-0.5 text-[11px] font-medium ring-1 ring-inset ${cls}`}>
      {label}: {ok ? "Sí" : neutralIfFalse ? "No" : "Falta"}
    </span>
  );
}

function StateBadge({ state }: { state: ApkState }) {
  const map: Record<ApkState, { label: string; cls: string }> = {
    idle: { label: "Sin generar", cls: "bg-slate-200 text-slate-700" },
    building: { label: "Construyendo", cls: "bg-blue-100 text-blue-700" },
    ready: { label: "Listo para descargar", cls: "bg-emerald-100 text-emerald-700" },
    error: { label: "Error", cls: "bg-red-100 text-red-700" },
  };
  const it = map[state];
  return (
    <span className={`rounded-full px-2 py-0.5 text-xs font-semibold ${it.cls}`}>
      {it.label}
    </span>
  );
}
