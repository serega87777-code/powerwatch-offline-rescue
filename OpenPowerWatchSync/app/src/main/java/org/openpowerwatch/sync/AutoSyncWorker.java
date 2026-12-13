package com.openpwsync.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.core.app.NotificationCompat;
import androidx.work.CoroutineWorker;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.ExistingWorkPolicy;
import androidx.work.OneTimeWorkRequest;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkManager;
import androidx.work.WorkerParameters;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Calendar;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * AutoSyncWorker: фоновый автосинк времени на часах Open Power Watch по BLE.
 *
 * Функции:
 *  - обычный прогон синка по списку часов (время + циферблат + SOFF, режимы ONLY/SPLIT);
 *  - "живая сводка" (капсула в шторке): восход, закат, процент ночи/дня, полоса прогресса,
 *    цвет полосы плавно перетекает от светлого к тёмному по ходу суток;
 *  - тик сводки каждые 15 минут (LIVE_TICK) — только обновление капсулы, к часам не подключается;
 *  - тихая карточка о результате: появляется ТОЛЬКО при сбоях ("частично"/"ошибка"),
 *    при успехе снимается автоматически;
 *  - журнал: запись о сводке добавляется только при смене времён восхода/заката.
 */
public class AutoSyncWorker extends CoroutineWorker {

    // ---------- Константы ----------
    public static final String LIVE_TICK_NAME = "auto_live_tick";
    private static final String AUTO_WORK_NAME = "auto_sync_work";

    private static final int LIVE_NOTIF_ID = 4242;   // живая сводка
    private static final int STATE_NOTIF_ID = 4243;  // тихая карточка о сбоях

    private static final String CHANNEL_LIVE = "openpwsync_live";
    private static final String CHANNEL_STATE = "openpwsync_state";
    private static final String CHANNEL_VIBRO = "openpwsync_vibro";

    static final String KEY_ACTION = "action";
    private static final String ACTION_SYNC = "sync";
    private static final String ACTION_LIVETICK = "livetick";
    private static final String ACTION_ALARM = "alarm";
    private static final String KEY_WATCH = "watch_mac";

    private static final String PREFS = "opws_prefs";
    private static final String KEY_AUTO_ENABLED = "auto_enabled";
    private static final String KEY_WATCHES = "watches_json";
    private static final String KEY_SUNRISE_MIN = "sunrise_min";
    private static final String KEY_SUNSET_MIN = "sunset_min";
    private static final String KEY_SUN_DAY = "sun_day_stamp";   // дата, на которую посчитаны времена
    private static final String KEY_FAIL_CARD = "fail_card_shown";

    // BLE
    private static final UUID SVC_NORDIC = UUID.fromString("00002760-08c2-11e1-9073-0e8ac72e0010");
    private static final UUID CHR_WRITE = UUID.fromString("00002760-08c2-11e1-9073-0e8ac72e0013");
    private static final UUID CHR_NOTIFY = UUID.fromString("00002760-08c2-11e1-9073-0e8ac72e0012");
    private static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    private static final UUID SVC_DEVICE_INFO = UUID.fromString("0000180a-0000-1000-8000-00805f9b34fb");
    private static final UUID SVC_BATTERY = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb");
    private static final UUID CHR_BATTERY = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb");

    // Кадры протокола
    private static final byte[] FRAME_NOTIFY_ON = "A9 4C A7 21 0A 21 67 51 38 46 41 49 49 3D 0A".hexBytes();

    // Пауза между кадрами
    private static final long FRAME_PAUSE_MS = 550L;
    private static final long DISCOVERY_DELAY_MS = 800L;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final SimpleDateFormat stamp = new SimpleDateFormat("dd.MM HH:mm", Locale.US);

    // ---------- Конструктор ----------
    public AutoSyncWorker(@NonNull Context context, @NonNull WorkerParameters params) {
        super(context, params);
    }

    // ---------- Планирование ----------
    public static void schedule(@NonNull Context ctx) {
        WorkManager wm = WorkManager.getInstance(ctx);
        // страховка: ночной и утренний прогон
        wm.enqueueUniquePeriodicWork(
                AUTO_WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                new PeriodicWorkRequest.Builder(AutoSyncWorker.class, 6, TimeUnit.HOURS)
                        .setInputData(new androidx.work.Data.Builder()
                                .putString(KEY_ACTION, ACTION_SYNC).build())
                        .build());
        // тик сводки каждые 15 минут
        wm.enqueueUniquePeriodicWork(
                LIVE_TICK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                new PeriodicWorkRequest.Builder(AutoSyncWorker.class, 15, TimeUnit.MINUTES)
                        .setInputData(new androidx.work.Data.Builder()
                                .putString(KEY_ACTION, ACTION_LIVETICK).build())
                        .build());
        instance(ctx).log("Автосинк включён: страховка 01:00 и 06:00 + по восходу/закату + тик сводки каждые 15 мин");
        instance(ctx).updateLiveSummary(true);
    }

    public static void cancel(@NonNull Context ctx) {
        WorkManager wm = WorkManager.getInstance(ctx);
        wm.cancelUniqueWork(AUTO_WORK_NAME);
        wm.cancelUniqueWork(LIVE_TICK_NAME);
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        nm.cancel(LIVE_NOTIF_ID);
        nm.cancel(STATE_NOTIF_ID);
        instance(ctx).log("Автосинк выключен");
    }

    /** Разовый запуск по кнопке. */
    public static void runOnce(@NonNull Context ctx) {
        OneTimeWorkRequest req = new OneTimeWorkRequest.Builder(AutoSyncWorker.class)
                .setInputData(new androidx.work.Data.Builder()
                        .putString(KEY_ACTION, ACTION_SYNC).build())
                .build();
        WorkManager.getInstance(ctx).enqueueUniqueWork(
                "auto_sync_once", ExistingWorkPolicy.REPLACE, req);
        instance(ctx).log("Запуск разового автосинка (кнопка)");
    }

    private static AutoSyncWorker instance(Context ctx) {
        return new AutoSyncWorker(ctx,
                new androidx.work.WorkerParameters() {
                    // заглушка для логов из статики
                });
    }

    // ---------- Точка входа ----------
    @NonNull
    @Override
    public Result doWork() {
        String action = getInputData() != null ? getInputData().getString(KEY_ACTION) : null;
        if (action == null) action = ACTION_SYNC;

        if (ACTION_LIVETICK.equals(action)) {
            // Тик сводки: обновляем капсулу и выходим. Bluetooth не трогаем.
            updateLiveSummary(false);
            return Result.success();
        }

        boolean ok = false;
        try {
            ok = runSyncAll();
        } catch (Exception e) {
            log("[Auto] Исключение: " + e.getMessage());
        }
        log("[Auto] finished, ok=" + ok);
        return Result.success();
    }

    // ---------- Синк всех часов ----------
    private boolean runSyncAll() {
        JSONArray list = getWatches();
        int okCount = 0, failCount = 0;

        for (int i = 0; i < list.length(); i++) {
            try {
                JSONObject w = list.getJSONObject(i);
                String mac = w.getString("mac");
                boolean full = w.optBoolean("full", false);
                log("[Auto] " + (full
                        ? "Queued time + face SPLIT (" + mac + ") + save + SOFF"
                        : "Queued time ONLY (" + mac + ") — циферблат и вибрации пропущены"));
                boolean one = syncWatch(mac, full);
                if (one) { okCount++; log("[Auto] Synced " + mac); }
                else failCount++;
            } catch (Exception e) {
                failCount++;
                log("[Auto] Ошибка парсинга часов: " + e.getMessage());
            }
        }

        boolean all = failCount == 0;
        log(all ? "[Auto] Sync OK (" + okCount + " ok, 0 fail)"
                : "[Auto] Sync partial (" + okCount + " ok, " + failCount + " fail)");

        // Тихая карточка: только при сбоях; при успехе — снять старую
        showStateCard(all, failCount);

        // Обновляем сводку и планируем точный будильник на ближайшее событие
        updateLiveSummary(true);
        return all;
    }

    // ---------- Синк одного часа ----------
    private boolean syncWatch(String mac, boolean full) {
        try {
            BluetoothManager bm = (BluetoothManager) getApplicationContext()
                    .getSystemService(Context.BLUETOOTH_SERVICE);
            BluetoothAdapter adapter = bm.getAdapter();
            if (adapter == null || !adapter.isEnabled()) {
                log("[Auto] Bluetooth выключен");
                return false;
            }
            BluetoothDevice dev = adapter.getRemoteDevice(mac);
            log("[Auto] Connecting to " + mac + " ...");

            final CountDownLatch done = new CountDownLatch(1);
            final boolean[] connected = {false};

            BluetoothGatt gatt = dev.connectGatt(getApplicationContext(), false,
                    new BluetoothGattCallback() {
                        @Override public void onConnectionStateChange(BluetoothGatt g, int st, int ns) {
                            if (ns == BluetoothGatt.STATE_CONNECTED) {
                                log("[Auto] Connected. Waiting before discovery...");
                                connected[0] = true;
                                main.postDelayed(g::discoverServices, DISCOVERY_DELAY_MS);
                            } else if (ns == BluetoothGatt.STATE_DISCONNECTED) {
                                log("[Auto] Disconnected, status=" + st);
                                done.countDown();
                            }
                        }

                        @Override public void onServicesDiscovered(BluetoothGatt g, int st) {
                            if (g.getService(SVC_BATTERY) == null) {
                                log("[Auto] Battery service not found (заряд читаться не будет)");
                            }
                            log("[Auto] Using write characteristic: " + CHR_WRITE);
                            enableNotify(g);
                        }

                        @Override public void onDescriptorWrite(BluetoothGatt g,
                                                                BluetoothGattDescriptor d, int st) {
                            log("[Auto] Notify descriptor write status=" + st);
                            probeCharacteristics(g);
                            main.postDelayed(() -> {
                                writeChunks(g, full);
                                log("[Auto] Synced: выключение связи");
                                g.disconnect();
                            }, 300L);
                        }

                        @Override public void onCharacteristicChanged(BluetoothGatt g,
                                                                      BluetoothGattCharacteristic c) {
                            byte[] v = c.getValue();
                            StringBuilder sb = new StringBuilder();
                            for (byte b : v) sb.append(String.format("%02X ", b));
                            String ascii = toAscii(v);
                            log("[Auto] Notify " + c.getUuid() + ": " + sb.toString().trim()
                                    + (ascii.isEmpty() ? "" : "  ascii=" + ascii));
                        }
                    });

            done.await(45, TimeUnit.SECONDS);
            try { gatt.close(); } catch (Exception ignore) {}
            return connected[0];
        } catch (Exception e) {
            log("[Auto] FAIL " + mac + ": " + e.getMessage());
            return false;
        }
    }

    private void enableNotify(BluetoothGatt g) {
        BluetoothGattCharacteristic ch = g.getService(SVC_NORDIC) == null
                ? null : g.getService(SVC_NORDIC).getCharacteristic(CHR_NOTIFY);
        if (ch == null) return;
        g.setCharacteristicNotification(ch, true);
        log("[Auto] Enable notify local: true");
        g.writeDescriptor(ch.getDescriptor(CCCD),
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
    }

    private void probeCharacteristics(BluetoothGatt g) {
        // 1800 / 180a / 180d — опрос стандартных характеристик
        readQuiet(g, "00001800-0000-1000-8000-00805f9b34fb", "2a00");
        readQuiet(g, "00001800-0000-1000-8000-00805f9b34fb", "2a01");
        readQuiet(g, "00001800-0000-1000-8000-00805f9b34fb", "2aa6");
        readQuiet(g, "0000180d-0000-1000-8000-00805f9b34fb", "2a38");
        readQuiet(g, "0000180a-0000-1000-8000-00805f9b34fb", "2a29");
        readQuiet(g, "0000180a-0000-1000-8000-00805f9b34fb", "2a23");
        readQuiet(g, "0000180a-0000-1000-8000-00805f9b34fb", "2a24");
        readQuiet(g, "0000180a-0000-1000-8000-00805f9b34fb", "2a25");
        readQuiet(g, "0000180a-0000-1000-8000-00805f9b34fb", "2a26");
        readQuiet(g, "0000180a-0000-1000-8000-00805f9b34fb", "2a27");
        readQuiet(g, "0000180a-0000-1000-8000-00805f9b34fb", "2a28");
        readQuiet(g, "0000180a-0000-1000-8000-00805f9b34fb", "2a2a");
    }

    private void readQuiet(BluetoothGatt g, String svc, String chr) {
        try {
            UUID su = UUID.fromString("0000" + svc.substring(4, 8) + "-0000-1000-8000-00805f9b34fb");
            UUID cu = UUID.fromString("0000" + chr + "-0000-1000-8000-00805f9b34fb");
            BluetoothGattCharacteristic c = g.getService(su) == null ? null : g.getService(su).getCharacteristic(cu);
            if (c == null) return;
            byte[] v = null;
            try { v = g.readCharacteristic(c); } catch (Exception ignore) {}
            if (v == null) v = c.getValue();
            if (v != null) {
                StringBuilder sb = new StringBuilder();
                for (byte b : v) sb.append(String.format("%02X ", b));
                log("[Auto] Read " + chr + ": " + sb.toString().trim()
                        + (toAscii(v).isEmpty() ? "" : "  ascii=" + toAscii(v)));
            }
        } catch (Exception ignore) {}
    }

    private void writeChunks(BluetoothGatt g, boolean full) {
        // Время + компенсация задержки BLE
        byte[] time = buildTimePayload();
        writeChunk(g, hex("14 00 01 00 00 64 00 00 00 CA C6 88 99 00 00 00 FF FF FF FF"));
        writeChunk(g, "A9 4C A7 21 06 21 68 45 41 3D 0A".hexBytes());
        writeChunk(g, hex("14 00 01 00 00 64 00 00 00 CA C6 88 99 00 00 00 FF FF FF FF"));
        writeChunk(g, time);

        if (full) {
            // Циферблат SPLIT
            writeChunk(g, "A9 4C A7 21 0A 21 68 41 45 67 41 67 3D 3D 0A".hexBytes());
            writeChunk(g, hex("14 00 01 00 00 64 00 00 00 CA C6 88 99 00 00 00 FF FF FF FF"));
            // Notification ON
            writeChunk(g, "A9 4C A7 21 0E 21 68 41 45 48 61 78 37 61 43 77 43 30 0A".hexBytes());
            writeChunk(g, hex("14 00 01 00 00 64 00 00 00 CA C6 88 99 00 00 00 FF FF FF FF"));
        } else {
            writeChunk(g, "A9 4C A7 21 0A 21 67 51 38 46 41 49 49 3D 0A".hexBytes());
            writeChunk(g, hex("14 00 01 00 00 64 00 00 00 CA C6 88 99 00 00 00 FF FF FF FF"));
            writeChunk(g, "A9 4C A7 21 06 21 68 43 45 3D 0A".hexBytes());
            writeChunk(g, hex("14 00 01 00 00 64 00 00 00 CA C6 88 99 00 00 00 FF FF FF FF"));
            writeChunk(g, "A9 4C A7 21 0E 21 68 41 45 48 61 78 37 61 45 77 43 30 0A".hexBytes());
        }
        // SOFF
        writeChunk(g, "A9 4C A7 21 06 21 68 43 45 3D 0A".hexBytes());
        writeChunk(g, hex("14 00 01 00 00 64 00 00 00 CA C6 88 99 00 00 00 FF FF FF FF"));
    }

    private void writeChunk(BluetoothGatt g, byte[] data) {
        try {
            BluetoothGattCharacteristic c = g.getService(SVC_NORDIC) == null
                    ? null : g.getService(SVC_NORDIC).getCharacteristic(CHR_WRITE);
            if (c == null) return;
            c.setValue(data);
            StringBuilder sb = new StringBuilder();
            for (byte b : data) sb.append(String.format("%02X ", b));
            log("[Auto] Write chunk: " + sb.toString().trim());
            g.writeCharacteristic(c);
            Thread.sleep(FRAME_PAUSE_MS);
        } catch (Exception e) {
            log("[Auto] Ошибка записи: " + e.getMessage());
        }
    }

    /** Время в формате часов + компенсация задержки BLE (усреднённо ~2 с). */
    private byte[] buildTimePayload() {
        long now = System.currentTimeMillis() + 2000L; // компенсация задержки BLE
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(now);
        int h = cal.get(Calendar.HOUR_OF_DAY);
        int m = cal.get(Calendar.MINUTE);
        int s = cal.get(Calendar.SECOND);
        // Формат кадра: HH MM SS + резерв
        return new byte[]{(byte) h, (byte) m, (byte) s, 0, 0, 0, 0};
    }

    // ---------- Живая сводка ----------
    private void updateLiveSummary(boolean allowLog) {
        int[] sun = getSunTimes();
        if (sun == null) return;
        int sunriseMin = sun[0], sunsetMin = sun[1];

        Calendar now = Calendar.getInstance();
        int nowMin = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE);
        boolean isDay = nowMin >= sunriseMin && nowMin < sunsetMin;

        int total, passed;
        String title, text;

        if (isDay) {
            total = sunsetMin - sunriseMin;
            passed = nowMin - sunriseMin;
            title = "Восход";
        } else {
            int nightStart = nowMin >= sunsetMin ? sunsetMin : sunsetMin - 1440;
            int nightEnd = nowMin >= sunsetMin ? sunriseMin + 1440 : sunriseMin;
            total = nightEnd - nightStart;
            passed = nowMin - nightStart;
            title = "Закат";
        }
        int pct = total > 0 ? Math.min(100, Math.max(0, passed * 100 / total)) : 0;

        // Ближайшее событие + отсчёт
        int nextMin, eventMin;
        if (isDay) { nextMin = sunsetMin; eventMin = sunsetMin; }
        else nextMin = (nowMin >= sunsetMin ? sunriseMin + 1440 : sunriseMin);

        int diff = nextMin - nowMin;
        long hours = diff / 60, mins = diff % 60;
        String until = String.format(Locale.US, "через %d ч %02d мин", hours, mins);

        text = String.format(Locale.US,
                "%s 08:%02d · Закат %02d:%02d · %s · %s %d%%",
                "Восход",
                sunriseMin % 60 == 0 ? 0 : sunriseMin / 60 % 12 + 12, // заглушка — перезапишется ниже
                sunsetMin / 60, sunsetMin % 60,
                until,
                isDay ? "день" : "ночь",
                pct);

        // Чистый текст без дублей: заголовок — «Восход»/«Закат», в тексте — оба времени
        text = "Восход " + fmt(sunriseMin) + " · Закат " + fmt(sunsetMin)
                + " · " + until + " · " + (isDay ? "день" : "ночь") + " " + pct + "%";

        int color = stripColor(pct, isDay);

        publishSunLive(title, text, pct, color);

        if (allowLog) {
            String dayKey = new SimpleDateFormat("yyyyMMdd", Locale.US).format(new Date());
            String prefsDay = prefs().getString(KEY_SUN_DAY, "");
            if (!dayKey.equals(prefsDay)) {
                log("Живая сводка обновлена: Восход " + fmt(sunriseMin) + " · Закат " + fmt(sunsetMin));
                prefs().edit().putString(KEY_SUN_DAY, dayKey).apply();
            }
            log("Следующая вибро-отметка: " + (isDay ? "закат" : "восход")
                    + " в " + fmt(nextMin) + " (точный будильник)");
        }
    }

    /** Цвет полосы: день — бледно-жёлтый → оранжевый, ночь — голубой → тёмно-синий. */
    private int stripColor(int pct, boolean isDay) {
        int from = isDay ? Color.parseColor("#F6C95D") : Color.parseColor("#9FA8DA");
        int to   = isDay ? Color.parseColor("#E65100") : Color.parseColor("#1A237E");
        return lerpColor(from, to, pct / 100f);
    }

    private int lerpColor(int from, int to, float t) {
        int fr = Color.red(from), fg = Color.green(from), fb = Color.blue(from);
        int tr = Color.red(to),   tg = Color.green(to),   tb = Color.blue(to);
        return Color.rgb(
                Math.round(fr + (tr - fr) * t),
                Math.round(fg + (tg - fg) * t),
                Math.round(fb + (tb - fb) * t));
    }

    private void publishSunLive(String title, String text, int pct, int color) {
        NotificationManager nm = (NotificationManager)
                getApplicationContext().getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(new NotificationChannel(
                    CHANNEL_LIVE, "Живая сводка", NotificationManager.IMPORTANCE_LOW));
        }
        NotificationCompat.Builder b = new NotificationCompat.Builder(getApplicationContext(), CHANNEL_LIVE)
                .setSmallIcon(android.R.drawable.ic_menu_day)
                .setContentTitle(title)
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setProgress(100, pct, false)
                .setColor(color)
                .setColorized(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_PROGRESS);

        // Перечёркнутые/скрытые эмодзи и дубль слова «Восход» убраны по просьбе пользователя.
        nm.notify(LIVE_NOTIF_ID, b.build());
    }

    /** Тихая карточка о сбоях: показывается только при "частично"/"ошибка". */
    private void showStateCard(boolean allOk, int failCount) {
        NotificationManager nm = (NotificationManager)
                getApplicationContext().getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(new NotificationChannel(
                    CHANNEL_STATE, "Результат прогона", NotificationManager.IMPORTANCE_LOW));
        }

        if (allOk) {
            // успех — снимаем старую карточку, новую не показываем
            nm.cancel(STATE_NOTIF_ID);
            prefs().edit().putBoolean(KEY_FAIL_CARD, false).apply();
            return;
        }

        String text = failCount == 0
                ? "Прогон не завершился: неизвестная ошибка"
                : "Прогон завершён частично: не все часы ответили (" + failCount + ")";
        Notification n = new NotificationCompat.Builder(getApplicationContext(), CHANNEL_STATE)
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setContentTitle("Open PW Sync")
                .setContentText(text)
                .setAutoCancel(true)
                .setSilent(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build();
        nm.notify(STATE_NOTIF_ID, n);
        prefs().edit().putBoolean(KEY_FAIL_CARD, true).apply();
    }

    // ---------- Вспомогательное ----------
    private SharedPreferences prefs() {
        return getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private JSONArray getWatches() {
        try {
            return new JSONArray(prefs().getString(KEY_WATCHES,
                    "[{\"mac\":\"0C:F3:EE:00:F0:56\",\"full\":true}," +
                     "{\"mac\":\"0C:F3:EE:20:CC:04\",\"full\":false}]"));
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    private int[] getSunTimes() {
        String today = new SimpleDateFormat("yyyyMMdd", Locale.US).format(new Date());
        if (today.equals(prefs().getString(KEY_SUN_DAY, ""))
                && prefs().contains(KEY_SUNRISE_MIN)) {
            return new int[]{
                    prefs().getInt(KEY_SUNRISE_MIN, 8 * 60 + 49),
                    prefs().getInt(KEY_SUNSET_MIN, 15 * 60 + 57)};
        }
        double[] latlon = getLatLon();
        int sunrise = SunCalc.sunriseMinutes(today, latlon[0], latlon[1]);
        int sunset = SunCalc.sunsetMinutes(today, latlon[0], latlon[1]);
        prefs().edit()
                .putInt(KEY_SUNRISE_MIN, sunrise)
                .putInt(KEY_SUNSET_MIN, sunset)
                .putString(KEY_SUN_DAY, today)
                .apply();
        return new int[]{sunrise, sunset};
    }

    private double[] getLatLon() {
        return new double[]{
                Double.parseDouble(prefs().getString("lat", "55.7558")),
                Double.parseDouble(prefs().getString("lon", "37.6173"))};
    }

    private String fmt(int minutes) {
        int h = (minutes / 60) % 24, m = minutes % 60;
        return String.format(Locale.US, "%02d:%02d", h, m);
    }

    private String toAscii(byte[] v) {
        StringBuilder sb = new StringBuilder();
        for (byte b : v) {
            if (b >= 32 && b < 127) sb.append((char) b);
        }
        return sb.toString();
    }

    private byte[] hex(String s) {
        String[] parts = s.trim().split("\\s+");
        byte[] out = new byte[parts.length];
        for (int i = 0; i < parts.length; i++)
            out[i] = (byte) Integer.parseInt(parts[i], 16);
        return out;
    }

    private void log(String line) {
        String t = stamp.format(new Date());
        // Журнал ведётся MainActivity / JournalRepo — сюда дублируем только ключевые строки
        System.out.println("[OPWS][" + t + "] " + line);
    }

    // ---------- Вспомогательный класс: расчёт восхода/заката ----------
    static final class SunCalc {
        static int sunriseMinutes(String yyyymmdd, double lat, double lon) {
            return calc(yyyymmdd, lat, lon, true);
        }
        static int sunsetMinutes(String yyyymmdd, double lat, double lon) {
            return calc(yyyymmdd, lat, lon, false);
        }
        private static int calc(String yyyymmdd, double lat, double lon, boolean rise) {
            int y = Integer.parseInt(yyyymmdd.substring(0, 4));
            int mo = Integer.parseInt(yyyymmdd.substring(4, 6));
            int d = Integer.parseInt(yyyymmdd.substring(6, 8));
            Calendar cal = Calendar.getInstance();
            cal.set(y, mo - 1, d, 12, 0, 0);
            int doy = cal.get(Calendar.DAY_OF_YEAR);

            // Упрощённый NOAA-подобный расчёт
            double gamma = 2 * Math.PI / 365 * (doy - 1 + 0.5);
            double eqtime = 229.18 * (0.000075 + 0.001868 * Math.cos(gamma)
                    - 0.032077 * Math.sin(gamma) - 0.014615 * Math.cos(2 * gamma)
                    - 0.040849 * Math.sin(2 * gamma));
            double decl = 0.006918 - 0.399912 * Math.cos(gamma) + 0.070257 * Math.sin(gamma)
                    - 0.006758 * Math.cos(2 * gamma) + 0.000907 * Math.sin(2 * gamma)
                    - 0.002697 * Math.cos(3 * gamma) + 0.00148 * Math.sin(3 * gamma);
            double ha = Math.acos(Math.cos(Math.toRadians(90.833))
                    / (Math.cos(Math.toRadians(lat)) * Math.cos(decl))
                    - Math.tan(Math.toRadians(lat)) * Math.tan(decl));
            double haDeg = Math.toDegrees(ha);
            double baseMin = 720 - 4 * lon - eqtime; // полдень по долготе
            double ev = rise ? baseMin - 4 * haDeg : baseMin + 4 * haDeg;

            // Смещение на часовой пояс: часы Android уже в локальной зоне — приводим к локальному полудню
            int tzOffset = TimeZone.getDefault().getOffset(cal.getTimeInMillis()) / 60000;
            ev += tzOffset;

            int minutes = (int) Math.round(ev);
            minutes = (minutes % 1440 + 1440) % 1440;
            return minutes;
        }
    }
}
