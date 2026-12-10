package com.turnero.display;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlarmManager;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ComponentCallbacks2;
import android.content.Context;
import android.content.Intent;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.media.ToneGenerator;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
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

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.util.Locale;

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

    private static volatile boolean crashHandlerInstalado = false;

    private WebView webView;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private String targetUrl;
    private boolean paginaOk = false;
    private boolean cargaFallida = false;
    private boolean recuperando = false;
    private volatile boolean enPrimerPlano = false;
    private long pausadoEn = 0L;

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

    // ----------------------------------------------------------------- Web

    /** Arma la URL final, agregando el id de pantalla si no viene en la URL. */
    private String construirUrl() {
        String url = getString(R.string.display_url);
        if (url == null || url.trim().isEmpty() || url.contains("__DISPLAY_URL__")) {
            return null;
        }
        url = url.trim();
        String screenId = getString(R.string.screen_id);
        if (screenId != null && !screenId.trim().isEmpty() && !url.contains("screen=")) {
            url = url + (url.contains("?") ? "&" : "?") + "screen=" + screenId.trim();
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
