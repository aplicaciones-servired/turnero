package com.turnero.display;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlarmManager;
import android.app.ApplicationExitInfo;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ComponentCallbacks2;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.media.ToneGenerator;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

public class MainActivity extends Activity {

    /** Reintento corto: sirve para cuando la red aun no estaba lista. */
    private static final long REINTENTO_MS = 4000L;
    /** Vigilancia: si la pagina no quedo cargada, vuelve a intentarlo. */
    private static final long VIGILANCIA_MS = 30000L;
    /** Pausa extra antes de arrancar: le da tiempo al WiFi a asociarse. */
    private static final long ARRANQUE_MS = 1500L;
    /** Espera antes de recrear la pantalla si Android mato el motor del WebView. */
    private static final long RECUPERACION_MS = 2000L;
    /** Latido para el servicio de vigilancia (proceso aparte). */
    private static final long LATIDO_MS = 15000L;
    /** Recarga periodica del WebView cada 4 horas para liberar memoria acumulada. */
    private static final long RECARGA_MS = 4L * 60L * 60L * 1000L;
    /** Dead-man's switch: se reprograma cada 15s en primer plano; solo dispara si el proceso muere o se congela. */
    private static final long ALARMA_DEADMAN_MS = 2L * 60L * 1000L;
    /** Alarma corta cuando la app pasa a segundo plano (p. ej. protector de pantalla o launcher). */
    private static final long ALARMA_BG_MS = 75000L;
    /** Alarma inmediata tras una excepcion no capturada. */
    private static final long ALARMA_CRASH_MS = 3000L;
    private static final int ALARMA_ID = 7102;
    private static final int NOTIFICACION_RECUPERACION_ID = 7104;
    private static final String ARCHIVO_LATIDO = "turnero_latido.txt";
    private static final String PREFS_REMOTO = "turnero_remote";
    private static final String KEY_OVERRIDE_URL = "override_url";
    private static final String KEY_OVERRIDE_SCREEN = "override_screen";
    private static final String KEY_VIDEOS_ENABLED = "videos_enabled";
    private static final String KEY_LAST_EXIT_REASON = "last_exit_reason";
    private static final String KEY_LAST_EXIT_DESC = "last_exit_desc";
    private static final String KEY_LAST_EXIT_AT = "last_exit_at";
    private static final long PROCESO_INICIO_ELAPSED = SystemClock.elapsedRealtime();

    private static volatile boolean crashHandlerInstalado = false;

    private WebView webView;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private String targetUrl;
    private boolean paginaOk = false;
    private boolean cargaFallida = false;
    private boolean recuperando = false;
    private volatile boolean enPrimerPlano = false;
    private long pausadoEn = 0L;
    private boolean kioscoPausado = false;
    private int backTaps = 0;
    private long lastBackTapMs = 0L;

    private PowerManager.WakeLock wakeLock;
    private TextToSpeech tts;
    private boolean ttsListo = false;
    private MediaPlayer mpAudio;
    private boolean destruido = false;

    private final Runnable arrancar = new Runnable() {
        @Override public void run() { cargar(); }
    };

    private final Runnable vigilante = new Runnable() {
        @Override public void run() {
            if (webView != null && targetUrl != null && !paginaOk) {
                cargar();
            }
            handler.postDelayed(this, VIGILANCIA_MS);
        }
    };

    private final Runnable latido = new Runnable() {
        @Override public void run() {
            escribirLatido();
            if (enPrimerPlano) {
                programarAlarma(ALARMA_DEADMAN_MS);
            }
            handler.postDelayed(this, LATIDO_MS);
        }
    };

    private final Runnable recargaProgramada = new Runnable() {
        @Override public void run() {
            if (isFinishing() || isDestroyed()) {
                return;
            }
            if (enPrimerPlano && webView != null && targetUrl != null) {
                try {
                    webView.clearCache(true);
                    cargar();
                } catch (Exception ignored) {
                }
            }
            handler.postDelayed(this, RECARGA_MS);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        destruido = false;
        recuperando = false;
        instalarCrashHandler();

        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().setFlags(
                WindowManager.LayoutParams.FLAG_FULLSCREEN,
                WindowManager.LayoutParams.FLAG_FULLSCREEN);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setTurnScreenOn(true);
            setShowWhenLocked(true);
        }

        inicializarWebView();
        iniciarTts();
        hideSystemUi();

        targetUrl = construirUrl();
        if (targetUrl == null) {
            webView.loadDataWithBaseURL(null,
                    "<html><body style='background:#000;color:#fff;font-family:sans-serif;"
                            + "display:flex;align-items:center;justify-content:center;height:100%;margin:0'>"
                            + "<div style='text-align:center'>Turnero<br><br>URL no configurada</div>"
                            + "</body></html>",
                    "text/html", "utf-8", null);
        } else {
            if (hayRed()) {
                handler.postDelayed(arrancar, ARRANQUE_MS);
            } else {
                handler.postDelayed(arrancar, REINTENTO_MS);
            }
            handler.postDelayed(vigilante, VIGILANCIA_MS);
        }

        iniciarVigilante();
        programarAlarma(ALARMA_DEADMAN_MS);
        handler.post(latido);
        handler.postDelayed(recargaProgramada, RECARGA_MS);
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void inicializarWebView() {
        webView = new WebView(this);
        setContentView(webView);

        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        // Fija el zoom de texto al 100%: si la TV tiene la fuente del sistema
        // agrandada, el WebView agrandaba todo el HTML y descuadraba la pantalla.
        s.setTextZoom(100);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setMediaPlaybackRequiresUserGesture(false);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        }
        s.setBlockNetworkLoads(false);

        // Puente: la pagina usa el TTS nativo de Android en vez del Web Speech
        // API, que Android TV no trae. Esto ademas no requiere un toque previo.
        webView.addJavascriptInterface(new PuenteAndroid(), "AndroidTTS");
        webView.addJavascriptInterface(new PuenteControl(), "AndroidTV");

        webView.setWebChromeClient(new WebChromeClient());
        webView.setWebViewClient(new WebViewClient() {

            @Override
            public void onPageFinished(WebView view, String url) {
                // Chromium tambien llama a onPageFinished cuando muestro su
                // pagina de error; por eso se ignora si hubo un error previo.
                if (!cargaFallida) {
                    paginaOk = true;
                }
                cargaFallida = false;
            }

            @Override
            public void onReceivedError(WebView view, int errorCode,
                                        String description, String failingUrl) {
                marcarError();
                mostrarError("Error " + errorCode
                        + (description == null ? "" : " (" + description + ")")
                        + "\nURL: " + (failingUrl == null ? targetUrl : failingUrl));
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request,
                                        WebResourceError error) {
                if (request == null || request.isForMainFrame()) {
                    marcarError();
                    mostrarError("No se pudo cargar la pantalla"
                            + (error == null ? "" : " (" + error.getDescription() + ")")
                            + "\nURL: " + (request == null ? targetUrl : request.getUrl()));
                }
            }

            @Override
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                // Sin esto, Android cierra toda la aplicacion cuando el motor del
                // WebView se queda sin memoria. En un TV box pasa tras varias horas
                // de video; la pantalla debe recuperarse sola.
                String msg = "Motor WebView cerrado";
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && detail != null) {
                    msg = detail.didCrash() ? "WebView crash" : "WebView cerrado por sistema (RAM)";
                }
                registrarSalidaLocal(MainActivity.this, "WEBVIEW_RENDER_GONE", msg, false);
                recuperarPantalla();
                return true;
            }
        });
    }

    private void instalarCrashHandler() {
        if (crashHandlerInstalado) {
            return;
        }
        crashHandlerInstalado = true;
        final Context appCtx = getApplicationContext();
        final Thread.UncaughtExceptionHandler previo = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override
            public void uncaughtException(Thread thread, Throwable ex) {
                try {
                    String detalle = ex == null ? "Excepcion Java" : (ex.getClass().getSimpleName() + ": " + ex.getMessage());
                    registrarSalidaLocal(appCtx, "CRASH_JAVA", detalle, true);
                    programarReapertura(appCtx, ALARMA_CRASH_MS);
                    new File(appCtx.getFilesDir(), ARCHIVO_LATIDO).delete();
                } catch (Throwable ignored) {
                }
                if (previo != null) {
                    previo.uncaughtException(thread, ex);
                }
            }
        });
    }

    // -------------------------------------------------------------- Vigilancia

    @SuppressLint("WakelockTimeout")
    private void adquirirWakeLock() {
        try {
            if (wakeLock == null) {
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                if (pm != null) {
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "turnero:display_wakelock");
                    wakeLock.setReferenceCounted(false);
                }
            }
            if (wakeLock != null && !wakeLock.isHeld()) {
                wakeLock.acquire();
            }
        } catch (Throwable ignored) {
        }
    }

    private void liberarWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
        } catch (Throwable ignored) {
        }
    }

    /** Arranca el proceso aparte que reabre la pantalla si este proceso muere. */
    private void iniciarVigilante() {
        try {
            Intent intent = new Intent(this, WatchdogService.class);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent);
            } else {
                startService(intent);
            }
        } catch (Exception ignored) {
        }
    }

    private void programarAlarma(long demoraMs) {
        programarReapertura(this, demoraMs);
    }

    /**
     * Alarma de respaldo. El PendingIntent lo guarda Android, asi que puede
     * abrir la pantalla aunque este proceso haya muerto y el servicio de
     * vigilancia no pueda iniciar Activities en segundo plano.
     */
    public static void programarReapertura(Context ctx, long demoraMs) {
        try {
            AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
            if (am == null) {
                return;
            }
            Intent intent = new Intent(ctx, MainActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP
                    | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                flags |= PendingIntent.FLAG_IMMUTABLE;
            }
            PendingIntent pendiente = PendingIntent.getActivity(ctx, ALARMA_ID, intent, flags);
            long cuando = SystemClock.elapsedRealtime() + demoraMs;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                try {
                    am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, cuando, pendiente);
                } catch (SecurityException se) {
                    am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, cuando, pendiente);
                }
            } else {
                am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, cuando, pendiente);
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * Escribe PID + hora + estado en primer plano. El servicio de vigilancia lo lee
     * desde otro proceso; si deja de actualizarse o pasa a segundo plano, reabre la pantalla.
     */
    private void escribirLatido() {
        try {
            String datos = android.os.Process.myPid()
                    + ":" + System.currentTimeMillis()
                    + ":" + SystemClock.elapsedRealtime()
                    + ":" + (enPrimerPlano ? "1" : "0");
            File archivo = new File(getFilesDir(), ARCHIVO_LATIDO);
            File temporal = new File(getFilesDir(), ARCHIVO_LATIDO + ".tmp");
            // Se escribe aparte y se renombra para que el vigilante nunca lea
            // un archivo a medio escribir y mate la pantalla por error.
            escribirArchivo(temporal, datos);
            if (!temporal.renameTo(archivo)) {
                temporal.delete();
                escribirArchivo(archivo, datos);
            }
        } catch (Exception ignored) {
        }
    }

    private static void escribirArchivo(File archivo, String datos) throws Exception {
        FileOutputStream salida = new FileOutputStream(archivo, false);
        OutputStreamWriter escritor = new OutputStreamWriter(salida, "UTF-8");
        try {
            escritor.write(datos);
        } finally {
            escritor.close();
        }
    }

    @Override
    public void onTrimMemory(int nivel) {
        super.onTrimMemory(nivel);
        if (webView == null) {
            return;
        }
        if (nivel == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW
                || nivel == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
                || nivel >= ComponentCallbacks2.TRIM_MEMORY_MODERATE) {
            try {
                webView.clearCache(false);
                webView.freeMemory();
            } catch (Exception ignored) {
            }
        }
        if (nivel == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL && enPrimerPlano) {
            handler.removeCallbacks(recargaProgramada);
            handler.postDelayed(recargaProgramada, 5000L);
        }
    }

    // ------------------------------------------------------------------ TTS

    private void iniciarTts() {
        tts = new TextToSpeech(getApplicationContext(), new TextToSpeech.OnInitListener() {
            @Override
            public void onInit(final int estado) {
                // El callback puede llegar despues de onDestroy(); se configura
                // en el hilo principal y se comprueba que la Activity siga viva.
                handler.post(new Runnable() {
                    @Override public void run() {
                        configurarTts(estado);
                    }
                });
            }
        });
    }

    private void configurarTts(int estado) {
        if (destruido || tts == null) {
            return;
        }
        if (estado != TextToSpeech.SUCCESS) {
            // Sin motor de voz instalado: la pagina sigue funcionando, pero no habla.
            ttsListo = false;
            return;
        }
        Locale locale = new Locale("es", "CO");
        int resultado = tts.setLanguage(locale);
        if (resultado == TextToSpeech.LANG_MISSING_DATA
                || resultado == TextToSpeech.LANG_NOT_SUPPORTED) {
            tts.setLanguage(Locale.getDefault());
        }
        tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
            @Override public void onStart(String id) { }

            @Override public void onDone(String id) { avisar(id); }

            @Override public void onError(String id) { avisar(id); }

            @Override public void onError(String id, int codigo) { avisar(id); }
        });
        ttsListo = true;
    }

    /** Devuelve el control a la pagina cuando termino de hablar. */
    private void avisar(final String id) {
        final WebView wv = webView;
        if (wv == null || id == null) return;
        final String js = "window.__turneroTtsDone && window.__turneroTtsDone('" + id + "');";
        handler.post(new Runnable() {
            @Override public void run() {
                try { wv.evaluateJavascript(js, null); } catch (Exception ignored) { }
            }
        });
    }

    /** Puente expuesto a JavaScript como window.AndroidTTS. */
    public class PuenteAndroid {

        /** true si hay motor de voz instalado y listo. */
        @JavascriptInterface
        public boolean disponible() {
            return ttsListo;
        }

        /** id = correlacion con la promesa de JS. rate/pitch en escala 0..2. */
        @JavascriptInterface
        public void speak(final String id, final String texto, final double rate, final double pitch) {
            final String t = texto == null ? "" : texto;
            handler.post(new Runnable() {
                @Override public void run() {
                    if (tts == null || !ttsListo || t.isEmpty()) {
                        avisar(id);
                        return;
                    }
                    tts.setSpeechRate((float) Math.max(0.1, Math.min(2.0, rate)));
                    tts.setPitch((float) Math.max(0.1, Math.min(2.0, pitch)));
                    tts.speak(t, TextToSpeech.QUEUE_FLUSH, null, id);
                }
            });
        }

        /** Reproduce un MP3 desde una URL (mas fiable que Audio() en Android WebView). */
        @JavascriptInterface
        public void playAudio(final String url, final double volume) {
            final String u = (url == null) ? "" : url.trim();
            if (u.isEmpty()) return;
            handler.post(new Runnable() {
                @Override public void run() {
                    try {
                        if (mpAudio != null) {
                            try { mpAudio.release(); } catch (Exception ignored) { }
                            mpAudio = null;
                        }
                        final MediaPlayer mp = new MediaPlayer();
                        mpAudio = mp;
                        mp.setAudioStreamType(AudioManager.STREAM_MUSIC);
                        try {
                            float v = (float) Math.max(0.1, Math.min(1.0, volume));
                            mp.setVolume(v, v);
                        } catch (Exception ignored) { }
                        mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                            @Override public void onCompletion(MediaPlayer mp2) {
                                if (mpAudio == mp2) mpAudio = null;
                                try { mp2.release(); } catch (Exception ignored) { }
                            }
                        });
                        mp.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                            @Override public boolean onError(MediaPlayer mp2, int what, int extra) {
                                if (mpAudio == mp2) mpAudio = null;
                                try { mp2.release(); } catch (Exception ignored) { }
                                avisarAudioError();
                                return true;
                            }
                        });
                        // setDataSource() hace red: nunca debe ejecutarse en el hilo
                        // principal o el TV box puede matar la app por ANR.
                        new Thread(new Runnable() {
                            @Override public void run() {
                                try {
                                    mp.setDataSource(u);
                                    mp.prepare();
                                    handler.post(new Runnable() {
                                        @Override public void run() {
                                            if (mpAudio != mp) {
                                                try { mp.release(); } catch (Exception ignored) { }
                                                return;
                                            }
                                            try {
                                                mp.start();
                                            } catch (Exception e) {
                                                if (mpAudio == mp) mpAudio = null;
                                                try { mp.release(); } catch (Exception ignored) { }
                                                avisarAudioError();
                                            }
                                        }
                                    });
                                } catch (Exception e) {
                                    try { mp.release(); } catch (Exception ignored) { }
                                    handler.post(new Runnable() {
                                        @Override public void run() {
                                            if (mpAudio == mp) mpAudio = null;
                                            avisarAudioError();
                                        }
                                    });
                                }
                            }
                        }, "TurneroAudio").start();
                    } catch (Exception e) {
                        avisarAudioError();
                    }
                }
            });
        }

        /** Avisa a la pagina para que intente otra forma de reproducir. */
        private void avisarAudioError() {
            final WebView wv = webView;
            if (wv == null) return;
            final String js = "window.__turneroAudioError && window.__turneroAudioError();";
            handler.post(new Runnable() {
                @Override public void run() {
                    try { wv.evaluateJavascript(js, null); } catch (Exception ignored) { }
                }
            });
        }

        /** Dos notas ascendentes: el aviso suave previo a la voz. */
        @JavascriptInterface
        public void chime() {
            handler.post(new Runnable() {
                @Override public void run() {
                    try {
                        ToneGenerator tono = new ToneGenerator(AudioManager.STREAM_MUSIC, 70);
                        tono.startTone(ToneGenerator.TONE_PROP_BEEP2, 120);
                        handler.postDelayed(new Runnable() {
                            @Override public void run() {
                                try { tono.startTone(ToneGenerator.TONE_PROP_BEEP, 160); }
                                catch (Exception ignored) { }
                            }
                        }, 200);
                        handler.postDelayed(new Runnable() {
                            @Override public void run() {
                                try { tono.release(); } catch (Exception ignored) { }
                            }
                        }, 900);
                    } catch (Exception ignored) {
                    }
                }
            });
        }
    }

    // --------------------------------------------------------- Control remoto

    private static void registrarSalidaLocal(Context ctx, String reason, String description, boolean sync) {
        try {
            SharedPreferences prefs = ctx.getSharedPreferences(PREFS_REMOTO, MODE_PRIVATE);
            String desc = description == null ? "" : description;
            if (desc.length() > 280) {
                desc = desc.substring(0, 280);
            }
            SharedPreferences.Editor editor = prefs.edit()
                    .putString(KEY_LAST_EXIT_REASON, reason)
                    .putString(KEY_LAST_EXIT_DESC, desc)
                    .putString(KEY_LAST_EXIT_AT, formatearIso(System.currentTimeMillis()));
            if (sync) {
                editor.commit();
            } else {
                editor.apply();
            }
        } catch (Throwable ignored) {
        }
    }

    private static String formatearIso(long millis) {
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
        sdf.setTimeZone(TimeZone.getTimeZone("UTC"));
        return sdf.format(new Date(millis));
    }

    private static String nombreRazonSalida(int reason) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return "DESCONOCIDA";
        }
        switch (reason) {
            case ApplicationExitInfo.REASON_EXIT_SELF: return "EXIT_SELF";
            case ApplicationExitInfo.REASON_SIGNALED: return "SIGNALED";
            case ApplicationExitInfo.REASON_LOW_MEMORY: return "LOW_MEMORY (sin RAM)";
            case ApplicationExitInfo.REASON_CRASH: return "CRASH_JAVA";
            case ApplicationExitInfo.REASON_CRASH_NATIVE: return "CRASH_NATIVO";
            case ApplicationExitInfo.REASON_ANR: return "ANR (bloqueo)";
            case ApplicationExitInfo.REASON_INITIALIZATION_FAILURE: return "ERROR_INICIO";
            case ApplicationExitInfo.REASON_PERMISSION_CHANGE: return "CAMBIO_PERMISOS";
            case ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE: return "EXCESO_RECURSOS";
            case ApplicationExitInfo.REASON_USER_REQUESTED: return "CIERRE_USUARIO";
            case ApplicationExitInfo.REASON_USER_STOPPED: return "DETENIDA_USUARIO";
            case ApplicationExitInfo.REASON_DEPENDENCY_DIED: return "DEPENDENCIA_CERRADA";
            case ApplicationExitInfo.REASON_OTHER: return "SISTEMA_OTRO";
            default: return "RAZON_" + reason;
        }
    }

    /** Puente expuesto a JavaScript como window.AndroidTV para diagnostico y control remoto. */
    public class PuenteControl {

        @JavascriptInterface
        public String getDiagnostics() {
            JSONObject json = new JSONObject();
            try {
                SharedPreferences prefs = getSharedPreferences(PREFS_REMOTO, MODE_PRIVATE);

                try {
                    PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
                    json.put("versionName", pi.versionName != null ? pi.versionName : "1.0.4");
                    int code = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                            ? (int) pi.getLongVersionCode()
                            : pi.versionCode;
                    json.put("versionCode", code);
                } catch (Throwable ignored) {
                }

                json.put("androidVersion", Build.VERSION.RELEASE != null ? Build.VERSION.RELEASE : "");
                json.put("sdkInt", Build.VERSION.SDK_INT);
                String model = ((Build.MANUFACTURER != null ? Build.MANUFACTURER : "") + " "
                        + (Build.MODEL != null ? Build.MODEL : "")).trim();
                json.put("deviceModel", model);
                json.put("uptimeSec", Math.max(0L, (SystemClock.elapsedRealtime() - PROCESO_INICIO_ELAPSED) / 1000L));
                json.put("videosEnabled", prefs.getBoolean(KEY_VIDEOS_ENABLED, true));
                if (targetUrl != null) {
                    json.put("currentUrl", targetUrl);
                }

                ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
                if (am != null) {
                    ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
                    am.getMemoryInfo(mi);
                    json.put("ramFreeMb", Math.round(mi.availMem / (1024.0 * 1024.0)));
                    json.put("ramTotalMb", Math.round(mi.totalMem / (1024.0 * 1024.0)));
                    json.put("lowMemory", mi.lowMemory);
                }

                boolean canOverlay = Build.VERSION.SDK_INT < Build.VERSION_CODES.M
                        || Settings.canDrawOverlays(MainActivity.this);
                json.put("canDrawOverlays", canOverlay);

                boolean ignoringBattery = true;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                    ignoringBattery = pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
                }
                json.put("ignoringBatteryOptimizations", ignoringBattery);

                boolean isDefaultHome = false;
                try {
                    Intent homeIntent = new Intent(Intent.ACTION_MAIN);
                    homeIntent.addCategory(Intent.CATEGORY_HOME);
                    ResolveInfo res = getPackageManager().resolveActivity(homeIntent, PackageManager.MATCH_DEFAULT_ONLY);
                    isDefaultHome = res != null && res.activityInfo != null
                            && getPackageName().equals(res.activityInfo.packageName);
                } catch (Throwable ignored) {
                }
                json.put("isDefaultHome", isDefaultHome);
                json.put("isDeviceOwner", KioskAdminReceiver.isDeviceOwner(MainActivity.this));
                json.put("inLockTaskMode", estaEnLockTask());

                boolean exitFound = false;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && am != null) {
                    try {
                        List<ApplicationExitInfo> reasons = am.getHistoricalProcessExitReasons(getPackageName(), 0, 5);
                        if (reasons != null) {
                            int myPid = android.os.Process.myPid();
                            for (ApplicationExitInfo info : reasons) {
                                if (info.getPid() != myPid) {
                                    json.put("lastExitReason", nombreRazonSalida(info.getReason()));
                                    String desc = info.getDescription();
                                    if (desc != null && !desc.trim().isEmpty()) {
                                        json.put("lastExitDescription", desc.trim());
                                    }
                                    if (info.getTimestamp() > 0) {
                                        json.put("lastExitAt", formatearIso(info.getTimestamp()));
                                    }
                                    if (info.getRss() > 0) {
                                        json.put("lastExitRssMb", Math.round(info.getRss() / 1024.0));
                                    }
                                    exitFound = true;
                                    break;
                                }
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }

                if (!exitFound) {
                    String localReason = prefs.getString(KEY_LAST_EXIT_REASON, null);
                    if (localReason != null && !localReason.isEmpty()) {
                        json.put("lastExitReason", localReason);
                        json.put("lastExitDescription", prefs.getString(KEY_LAST_EXIT_DESC, ""));
                        json.put("lastExitAt", prefs.getString(KEY_LAST_EXIT_AT, ""));
                    }
                }
            } catch (Throwable ignored) {
            }
            return json.toString();
        }

        @JavascriptInterface
        public void reload() {
            handler.post(new Runnable() {
                @Override public void run() {
                    cargar();
                }
            });
        }

        @JavascriptInterface
        public void clearCacheAndReload() {
            handler.post(new Runnable() {
                @Override public void run() {
                    if (webView != null) {
                        try { webView.clearCache(true); } catch (Exception ignored) { }
                    }
                    cargar();
                }
            });
        }

        @JavascriptInterface
        public void restartWebView() {
            handler.post(new Runnable() {
                @Override public void run() {
                    recuperarPantalla();
                }
            });
        }

        @JavascriptInterface
        public void setVideosEnabled(final boolean enabled) {
            try {
                getSharedPreferences(PREFS_REMOTO, MODE_PRIVATE)
                        .edit()
                        .putBoolean(KEY_VIDEOS_ENABLED, enabled)
                        .apply();
            } catch (Throwable ignored) {
            }
        }

        @JavascriptInterface
        public void setRemoteTarget(final String url, final int screen) {
            try {
                SharedPreferences.Editor editor = getSharedPreferences(PREFS_REMOTO, MODE_PRIVATE).edit();
                if (url != null) {
                    String trimmed = url.trim();
                    if (trimmed.isEmpty()) {
                        editor.remove(KEY_OVERRIDE_URL);
                    } else {
                        editor.putString(KEY_OVERRIDE_URL, trimmed);
                    }
                }
                if (screen > 0) {
                    editor.putInt(KEY_OVERRIDE_SCREEN, screen);
                }
                editor.apply();
            } catch (Throwable ignored) {
            }
            handler.post(new Runnable() {
                @Override public void run() {
                    targetUrl = construirUrl();
                    cargar();
                }
            });
        }

        @JavascriptInterface
        public void openOverlaySettings() {
            handler.post(new Runnable() {
                @Override public void run() {
                    salirModoKiosco();
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                            Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.parse("package:" + getPackageName()));
                            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                            startActivity(i);
                            return;
                        }
                    } catch (Throwable ignored) {
                    }
                    abrirDetallesApp();
                }
            });
        }

        @JavascriptInterface
        public void openBatterySettings() {
            handler.post(new Runnable() {
                @Override public void run() {
                    salirModoKiosco();
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        try {
                            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                    Uri.parse("package:" + getPackageName()));
                            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                            startActivity(i);
                            return;
                        } catch (Throwable ignored) {
                        }
                        try {
                            Intent i = new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS);
                            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                            startActivity(i);
                            return;
                        } catch (Throwable ignored) {
                        }
                    }
                    abrirDetallesApp();
                }
            });
        }

        @JavascriptInterface
        public void openHomeSettings() {
            handler.post(new Runnable() {
                @Override public void run() {
                    salirModoKiosco();
                    try {
                        Intent i = new Intent(Settings.ACTION_HOME_SETTINGS);
                        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        startActivity(i);
                        return;
                    } catch (Throwable ignored) {
                    }
                    try {
                        Intent i = new Intent(Settings.ACTION_SETTINGS);
                        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        startActivity(i);
                    } catch (Throwable ignored) {
                    }
                }
            });
        }

        @JavascriptInterface
        public void exitKioskMode() {
            handler.post(new Runnable() {
                @Override public void run() {
                    salirModoKiosco();
                }
            });
        }

        @JavascriptInterface
        public void enterKioskMode() {
            handler.post(new Runnable() {
                @Override public void run() {
                    kioscoPausado = false;
                    activarModoKiosco();
                }
            });
        }

        @JavascriptInterface
        public void installApkFromUrl(final String rawUrl) {
            if (rawUrl == null || rawUrl.trim().isEmpty()) {
                return;
            }
            final String urlStr = rawUrl.trim();
            new Thread(new Runnable() {
                @Override public void run() {
                    HttpURLConnection conn = null;
                    File tmp = new File(getCacheDir(), "update.apk.tmp");
                    File dst = new File(getCacheDir(), "update.apk");
                    try {
                        URL url = new URL(urlStr);
                        conn = (HttpURLConnection) url.openConnection();
                        conn.setConnectTimeout(30000);
                        conn.setReadTimeout(120000);
                        conn.setInstanceFollowRedirects(true);
                        if (conn.getResponseCode() != HttpURLConnection.HTTP_OK) {
                            return;
                        }
                        InputStream in = new BufferedInputStream(conn.getInputStream());
                        FileOutputStream out = new FileOutputStream(tmp, false);
                        byte[] buf = new byte[16384];
                        int read;
                        long total = 0;
                        int b0 = -1;
                        int b1 = -1;
                        try {
                            while ((read = in.read(buf)) != -1) {
                                if (total == 0 && read >= 2) {
                                    b0 = buf[0] & 0xFF;
                                    b1 = buf[1] & 0xFF;
                                }
                                out.write(buf, 0, read);
                                total += read;
                            }
                            out.flush();
                        } finally {
                            try { out.close(); } catch (Exception ignored) { }
                            try { in.close(); } catch (Exception ignored) { }
                        }
                        // Validar que sea un ZIP/APK real (> 50 KB y firma PK).
                        if (total < 50L * 1024L || b0 != 0x50 || b1 != 0x4B) {
                            tmp.delete();
                            return;
                        }
                        if (dst.exists()) {
                            dst.delete();
                        }
                        if (!tmp.renameTo(dst)) {
                            tmp.delete();
                            return;
                        }
                        handler.post(new Runnable() {
                            @Override public void run() {
                                lanzarInstaladorApk();
                            }
                        });
                    } catch (Throwable ignored) {
                        tmp.delete();
                    } finally {
                        if (conn != null) {
                            try { conn.disconnect(); } catch (Throwable ignored) { }
                        }
                    }
                }
            }, "TurneroApkUpdate").start();
        }
    }

    private void abrirDetallesApp() {
        try {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + getPackageName()));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Throwable ignored) {
        }
    }

    private void lanzarInstaladorApk() {
        try {
            if (KioskAdminReceiver.isDeviceOwner(this)) {
                instalarSilenciosamente(new File(getCacheDir(), "update.apk"));
                return;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    && !getPackageManager().canRequestPackageInstalls()) {
                Intent perm = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + getPackageName()));
                perm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(perm);
                return;
            }
            Uri apkUri = Uri.parse("content://" + getPackageName() + ".apkprovider/update.apk");
            Intent install = new Intent(Intent.ACTION_VIEW);
            install.setDataAndType(apkUri, "application/vnd.android.package-archive");
            install.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(install);
        } catch (Throwable ignored) {
        }
    }

    private void instalarSilenciosamente(final File apk) {
        if (apk == null || !apk.exists()) {
            return;
        }
        new Thread(new Runnable() {
            @Override public void run() {
                PackageInstaller.Session session = null;
                try {
                    PackageInstaller installer = getPackageManager().getPackageInstaller();
                    PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(
                            PackageInstaller.SessionParams.MODE_FULL_INSTALL);
                    params.setAppPackageName(getPackageName());
                    int sessionId = installer.createSession(params);
                    session = installer.openSession(sessionId);

                    InputStream in = new BufferedInputStream(new FileInputStream(apk));
                    OutputStream out = session.openWrite("turnero-update.apk", 0, apk.length());
                    byte[] buf = new byte[16384];
                    int read;
                    try {
                        while ((read = in.read(buf)) != -1) {
                            out.write(buf, 0, read);
                        }
                        session.fsync(out);
                    } finally {
                        try { out.close(); } catch (Exception ignored) { }
                        try { in.close(); } catch (Exception ignored) { }
                    }

                    Intent intent = new Intent(MainActivity.this, InstallResultReceiver.class);
                    intent.setAction(InstallResultReceiver.ACTION_INSTALL_RESULT);
                    int flags = PendingIntent.FLAG_UPDATE_CURRENT;
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        flags |= PendingIntent.FLAG_MUTABLE;
                    }
                    PendingIntent statusIntent = PendingIntent.getBroadcast(
                            MainActivity.this, 7106, intent, flags);
                    session.commit(statusIntent.getIntentSender());
                } catch (Throwable ignored) {
                } finally {
                    if (session != null) {
                        try { session.close(); } catch (Throwable ignored) { }
                    }
                }
            }
        }, "TurneroSilentInstall").start();
    }

    private boolean estaEnLockTask() {
        try {
            ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return false;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                return am.getLockTaskModeState() != ActivityManager.LOCK_TASK_MODE_NONE;
            }
            return am.isInLockTaskMode();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void activarModoKiosco() {
        if (kioscoPausado || !KioskAdminReceiver.isDeviceOwner(this)) {
            return;
        }
        try {
            KioskAdminReceiver.aplicarPoliticasKiosco(this);
            if (!estaEnLockTask()) {
                startLockTask();
            }
        } catch (Throwable ignored) {
        }
    }

    private void salirModoKiosco() {
        kioscoPausado = true;
        try {
            if (estaEnLockTask()) {
                stopLockTask();
            }
        } catch (Throwable ignored) {
        }
    }

    // ----------------------------------------------------------------- Web

    /** Arma la URL final, agregando el id de pantalla si no viene en la URL. */
    private String construirUrl() {
        SharedPreferences prefs = getSharedPreferences(PREFS_REMOTO, MODE_PRIVATE);
        String overrideUrl = prefs.getString(KEY_OVERRIDE_URL, null);
        int overrideScreen = prefs.getInt(KEY_OVERRIDE_SCREEN, 0);

        String url = (overrideUrl != null && !overrideUrl.trim().isEmpty())
                ? overrideUrl.trim()
                : getString(R.string.display_url);
        if (url == null || url.trim().isEmpty() || url.contains("__DISPLAY_URL__")) {
            return null;
        }
        url = url.trim();
        String screenId = overrideScreen > 0
                ? String.valueOf(overrideScreen)
                : getString(R.string.screen_id);
        if (screenId != null && !screenId.trim().isEmpty()) {
            String cleanId = screenId.trim();
            if (overrideScreen > 0 && url.matches(".*[?&]screen=\\d+.*")) {
                url = url.replaceAll("([?&]screen=)\\d+", "$1" + cleanId);
            } else if (!url.contains("screen=")) {
                url = url + (url.contains("?") ? "&" : "?") + "screen=" + cleanId;
            }
        }
        return url;
    }

    /** Reconstruye el WebView en el sitio cuando su proceso de render muere. */
    private void recuperarPantalla() {
        if (recuperando || destruido) return;
        recuperando = true;
        paginaOk = false;
        cargaFallida = true;
        handler.removeCallbacksAndMessages(null);

        final WebView roto = webView;
        webView = null;
        if (roto != null) {
            try {
                if (roto.getParent() instanceof ViewGroup) {
                    ((ViewGroup) roto.getParent()).removeView(roto);
                }
                roto.destroy();
            } catch (Exception ignored) {
            }
        }

        handler.postDelayed(new Runnable() {
            @Override public void run() {
                if (!isFinishing() && !isDestroyed() && !destruido) {
                    inicializarWebView();
                    recuperando = false;
                    handler.post(latido);
                    handler.postDelayed(vigilante, VIGILANCIA_MS);
                    handler.postDelayed(recargaProgramada, RECARGA_MS);
                    if (targetUrl != null) {
                        cargar();
                    }
                }
            }
        }, RECUPERACION_MS);
    }

    private void cargar() {
        if (webView == null || targetUrl == null) {
            return;
        }
        if (!hayRed()) {
            handler.postDelayed(arrancar, REINTENTO_MS);
            return;
        }
        paginaOk = false;
        cargaFallida = false;
        webView.loadUrl(targetUrl);
    }

    private void marcarError() {
        paginaOk = false;
        cargaFallida = true;
        handler.removeCallbacks(arrancar);
        handler.postDelayed(arrancar, REINTENTO_MS);
    }

    /** Muestra el error en pantalla: sin esto la tele se queda en blanco. */
    private void mostrarError(final String detalle) {
        if (webView == null) {
            return;
        }
        final String html = "<html><head>"
                + "<meta name='viewport' content='width=device-width, initial-scale=1'>"
                + "<style>body{background:#111;color:#fff;font-family:sans-serif;margin:0;"
                + "padding:32px;word-break:break-all}"
                + "h2{color:#ff5555;font-size:22px;margin:0 0 12px}"
                + "pre{background:#1b1b1b;padding:12px;border-radius:8px;font-size:16px;"
                + "white-space:pre-wrap;color:#ffd479}"
                + "p{color:#aaa;font-size:15px}</style></head><body>"
                + "<h2>TURNERO - no se pudo cargar la pantalla</h2>"
                + "<pre>" + escapar(detalle) + "</pre>"
                + "<p>Reintentando automaticamente...</p>"
                + "</body></html>";
        handler.post(new Runnable() {
            @Override public void run() {
                if (webView == null) return;
                webView.loadDataWithBaseURL(null, html, "text/html", "utf-8", null);
            }
        });
    }

    private static String escapar(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private boolean hayRed() {
        try {
            ConnectivityManager cm =
                    (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) {
                return true;
            }
            NetworkInfo ni = cm.getActiveNetworkInfo();
            return ni != null && ni.isConnected();
        } catch (Exception e) {
            return true;
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemUi();
    }

    private void hideSystemUi() {
        View decor = getWindow().getDecorView();
        decor.setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
    }

    @Override
    public void onBackPressed() {
        // Pantalla de consulta: el boton ATRAS no debe cerrar la aplicacion.
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
            return;
        }
        if (estaEnLockTask()) {
            long now = SystemClock.elapsedRealtime();
            if (now - lastBackTapMs > 1500L) {
                backTaps = 0;
            }
            lastBackTapMs = now;
            backTaps++;
            if (backTaps >= 7) {
                backTaps = 0;
                salirModoKiosco();
                Toast.makeText(this, "Modo Kiosco pausado", Toast.LENGTH_SHORT).show();
            }
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        hideSystemUi();
    }

    @Override
    protected void onResume() {
        super.onResume();
        enPrimerPlano = true;
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.cancel(NOTIFICACION_RECUPERACION_ID);
            }
        } catch (Throwable ignored) {
        }
        adquirirWakeLock();
        iniciarVigilante();
        escribirLatido();
        programarAlarma(ALARMA_DEADMAN_MS);
        hideSystemUi();
        activarModoKiosco();
        if (webView != null) webView.onResume();
        // Si la tele estuvo apagada o en otra app mucho tiempo, la pagina puede
        // haber quedado desconectada: se recarga al volver.
        if (pausadoEn > 0
                && SystemClock.elapsedRealtime() - pausadoEn > 5L * 60L * 1000L) {
            paginaOk = false;
            cargar();
        }
        pausadoEn = 0L;
    }

    @Override
    protected void onPause() {
        enPrimerPlano = false;
        pausadoEn = SystemClock.elapsedRealtime();
        escribirLatido();
        programarAlarma(ALARMA_BG_MS);
        if (webView != null) webView.onPause();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        destruido = true;
        enPrimerPlano = false;
        liberarWakeLock();
        if (handler != null) {
            handler.removeCallbacksAndMessages(null);
        }
        ttsListo = false;
        if (tts != null) {
            try { tts.shutdown(); } catch (Exception ignored) { }
            tts = null;
        }
        if (mpAudio != null) {
            try { mpAudio.release(); } catch (Exception ignored) { }
            mpAudio = null;
        }
        if (webView != null) {
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }
}
