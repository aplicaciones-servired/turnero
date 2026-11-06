package com.turnero.display;

import android.app.ActivityManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileReader;
import java.util.List;

/**
 * Vive en un proceso aparte (":watchdog"). Si MainActivity deja de escribir su
 * latido (porque Android la mato por memoria, porque se colgo, o porque el
 * usuario salio), vuelve a abrir la pantalla.
 */
public class WatchdogService extends Service {

    private static final String TAG = "TurneroWatchdog";
    private static final String ARCHIVO_LATIDO = "turnero_latido.txt";
    private static final String CANAL = "turnero_vigilancia";
    private static final int NOTIFICACION_ID = 7101;

    private static final long INTERVALO_MS = 30000L;
    private static final long LATIDO_VIEJO_MS = 150000L;
    private static final long ESPERA_ARRANQUE_MS = 60000L;
    private static final long ESPERA_ENTRE_INTENTOS_MS = 120000L;
    private static final long ESPERA_ANTES_DE_ABRIR_MS = 2500L;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private long inicio;
    private long ultimoIntento;

    private final Runnable chequeo = new Runnable() {
        @Override public void run() {
            try {
                revisar();
            } catch (Throwable t) {
                Log.w(TAG, "Error revisando el latido", t);
            }
            handler.postDelayed(this, INTERVALO_MS);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        crearCanal();
        try {
            startForeground(NOTIFICACION_ID, crearNotificacion());
        } catch (Throwable t) {
            Log.w(TAG, "No se pudo iniciar en primer plano", t);
        }
        inicio = SystemClock.elapsedRealtime();
        handler.postDelayed(chequeo, INTERVALO_MS);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // Si cierran la tarea desde el menu del TV box, volver a abrirla.
        handler.postDelayed(new Runnable() {
            @Override public void run() {
                abrirPantalla();
            }
        }, 1500L);
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    private void revisar() {
        long ahora = SystemClock.elapsedRealtime();
        if (ahora - inicio < ESPERA_ARRANQUE_MS) {
            return;
        }

        Latido latido = leerLatido();
        if (latido != null
                && latido.elapsed <= ahora
                && ahora - latido.elapsed < LATIDO_VIEJO_MS) {
            return;
        }

        if (ahora - ultimoIntento < ESPERA_ENTRE_INTENTOS_MS) {
            return;
        }
        ultimoIntento = ahora;

        // Solo matar el PID si el latido es de este mismo arranque y el PID
        // todavia pertenece a nuestra aplicacion (evita tocar otro proceso
        // despues de un reinicio del TV box).
        if (latido != null && latido.elapsed <= ahora && esNuestroProceso(latido.pid)) {
            try {
                Process.killProcess(latido.pid);
            } catch (Throwable t) {
                Log.w(TAG, "No se pudo terminar el proceso colgado", t);
            }
        }

        handler.postDelayed(new Runnable() {
            @Override public void run() {
                abrirPantalla();
            }
        }, ESPERA_ANTES_DE_ABRIR_MS);
    }

    private void abrirPantalla() {
        // Si la tarea de Turnero sigue en segundo plano, traerla al frente es
        // mas fiable que startActivity() en Android 10+.
        try {
            ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
            if (am != null) {
                List<ActivityManager.AppTask> tareas = am.getAppTasks();
                if (tareas != null && !tareas.isEmpty()) {
                    ActivityManager.AppTask tarea = tareas.get(0);
                    if (tarea != null && tarea.getTaskInfo() != null) {
                        am.moveTaskToFront(tarea.getTaskInfo().id, 0);
                        Log.i(TAG, "Intento traer la pantalla al frente");
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "No se pudo traer la tarea al frente", t);
        }

        try {
            Intent intent = new Intent(this, MainActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(intent);
        } catch (Throwable t) {
            Log.w(TAG, "No se pudo abrir la pantalla", t);
        }
    }

    private Latido leerLatido() {
        File archivo = new File(getFilesDir(), ARCHIVO_LATIDO);
        BufferedReader lector = null;
        try {
            lector = new BufferedReader(new FileReader(archivo));
            String linea = lector.readLine();
            if (linea == null) {
                return null;
            }
            String[] partes = linea.trim().split(":");
            if (partes.length < 3) {
                return null;
            }
            Latido latido = new Latido();
            latido.pid = Integer.parseInt(partes[0]);
            latido.wall = Long.parseLong(partes[1]);
            latido.elapsed = Long.parseLong(partes[2]);
            return latido;
        } catch (Exception e) {
            return null;
        } finally {
            if (lector != null) {
                try { lector.close(); } catch (Exception ignored) { }
            }
        }
    }

    private boolean esNuestroProceso(int pid) {
        if (pid <= 0 || pid == Process.myPid()) {
            return false;
        }
        FileInputStream entrada = null;
        try {
            entrada = new FileInputStream("/proc/" + pid + "/cmdline");
            byte[] buffer = new byte[256];
            int leidos = entrada.read(buffer);
            if (leidos <= 0) {
                return false;
            }
            int fin = 0;
            while (fin < leidos && buffer[fin] != 0) {
                fin++;
            }
            String cmdline = new String(buffer, 0, fin, "UTF-8");
            return cmdline.contains(getPackageName());
        } catch (Exception e) {
            return false;
        } finally {
            if (entrada != null) {
                try { entrada.close(); } catch (Exception ignored) { }
            }
        }
    }

    private static class Latido {
        int pid;
        long wall;
        long elapsed;
    }

    private void crearCanal() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return;
        }
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager == null) {
            return;
        }
        NotificationChannel canal = new NotificationChannel(
                CANAL, "Vigilancia Turnero", NotificationManager.IMPORTANCE_MIN);
        canal.setShowBadge(false);
        canal.setSound(null, null);
        manager.createNotificationChannel(canal);
    }

    private Notification crearNotificacion() {
        Intent intent = new Intent(this, MainActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent pendiente = PendingIntent.getActivity(this, 0, intent, flags);

        Notification.Builder builder;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder = new Notification.Builder(this, CANAL);
        } else {
            builder = new Notification.Builder(this);
        }
        return builder
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentTitle("Turnero")
                .setContentText("Pantalla activa")
                .setContentIntent(pendiente)
                .setOngoing(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setPriority(Notification.PRIORITY_MIN)
                .build();
    }
}
