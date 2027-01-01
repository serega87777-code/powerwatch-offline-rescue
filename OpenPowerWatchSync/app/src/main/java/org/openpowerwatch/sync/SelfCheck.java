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

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Ревизор Open PW Sync: read-only самопроверка живого приложения.
 * Ничего не планирует и не отменяет. Без внешних зависимостей (только SDK Android).
 *
 * Доработка 01.01 (ФИЧА 1 по бэклогу v2):
 *  - Сохранённые часы теперь читаются из SyncEngine.savedMacs (настоящий список,
 *    а не регексп по файлам; регексп оставлен как запасной путь, если список пуст).
 *  - Для каждого часа показывается режим: обычный / пауза / за стеной / только время.
 *  - Новая секция [Очередь досылки]: сводка PendingMarksStore (новые фичи ревизор видит).
 *  - Новая секция [Погодная отметка]: что обещает прогноз и когда прозвенит будильник.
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
        checkPendingMarks(ctx, sb);    sb.append('\n');
        checkWeatherMark(ctx, sb);     sb.append('\n');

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
        Set<String> macs = new LinkedHashSet<>();
        try {
            // Основной путь: настоящий список из SyncEngine.
            macs.addAll(SyncEngine.savedMacs(ctx));
        } catch (Throwable ignored) {}

        if (macs.isEmpty()) {
            // Запасной путь: регексп по файлам настроек (как было раньше).
            String[] prefNames = {
                    ctx.getPackageName() + "_preferences",
                    "settings", "prefs", "open_pw_sync", "OpenPWSync"
            };
            for (String name : prefNames) {
                try {
                    SharedPreferences p = ctx.getSharedPreferences(name, Context.MODE_PRIVATE);
                    Map<String, ?> all = p.getAll();
                    if (all == null || all.isEmpty()) continue;
                    for (Map.Entry<String, ?> e : all.entrySet()) {
                        String v = String.valueOf(e.getValue());
                        Matcher m = MAC.matcher(v);
                        while (m.find()) macs.add(m.group().toUpperCase(Locale.US));
                    }
                } catch (Throwable ignored) {
                }
            }
        }

        if (macs.isEmpty()) {
            sb.append("WARN: MAC-адреса не найдены — список часов пуст\n");
            return;
        }
        sb.append("OK: найдено часов: ").append(macs.size()).append('\n');
        try {
            SharedPreferences sp = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE);
            for (String mac : macs) {
                String mode = sp.getString("mode_" + mac, "normal");
                String modeText;
                boolean timeOnly = SyncEngine.isTimeOnlyMac(ctx, mac);
                if ("pause".equals(mode)) modeText = "ПАУЗА — отметки и синк не приходят";
                else if ("night".equals(mode)) modeText = "за стеной — только ночные страховки (01:00/06:00)";
                else modeText = "обычный";
                int batt = SyncEngine.lastBattFor(ctx, mac);
                sb.append("      ").append(mac).append(" — ").append(modeText);
                if (timeOnly) sb.append(" [ТОЛЬКО ВРЕМЯ: сильные отметки на эти часы не идут]");
                if (batt >= 0) sb.append(", заряд ").append(batt).append("%");
                sb.append('\n');
            }
        } catch (Throwable t) {
            sb.append("SKIP: режимы часов не прочитаны (").append(t.getClass().getSimpleName()).append(")\n");
        }
    }

    /** Секция по очереди досылки (ФИЧА 2): ревизор видит новые фичи сам. */
    private static void checkPendingMarks(Context ctx, StringBuilder sb) {
        sb.append("[Очередь досылки]\n");
        try {
            String d = PendingMarksStore.describe(ctx);
            if (d == null || d.trim().isEmpty()) {
                sb.append("INFO: очередь пуста — все отметки отыграны или досланы\n");
            } else {
                sb.append(d.trim()).append('\n');
            }
        } catch (Throwable t) {
            sb.append("SKIP: очередь недоступна (").append(t.getClass().getSimpleName()).append(")\n");
        }
    }

    /** Секция по погодной отметке: что обещает прогноз и когда прозвенит будильник. */
    private static void checkWeatherMark(Context ctx, StringBuilder sb) {
        sb.append("[Погодная отметка]\n");
        try {
            long at = Weather.scheduledVibeAt(ctx);
            if (at > System.currentTimeMillis()) {
                String when = new SimpleDateFormat("dd.MM HH:mm", Locale.getDefault())
                        .format(new Date(at));
                sb.append("OK: осадки обещаны — вибро-отметка запланирована на ").append(when).append('\n');
            } else {
                sb.append("INFO: осадков в ближайшем прогнозе нет — отметка не запланирована\n");
            }
            String line = Weather.cached(ctx);
            if (line != null && !line.isEmpty()) {
                sb.append("      Текущая погода (кэш): ").append(line).append('\n');
            } else {
                sb.append("      Кэш погоды пуст — сводка обновится на ближайшем тике\n");
            }
        } catch (Throwable t) {
            sb.append("SKIP: погода недоступна (").append(t.getClass().getSimpleName()).append(")\n");
        }
    }
}
