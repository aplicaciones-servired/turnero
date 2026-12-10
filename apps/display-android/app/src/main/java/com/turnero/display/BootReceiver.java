package com.turnero.display;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.SystemClock;

/** Vuelve a arrancar la vigilancia tras un reinicio del TV box o una actualizacion. */
public class BootReceiver extends BroadcastReceiver {

    private static final long ARRANQUE_MS = 30000L;
    private static final int ALARMA_ID = 7103;

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) {
            return;
        }
        String accion = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(accion)
                && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(accion)) {
            return;
        }
        try {
            Intent servicio = new Intent(context, WatchdogService.class);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(servicio);
            } else {
                context.startService(servicio);
            }
        } catch (Throwable ignored) {
        }
        // Respaldo: Android guarda este PendingIntent y abre la pantalla aunque
        // el arranque en segundo plano del servicio quede bloqueado.
        try {
            AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
            if (am == null) {
                return;
            }
            Intent pantalla = new Intent(context, MainActivity.class);
            pantalla.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP
                    | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                flags |= PendingIntent.FLAG_IMMUTABLE;
            }
            PendingIntent pendiente = PendingIntent.getActivity(context, ALARMA_ID, pantalla, flags);
            long cuando = SystemClock.elapsedRealtime() + ARRANQUE_MS;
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
}
