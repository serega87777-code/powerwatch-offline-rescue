// SelfCheck.java — Ревизор Open PW Sync (самопроверка)
// Только чтение: ничего не планирует, не отменяет и не меняет.
// Вызывать ТОЛЬКО из UI (кнопка в MainActivity) — внутри есть блокирующий запрос к WorkManager.

package com.example.openpwsync; // ← ЗАМЕНИТЕ на пакет вашего приложения (тот же, что в MainActivity.java)

import android.Manifest;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.PowerManager;

import androidx.core.content.ContextCompat;
import androidx.work.WorkInfo;
import androidx.work.WorkManager;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

public final class SelfCheck {

    /** Теги WorkManager, по которым ищем активные задачи автосинка.
     *  Если у вас задачи называются иначе — впишите их теги сюда. */
    private static final String[] WORK_TAGS = {
            "autosync", "auto_sync", "sync", "AutoSyncWorker"
    };

    /** Имя SharedPreferences приложения. Если у вас другое — впишите сюда
     *  (первый аргумент всех getSharedPreferences(...) в проекте). */
    private static final String PREFS_NAME = "open_pw_sync_prefs";

    public static class Item {
        public final String level; // OK / WARN / FAIL / INFO
        public final String text;
        public Item(String level, String text) {
            this.level = level;
            this.text = text;
        }
        @Override
        public String toString() {
            return level + ": " + text;
        }
    }

    private SelfCheck() {
    }

    /** Полный прогон проверок. НЕ вызывать из главного потока. */
    public static List<Item> runChecks(Context ctx) {
        List<Item> out = new ArrayList<>();
        checkBluetooth(ctx, out);
        checkPermissions(ctx, out);
        checkBatteryOptimization(ctx, out);
        checkExactAlarms(ctx, out);
        checkNotifications(ctx, out);
        checkWorkManager(ctx, out);
        checkSavedWatches(ctx, out);
        return out;
    }

    /** Готовый текст отчёта — удобно показать в диалоге и скопировать в буфер. */
    public static String runChecksText(Context ctx) {
        List<Item> items = runChecks(ctx);
        int fails = 0, warns = 0;
        StringBuilder sb = new StringBuilder("Ревизор Open PW Sync\n");
        for (Item i : items) {
            if ("FAIL".equals(i.level)) fails++;
            if ("WARN".equals(i.level)) warns++;
            sb.append(i.toString()).append('\n');
        }
        sb.insert(0, "\n");
        sb.append("\nИтог: FAIL=").append(fails).append(", WARN=").append(warns)
                .append(", всего пунктов=").append(items.size());
        return sb.toString();
    }

    // ------------------------------------------------------------------

    private static boolean granted(Context ctx, String permission) {
        return ContextCompat.checkSelfPermission(ctx, permission)
                == PackageManager.PERMISSION_GRANTED;
    }

    private static void checkBluetooth(Context ctx, List<Item> out) {
        BluetoothManager bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter adapter = bm == null ? null : bm.getAdapter();
        if (adapter == null) {
            out.add(new Item("FAIL", "Bluetooth-адаптер недоступен (сервис не найден)"));
        } else if (!adapter.isEnabled()) {
            out.add(new Item("FAIL", "Bluetooth выключен — часы не будут найдены"));
        } else {
            out.add(new Item("OK", "Bluetooth включён"));
        }
    }

    private static void checkPermissions(Context ctx, List<Item> out) {
        if (Build.VERSION.SDK_INT >= 31) {
            boolean scan = granted(ctx, Manifest.permission.BLUETOOTH_SCAN);
            boolean connect = granted(ctx, Manifest.permission.BLUETOOTH_CONNECT);
            out.add(new Item(scan && connect ? "OK" : "FAIL",
                    "Разрешения BLE: SCAN=" + (scan ? "есть" : "НЕТ")
                            + ", CONNECT=" + (connect ? "есть" : "НЕТ")));
            // Служебная подсказка: на Android 12+ точная геолокация для BLE-скана не обязательна
            boolean loc = granted(ctx, Manifest.permission.ACCESS_FINE_LOCATION);
            out.add(new Item(loc ? "INFO" : "WARN",
                    "ACCESS_FINE_LOCATION=" + (loc ? "есть" : "нет")
                            + " (на Android 12+ не обязательно, если SCAN не требует локации)"));
        } else {
            boolean loc = granted(ctx, Manifest.permission.ACCESS_FINE_LOCATION);
            out.add(new Item(loc ? "OK" : "FAIL",
                    "Разрешение BLE (Android < 12): ACCESS_FINE_LOCATION="
                            + (loc ? "есть" : "НЕТ")));
        }
    }

    private static void checkBatteryOptimization(Context ctx, List<Item> out) {
        PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
        boolean ignored = pm != null && pm.isIgnoringBatteryOptimizations(ctx.getPackageName());
        if (ignored) {
            out.add(new Item("OK", "Оптимизация батареи: приложение не ограничено"));
        } else {
            out.add(new Item("WARN", "Оптимизация батареи ВКЛЮЧЕНА для приложения — "
                    + "фоновые задачи могут задерживаться на десятки минут. "
                    + "Настройки → Приложения → Open PW Sync → Батарея → «Не ограничивать»"));
        }
    }

    private static void checkExactAlarms(Context ctx, List<Item> out) {
        if (Build.VERSION.SDK_INT >= 31) {
            android.app.AlarmManager am =
                    (android.app.AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
            boolean can = am != null && am.canScheduleExactAlarms();
            if (can) {
                out.add(new Item("OK", "Точные будильники (AlarmManager): разрешены"));
            } else {
                out.add(new Item("WARN", "Точные будильники НЕ разрешены — "
                        + "вибро-отметки будут сдвигаться системой на минуты. "
                        + "Настройки → Приложения → Open PW Sync → Будильники и напоминания → разрешить"));
            }
        } else {
            out.add(new Item("INFO", "Точные будильники: отдельное разрешение не требуется (Android < 12)"));
        }
    }

    private static void checkNotifications(Context ctx, List<Item> out) {
        android.app.NotificationManager nm =
                (android.app.NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) {
            out.add(new Item("WARN", "Сервис уведомлений недоступен"));
            return;
        }
        boolean enabled = nm.areNotificationsEnabled();
        if (Build.VERSION.SDK_INT >= 33) {
            boolean post = granted(ctx, Manifest.permission.POST_NOTIFICATIONS);
            out.add(new Item(enabled && post ? "OK" : "FAIL",
                    "Уведомления разрешены=" + (enabled ? "да" : "НЕТ")
                            + ", POST_NOTIFICATIONS=" + (post ? "есть" : "НЕТ")));
        } else {
            out.add(new Item(enabled ? "OK" : "FAIL",
                    "Уведомления разрешены=" + (enabled ? "да" : "НЕТ")));
        }
        // Каналы: считаем живые (не отключённые пользователем)
        int total = 0, alive = 0;
        StringBuilder names = new StringBuilder();
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            for (android.app.NotificationChannel ch : nm.getNotificationChannels()) {
                total++;
                boolean aliveCh = ch.getImportance() != android.app.NotificationManager.IMPORTANCE_NONE;
                if (aliveCh) alive++;
                names.append(ch.getId());
                if (!aliveCh) names.append(" (ВЫКЛ)");
                names.append(", ");
            }
        } else {
            alive = 1; // до Android 8 каналов нет — уведомления работают без них
            names.append("каналов нет (Android < 8)");
        }
        String s = names.toString();
        if (s.endsWith(", ")) s = s.substring(0, s.length() - 2);
        out.add(new Item(alive > 0 ? "OK" : "WARN",
                "Каналы уведомлений: живых " + alive + " из " + total + " — " + s));
    }

    private static void checkWorkManager(Context ctx, List<Item> out) {
        int enqueued = 0, running = 0;
        boolean anyTagFound = false;
        try {
            WorkManager wm = WorkManager.getInstance(ctx);
            for (String tag : WORK_TAGS) {
                try {
                    List<WorkInfo> infos = wm.getWorkInfosByTag(tag).get(5, TimeUnit.SECONDS);
                    if (infos != null && !infos.isEmpty()) anyTagFound = true;
                    if (infos != null) {
                        for (WorkInfo wi : infos) {
                            if (wi.getState() == WorkInfo.State.ENQUEUED) enqueued++;
                            else if (wi.getState() == WorkInfo.State.RUNNING) running++;
                        }
                    }
                } catch (Exception ignored) {
                    // тег не найден или запрос не успел — не считаем ошибкой
                }
            }
            if (!anyTagFound) {
                out.add(new Item("WARN", "Активных задач WorkManager не найдено по тегам "
                        + java.util.Arrays.toString(WORK_TAGS) + " — если теги называются иначе, "
                        + "впишите их в шапке SelfCheck.java"));
            } else {
                out.add(new Item(running > 0 || enqueued > 0 ? "OK" : "WARN",
                        "WorkManager: активных=" + enqueued + ", выполняются=" + running));
            }
        } catch (IllegalStateException e) {
            out.add(new Item("FAIL", "WorkManager не инициализирован: " + e.getMessage()));
        }
    }

    private static void checkSavedWatches(Context ctx, List<Item> out) {
        try {
            SharedPreferences prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            Map<String, ?> all = prefs.getAll();
            List<String> found = new ArrayList<>();
            for (Map.Entry<String, ?> e : all.entrySet()) {
                String key = e.getKey() == null ? "" : e.getKey().toLowerCase(Locale.ROOT);
                if (key.contains("mac") || key.contains("device") || key.contains("watch")) {
                    Object v = e.getValue();
                    String repr = v == null ? "null" : v.toString();
                    if (repr.length() > 100) repr = repr.substring(0, 100) + "…";
                    found.add(e.getKey() + " = " + repr);
                }
            }
            if (found.isEmpty()) {
                out.add(new Item("WARN", "Ключи со списком часов в prefs «" + PREFS_NAME
                        + "» не найдены — проверьте имя prefs и ключей в шапке SelfCheck.java"));
            } else {
                out.add(new Item("OK", "Сохранённые часы: найдено записей " + found.size()));
                for (String f : found) out.add(new Item("INFO", "  " + f));
            }
        } catch (Exception e) {
            out.add(new Item("WARN", "Не удалось прочитать настройки: " + e.getMessage()));
        }
    }
}
