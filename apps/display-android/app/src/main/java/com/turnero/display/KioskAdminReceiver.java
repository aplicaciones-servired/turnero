package com.turnero.display;

import android.app.Activity;
import android.app.admin.DeviceAdminReceiver;
import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.provider.Settings;

/**
 * Receptor de administrador del dispositivo para Modo Kiosco (Device Owner)
 * e instalacion silenciosa de actualizaciones en TV Box.
 */
public class KioskAdminReceiver extends DeviceAdminReceiver {

    public static ComponentName getComponentName(Context ctx) {
        return new ComponentName(ctx.getApplicationContext(), KioskAdminReceiver.class);
    }

    public static boolean isDeviceOwner(Context ctx) {
        try {
            DevicePolicyManager dpm = (DevicePolicyManager) ctx.getSystemService(Context.DEVICE_POLICY_SERVICE);
            return dpm != null && dpm.isDeviceOwnerApp(ctx.getPackageName());
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static void aplicarPoliticasKiosco(Activity activity) {
        if (activity == null) {
            return;
        }
        try {
            DevicePolicyManager dpm = (DevicePolicyManager) activity.getSystemService(Context.DEVICE_POLICY_SERVICE);
            if (dpm == null) {
                return;
            }
            String pkg = activity.getPackageName();
            if (!dpm.isDeviceOwnerApp(pkg)) {
                return;
            }
            ComponentName admin = getComponentName(activity);

            try {
                dpm.setLockTaskPackages(admin, new String[]{pkg});
            } catch (Throwable ignored) {
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                try {
                    dpm.setLockTaskFeatures(admin, DevicePolicyManager.LOCK_TASK_FEATURE_NONE);
                } catch (Throwable ignored) {
                }
            }

            try {
                dpm.setGlobalSetting(admin, Settings.Global.STAY_ON_WHILE_PLUGGED_IN, "7");
            } catch (Throwable ignored) {
            }

            try {
                dpm.setSecureSetting(admin, "screensaver_enabled", "0");
            } catch (Throwable ignored) {
            }

            try {
                IntentFilter homeFilter = new IntentFilter(Intent.ACTION_MAIN);
                homeFilter.addCategory(Intent.CATEGORY_HOME);
                homeFilter.addCategory(Intent.CATEGORY_DEFAULT);
                dpm.addPersistentPreferredActivity(
                        admin,
                        homeFilter,
                        new ComponentName(activity, MainActivity.class)
                );
            } catch (Throwable ignored) {
            }
        } catch (Throwable ignored) {
        }
    }
}
