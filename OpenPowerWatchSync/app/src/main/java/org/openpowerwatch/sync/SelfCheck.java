package org.openpowerwatch.sync;

import android.app.AlarmManager;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.PowerManager;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Ревизор Open PW Sync: read-only самопроверка живого приложения.
 * Ничего не планирует и не отменяет. Без внешних зависимостей (только SDK Android).
 */
public final class SelfCheck {

    private static final Pattern MAC = Pattern.compile("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}");

    private SelfCheck() {}

    public static String runChecksText(Context ctx) {
        StringBuilder sb = new StringBuilder();
        sb.append("Ревизор Open PW Sync\n");
        sb.append("Android ").append(Build.VERSION.RELEASE)
          .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n\n");

        checkBluetooth(ctx, sb);       sb.append('\n');
        checkPermissions(ctx, sb);     sb.append('\n');
        checkBattery(ctx, sb);         sb.append('\n');
        checkExactAlarms(ctx, sb);     sb.append('\n');
        checkNotifications(ctx, sb);   sb.append('\n');
        checkWorkManager(ctx, sb);     sb.append('\n');
        checkSavedWatches(ctx, sb);    sb.append('\n');

        sb.append("Ревизор только читает состояние — ничего не меняет.");
        return sb.toString();
    }

    private static void checkBluetooth(Context ctx, StringBuilder sb) {
        sb.append("[Bluetooth]\n");
        try {
            BluetoothManager bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
            BluetoothAdapter adapter = (bm == null) ? null : bm.getAdapter();
            if (adapter == null) {
                sb.append("FAIL: адаптер недоступен\n");
            } else if (!adapter.isEnabled()) {
                sb.append("FAIL: Bluetooth выключен\n");
            } else {
                sb.append("OK: Bluetooth включён\n");
            }
        } catch (Throwable t) {
            sb.append("SKIP: не удалось прочитать состояние Bluetooth (")
              .append(t.getClass().getSimpleName()).append(")\n");
        }
    }

    private static void checkPermissions(Context ctx, StringBuilder sb) {
        sb.append("[Разрешения]\n");
        if (Build.VERSION.SDK_INT >= 31) {
            checkPerm(ctx, sb, android.Manifest.permission.BLUETOOTH_SCAN);
            checkPerm(ctx, sb, android.Manifest.permission.BLUETOOTH_CONNECT);
        }
        checkPerm(ctx, sb, android.Manifest.permission.ACCESS_FINE_LOCATION);
    }

    private static void checkPerm(Context ctx, StringBuilder sb, String name) {
        try {
            if (Build.VERSION.SDK_INT < 23) {
                sb.append("SKIP: ").append(name).append(" (API < 23)\n");
                return;
            }
            int r = ctx.checkSelfPermission(name);
            sb.append(r == android.content.pm.PackageManager.PERMISSION_GRANTED ? "OK: " : "FAIL: ")
              .append(name).append('\n');
        } catch (Throwable t) {
            sb.append("SKIP: ").append(name).append(" (")
              .append(t.getClass().getSimpleName()).append(")\n");
        }
    }

    private static void checkBattery(Context ctx, StringBuilder sb) {
        sb.append("[Оптимизация батареи]\n");
        try {
            PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            boolean ign = pm.isIgnoringBatteryOptimizations(ctx.getPackageName());
            if (ign) {
                sb.append("OK: оптимизация батареи выключена для приложения\n");
            } else {
                sb.append("WARN: оптимизация батареи АКТИВНА — фоновые задачи могут тормозить\n");
                sb.append("      Настройки -> Батарея -> не ограничивать для Open PW Sync\n");
            }
        } catch (Throwable t) {
            sb.append("SKIP: не удалось проверить (").append(t.getClass().getSimpleName()).append(")\n");
        }
    }

    private static void checkExactAlarms(Context ctx, StringBuilder sb) {
        sb.append("[Точные будильники]\n");
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
                boolean can = am.canScheduleExactAlarms();
                if (can) {
                    sb.append("OK: точные будильники разрешены\n");
                } else {
                    sb.append("WARN: точные будильники запрещены — отметки будут сдвигаться на минуты\n");
                }
            } else {
                sb.append("OK: разрешение не требуется (API < 31)\n");
            }
        } catch (Throwable t) {
            sb.append("SKIP: не удалось проверить (").append(t.getClass().getSimpleName()).append(")\n");
        }
    }

    private static void checkNotifications(Context ctx, StringBuilder sb) {
        sb.append("[Уведомления]\n");
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                checkPerm(ctx, sb, android.Manifest.permission.POST_NOTIFICATIONS);
            }
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationManager nm =
                        (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
                List<NotificationChannel> chans = nm.getNotificationChannels();
                if (chans == null || chans.isEmpty()) {
                    sb.append("WARN: каналы уведомлений не созданы\n");
                } else {
                    for (NotificationChannel c : chans) {
                        String verdict = (c.getImportance() == NotificationManager.IMPORTANCE_NONE)
                                ? "FAIL" : "OK";
                        sb.append(verdict).append(": канал \"").append(c.getId())
                          .append("\" (важность ").append(c.getImportance()).append(")\n");
                    }
                }
            } else {
                sb.append("OK: каналы не используются (API < 26)\n");
            }
        } catch (Throwable t) {
            sb.append("SKIP: не удалось проверить (").append(t.getClass().getSimpleName()).append(")\n");
        }
    }

    private static void checkWorkManager(Context ctx, StringBuilder sb) {
        sb.append("[Фоновые задачи]\n");
        try {
            androidx.work.WorkManager wm = androidx.work.WorkManager.getInstance(ctx);
            String[] tags = {"autosync", "sync", "sun", "sunset", "sunrise",
                             "weather", "vibe", "alarm", "summary", "mark"};
            int enqueued = 0, running = 0;
            for (String tag : tags) {
                List<androidx.work.WorkInfo> infos = wm.getWorkInfosByTag(tag).get();
                if (infos == null) continue;
                for (androidx.work.WorkInfo wi : infos) {
                    androidx.work.WorkInfo.State st = wi.getState();
                    if (st == androidx.work.WorkInfo.State.ENQUEUED) enqueued++;
                    else if (st == androidx.work.WorkInfo.State.RUNNING) running++;
                }
            }
            if (enqueued == 0 && running == 0) {
                sb.append("INFO: активных задач по известным тегам не найдено\n");
            } else {
                sb.append("OK: задач в очереди: ").append(enqueued)
                  .append(", выполняется: ").append(running).append('\n');
            }
        } catch (Throwable t) {
            sb.append("SKIP: WorkManager недоступен (").append(t.getClass().getSimpleName()).append(")\n");
        }
    }

    private static void checkSavedWatches(Context ctx, StringBuilder sb) {
        sb.append("[Сохранённые часы]\n");
        String[] prefNames = {
                ctx.getPackageName() + "_preferences",
                "settings", "prefs", "open_pw_sync", "OpenPWSync"
        };
        Set<String> macs = new LinkedHashSet<>();
        String foundFile = null;
        for (String name : prefNames) {
            try {
                SharedPreferences p = ctx.getSharedPreferences(name, Context.MODE_PRIVATE);
                Map<String, ?> all = p.getAll();
                if (all == null || all.isEmpty()) continue;
                for (Map.Entry<String, ?> e : all.entrySet()) {
                    String v = String.valueOf(e.getValue());
                    Matcher m = MAC.matcher(v);
                    while (m.find()) {
                        macs.add(m.group().toUpperCase());
                        foundFile = name;
                    }
                    String k = e.getKey().toLowerCase();
                    if (k.contains("mac") || k.contains("device") || k.contains("watch")) {
                        if (foundFile == null) foundFile = name;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        if (macs.isEmpty()) {
            sb.append("WARN: MAC-адреса не найдены в стандартных именах настроек\n");
            sb.append("      (ревизор перебрал: ").append(prefNames.length).append(" имён)\n");
        } else {
            sb.append("OK: найдено MAC: ").append(macs.size());
            if (foundFile != null) sb.append(" (файл: ").append(foundFile).append(")");
            sb.append('\n');
            for (String mac : macs) sb.append("      ").append(mac).append('\n');
        }
    }
}
