package org.openpowerwatch.sync;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.work.BackoffPolicy;
import androidx.work.Data;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.ExistingWorkPolicy;
import androidx.work.OneTimeWorkRequest;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkManager;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

// Предполагаем, что эти классы существуют в твоем проекте. 
// Если их нет, код не скомпилируется, но ошибки будут понятнее.
// import org.openpowerwatch.sync.SyncEngine; 
// import org.openpowerwatch.sync.LogStore;
// import org.openpowerwatch.sync.Vibro;
// import org.openpowerwatch.sync.SunTimes;
// import org.openpowerwatch.sync.AutoSyncWorker.AutoListener;

public class AutoSyncWorker extends Worker {

    private static final String WORK_NAME = "powerwatch-autosync";
    private static final String SUN_WORK_NAME = "powerwatch-sunsync";
    private static final String NIGHT_WORK_NAME = "powerwatch-backup-0100";
    private static final String MORNING_WORK_NAME = "powerwatch-backup-0600";
    private static final String BG_TEST_WORK_NAME = "powerwatch-bg-vibe-test";
    
    public static final String KEY_TYPE = "type";
    public static final String KEY_TIME = "scheduled_time";
    public static final String KEY_LAST_MARK = "last_sun_mark";
    private static final int SUN_ALARM_REQ = 1001;

    private static final String CH_OK = "vibe_mark_ok";
    private static final String CH_ERR = "vibe_mark_err";
    private static final long PAT_OK = {0, 600, 250, 150, 250, 150, 250, 600};
    private static final long PAT_ERR = {0, 75, 120, 75, 120, 75};

    private boolean lastOk;
    private final boolean partialSeen = {false};

    public AutoSyncWorker(@NonNull Context context, @NonNull WorkerParameters params) {
        super(context, params);
    }

    @NonNull
    @Override
    public Result doWork() {
        Context app = getApplicationContext();
        String kind = eventKind();
        long scheduledTime = getInputData().getLong(KEY_TIME, System.currentTimeMillis());

        // 1. ЛОГИКА БЭКАПА: Если это задача-страховка (01:00 или 06:00), делаем бэкап ПЕРЕД синком
        if (kind.contains("страховка")) {
            LogStore.add(app, "Автобэкап: запуск процедуры сохранения данных...");
            try {
                performBackup(app);
                LogStore.add(app, "Автобэкап: успешно сохранен");
            } catch (Exception e) {
                LogStore.add(app, "Автобэкап: ошибка! " + e.getMessage());
                // Не прерываем синк из-за ошибки бэкапа
            }
        }

        // 2. ВИБРО-ОТМЕТКА (старый код для тестов)
        if (kind.startsWith("sunvibe")) {
            String label = kind.endsWith("sunrise") ? "восход"
                    : kind.endsWith("sunset") ? "закат" : "фоно-тест";
            boolean vibeOn = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
                    .getBoolean("vibrate_on_sync", true);
            if (vibeOn) {
                LogStore.add(app, "Вибро-отметка (" + label + "): команда на часы");
                // Проверка на существование SyncEngine нужна, если класс не загружен
                if (SyncEngine.get(app) != null) {
                    SyncEngine.get(app).queueVibe(new byte {(byte)0x84, (byte)0x40});
                }
                Result r = syncAll();
                scheduleNextSunSync(app);
                return r;
            } else {
                LogStore.add(app, "Вибро-отметка (" + label + "): выключена галочкой");
                scheduleNextSunSync(app);
                return Result.success();
            }
        }

        // 3. ОСНОВНОЙ ПРОЦЕСС АВТОСИНКА
        setFlag(app, "sync_running", true);
        setLong(app, "sync_start_time", System.currentTimeMillis());
        LogStore.add(app, "Автосинк (" + kind + "): запуск");
        
        Result r;
        try {
            r = syncAll();
        } finally {
            setFlag(app, "sync_running", false);
            scheduleNextSunSync(app);
        }
        
        setLong(app, "last_sync_time", System.currentTimeMillis());
        setFlag(app, "last_sync_ok", lastOk);
        String state = lastOk ? "ok" : (partialSeen ? "partial" : "fail");
        app.getSharedPreferences("settings", Context.MODE_PRIVATE)
                .edit().putString("last_sync_state", state).apply();
        
        LogStore.add(app, "Автосинк (" + kind + "): результат — "
                + ("ok".equals(state) ? "успех"
                   : "partial".equals(state) ? "частично (не все часы)" : "ошибка"));

        boolean enabled = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
                .getBoolean("vibrate_on_sync", true);
        if (enabled && kind.startsWith("sunvibe")) {
            notifyMark(app, kind, lastOk || partialSeen, System.currentTimeMillis());
        }
        return r;
    }

    // --- НОВЫЙ МЕТОД: PERFORM BACKUP ---
    private void performBackup(Context context) throws Exception {
        String timestamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        String fileName = "backup_" + timestamp + ".json";
        
        JSONObject backupData = new JSONObject();
        
        // 1. Сохраняем список MAC-адресов часов
        Set<String> macs = SyncEngine.savedMacs(context);
        JSONArray macArray = new JSONArray();
        for (String mac : macs) macArray.put(mac);
        backupData.put("watches", macArray);
        
        // 2. Сохраняем настройки
        SharedPreferences sp = context.getSharedPreferences("settings", Context.MODE_PRIVATE);
        Map<String, ?> allPrefs = sp.getAll();
        JSONObject settingsObj = new JSONObject();
        for (Map.Entry<String, ?> entry : allPrefs.entrySet()) {
            settingsObj.put(entry.getKey(), entry.getValue());
        }
        backupData.put("settings", settingsObj);
        
        // 3. Записываем в файл во внутренней папке приложения
        File outputFile = new File(context.getFilesDir(), fileName);
        FileOutputStream fos = new FileOutputStream(outputFile);
        fos.write(backupData.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        fos.close();
        
        LogStore.add(context, "Бэкап создан: " + fileName);
    }
    // ----------------------------------

    private String eventKind() {
        String t = getInputData().getString(KEY_TYPE);
        if (t != null) return t;
        int hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
        return hour < 12 ? "sunrise" : "sunset";
    }

    private Result syncAll() {
        lastOk = false;
        partialSeen = false;
        Context app = getApplicationContext();
        BluetoothManager bm = (BluetoothManager) app.getSystemService(Context.BLUETOOTH_SERVICE);
        if (bm == null || bm.getAdapter() == null || !bm.getAdapter().isEnabled()) {
            LogStore.add(app, "Автосинк: Bluetooth выключен или недоступен");
            return Result.retry();
        }

        Set<String> macs = SyncEngine.savedMacs(app);
        if (macs.isEmpty()) {
            LogStore.add(app, "Автосинк: список часов пуст, синк пропущен");
            return Result.failure();
        }
        LogStore.add(app, "Автосинк: в очереди " + macs.size() + " час(ов)");

        final CountDownLatch latch = new CountDownLatch(1);
        final boolean anyOk = {false};
        Handler main = new Handler(Looper.getMainLooper());
        main.post(() -> {
            final SyncEngine engine = SyncEngine.get(app);
            if (engine.isBusy()) {
                LogStore.add(app, "Автосинк: движок занят другим синком, прогон пропущен");
                latch.countDown();
                return;
            }
            final SyncEngine.Listener prev = engine.getListener();
            engine.setListener(new AutoListener(engine, prev, app, latch, anyOk, partialSeen));
            engine.clearQueue();
            for (String m : macs) engine.queueMac(m);
            engine.startQueue(true);
        });
        try {
            if (!latch.await(3, TimeUnit.MINUTES)) {
                LogStore.add(app, "Автосинк: не дождался результата за 3 минуты");
                unwindListener(app);
                return Result.retry();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            unwindListener(app);
            return Result.retry();
        }
        lastOk = anyOk;
        if (anyOk || partialSeen) return Result.success();
        return Result.retry();
    }

    private static void unwindListener(Context app) {
        try {
            SyncEngine engine = SyncEngine.get(app);
            SyncEngine.Listener cur = engine.getListener();
            if (cur instanceof AutoListener) {
                engine.setListener(((AutoListener) cur).getPrev());
            }
        } catch (Exception ignored) {}
    }

    static final class AutoListener implements SyncEngine.Listener {
        private final SyncEngine engine;
        private final SyncEngine.Listener prev;
        private final Context app;
        private final CountDownLatch done;
        private final boolean anyOk;
        private final boolean partialSeen;
        private final Handler main = new Handler(Looper.getMainLooper());
        private boolean released = false;

        AutoListener(SyncEngine engine, SyncEngine.Listener prev, Context app,
                     CountDownLatch done, boolean anyOk, boolean partialSeen) {
            this.engine = engine;
            if (prev instanceof AutoListener) {
                this.prev = ((AutoListener) prev).getPrev();
            } else {
                this.prev = prev;
            }
            this.app = app;
            this.done = done;
            this.anyOk = anyOk;
            this.partialSeen = partialSeen;
        }

        SyncEngine.Listener getPrev() { return prev; }

        private synchronized void release(boolean ok) {
            if (released) return;
            released = true;
            anyOk = ok;
            engine.setListener(prev);
            done.countDown();
        }

        @Override public void onStatus(String s) {
            if (s != null && s.contains("PARTIAL")) partialSeen = true;
            String prefixed = "[Auto] " + s;
            SyncEngine.Listener ui = MainActivity.uiHook;
            boolean delivered = false;
            if (prev != null) { prev.onStatus(prefixed); delivered = true; }
            if (ui != null && ui != prev) { ui.onStatus(prefixed); delivered = true; }
            if (!delivered) LogStore.add(app, prefixed);
        }

        @Override public void onLog(String s) {
            String prefixed = "[Auto] " + s;
            SyncEngine.Listener ui = MainActivity.uiHook;
            if (prev != null) prev.onLog(prefixed);
            else if (ui != null) ui.onLog(prefixed);
            else LogStore.add(app, prefixed);
        }

        @Override public void onSyncResult(boolean ok) {
            main.post(() -> release(ok));
            String msg = "[Auto] finished, ok=" + ok;
            SyncEngine.Listener ui = MainActivity.uiHook;
            if (prev != null) prev.onLog(msg);
            else if (ui != null) ui.onLog(msg);
            else LogStore.add(app, msg);
        }

        @Override public void onScanFinished(Map<String, BluetoothDevice> found) { }
    }

    private static void setFlag(Context ctx, String key, boolean v) {
        ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putBoolean(key, v).apply();
    }
    private static void setLong(Context ctx, String key, long v) {
        ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putLong(key, v).apply();
    }

    public static void notifyMark(Context ctx, String label, boolean ok, long eventTime) {
        NotificationManager nm =
                (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        long pattern = ok ? PAT_OK : PAT_ERR;
        String channelId = ok ? CH_OK : CH_ERR;

        String title;
        String text;

        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(eventTime);
        int hour = cal.get(Calendar.HOUR_OF_DAY);
        int minute = cal.get(Calendar.MINUTE);
        String timeStr = hour + "-" + String.format(Locale.US, "%02d", minute);

        if (label.equals("восход")) {
            title = "Время восхода " + timeStr;
            text = "Встречаем новый день вместе с солнцем";
        } else if (label.equals("закат")) {
            title = "Время захода " + timeStr;
            text = "Солнце уходит спать";
        } else {
            title = "Отметка: " + label;
            text = "Вибрацию проигрывает система";
        }

        boolean viaSystem = false;
        if (nm != null && nm.areNotificationsEnabled()) {
            Notification n;
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationChannel ch = new NotificationChannel(channelId, "Вибро-отметки",
                        NotificationManager.IMPORTANCE_DEFAULT);
                ch.setSound(null, null);
                ch.enableVibration(true);
                ch.setVibrationPattern(pattern);
                ch.setShowBadge(false);
                nm.createNotificationChannel(ch);
                n = new Notification.Builder(ctx, channelId)
                        .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                        .setContentTitle(title)
                        .setContentText(text)
                        .setTimeoutAfter(20000)
                        .setAutoCancel(true)
                        .build();
            } else {
                n = new Notification.Builder(ctx)
                        .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                        .setContentTitle(title)
                        .setContentText(text)
                        .setVibrate(pattern)
                        .setAutoCancel(true)
                        .build();
            }
            nm.notify((int) (System.currentTimeMillis() & 0x7FFFFFFF), n);
            viaSystem = true;
            LogStore.add(ctx, "Вибро-отметка (" + label + "): уведомление отправлено — вибрирует система");
        }
        if (!viaSystem) {
            LogStore.add(ctx, "Вибро-отметка (" + label + "): уведомления запрещены — вибрируем напрямую");
            if (ok) Vibro.syncPattern(ctx); else Vibro.errorPattern(ctx);
        }
    }

    public static void vibrateByType(Context ctx, String type, boolean ok) {
        if (ok) Vibro.syncPattern(ctx); else Vibro.errorPattern(ctx);
    }

    public static void testBackgroundVibe(Context context) {
        Data data = new Data.Builder()
                .putString(KEY_TYPE, "sunvibe тест")
                .putLong(KEY_TIME, System.currentTimeMillis())
                .build();
        OneTimeWorkRequest request = new OneTimeWorkRequest.Builder(AutoSyncWorker.class)
                .setInitialDelay(60, TimeUnit.SECONDS)
                .setInputData(data)
                .build();
        WorkManager.getInstance(context).enqueueUniqueWork(
                BG_TEST_WORK_NAME, ExistingWorkPolicy.REPLACE, request);
        LogStore.add(context, "Фоно-тест: задача на вибрацию через 60 секунд");
    }

    public static final class SunAlarmReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            Context app = context.getApplicationContext();
            android.content.SharedPreferences sp =
                    app.getSharedPreferences("settings", Context.MODE_PRIVATE);
            if (!sp.getBoolean("autosync", false)) {
                LogStore.add(app, "Будильник: автосинк выключен, отметка пропущена");
                return;
            }
            long eventTime = intent.getLongExtra(KEY_TIME, 0);
            long now = System.currentTimeMillis();
            if (eventTime <= 0) eventTime = now;
            Calendar cal = Calendar.getInstance();
            cal.setTimeInMillis(eventTime);
            String label = cal.get(Calendar.HOUR_OF_DAY) < 12 ? "восход" : "закат";

            if (now < eventTime - 90_000L) {
                armSunAlarm(app, eventTime);
                String when = new SimpleDateFormat("HH:mm", Locale.getDefault())
                        .format(new Date(eventTime));
                LogStore.add(app, "Будильник пришёл рано — отметка (" + label
                        + ") отложена до " + when);
                return;
            }

            String fingerprint = new SimpleDateFormat("yyyyMMdd-HHmm", Locale.US)
                    .format(new Date(eventTime)) + "|" + label;
            String last = sp.getString(KEY_LAST_MARK, null);
            if (fingerprint.equals(last)) {
                LogStore.add(app, "Вибро-отметка (" + label + "): повтор этого события пропущен");
                scheduleNextSunAlarm(app);
                return;
            }
            sp.edit().putString(KEY_LAST_MARK, fingerprint).apply();

            boolean vibeOn = sp.getBoolean("vibrate_on_sync", true);
            if (vibeOn) {
                LogStore.add(app, "Вибро-отметка (" + label + "): точный будильник сработал");
                if (SyncEngine.get(app) != null) {
                    SyncEngine.get(app).queueVibe(new byte {(byte)0x84, (byte)0x40});
                }
                notifyMark(app, label, true, eventTime);
            } else {
                LogStore.add(app, "Вибро-отметка (" + label + "): выключена галочкой");
            }

            try {
                Data data = new Data.Builder()
                        .putString(KEY_TYPE, label.equals("восход") ? "sunrise" : "sunset")
                        .putLong(KEY_TIME, eventTime)
                        .build();
                WorkManager.getInstance(app).enqueue(
                        new OneTimeWorkRequest.Builder(AutoSyncWorker.class)
                                .setInputData(data).build());
            } catch (Exception e) {
                LogStore.add(app, "Будильник: не удалось поставить синк в очередь");
            }

            scheduleNextSunAlarm(app);
        }
    }

    private static PendingIntent sunPendingIntent(Context context, long eventTime) {
        Intent i = new Intent(context, SunAlarmReceiver.class).putExtra(KEY_TIME, eventTime);
        return PendingIntent.getBroadcast(context, SUN_ALARM_REQ, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private static boolean armSunAlarm(Context context, long at) {
        AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return false;
        PendingIntent pi = sunPendingIntent(context, at);
        boolean exact = true;
        if (Build.VERSION.SDK_INT >= 31) {
            try { exact = am.canScheduleExactAlarms(); } catch (Exception e) { exact = false; }
        }
        try {
            if (exact) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
            }
        } catch (SecurityException e) {
            exact = false;
            try {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
            } catch (Exception ignored) {}
        }
        return exact;
    }

    public static void scheduleNextSunSync(Context context) {
        scheduleNextSunAlarm(context);
    }

    public static void scheduleNextSunAlarm(Context context) {
        try {
            WorkManager.getInstance(context).cancelUniqueWork(SUN_WORK_NAME);
        } catch (Exception ignored) {}

        long now = System.currentTimeMillis();
        long next = SunTimes.nextEvent(now);
        if (next == -1) {
            LogStore.add(context, "Будильник: не удалось рассчитать восход/закат");
            return;
        }
        if (next <= now) next = SunTimes.nextEvent(now + 60_000L);
        if (next == -1) {
            LogStore.add(context, "Будильник: не удалось рассчитать восход/закат");
            return;
        }
        boolean exact = armSunAlarm(context, next);

        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(next);
        String label = cal.get(Calendar.HOUR_OF_DAY) < 12 ? "восход" : "закат";
        String when = new SimpleDateFormat("dd.MM HH:mm", Locale.getDefault()).format(new Date(next));
        LogStore.add(context, "Следующая вибро-отметка: " + label + " в " + when
                + (exact ? " (точный будильник)"
                         : " (неточный — разрешите точные будильники в настройках приложения)"));
    }

    public static void schedule(Context context, long intervalHours) {
        WorkManager wm = WorkManager.getInstance(context);
        wm.cancelUniqueWork(WORK_NAME);
        scheduleFixedBackup(context, NIGHT_WORK_NAME, 1);
        scheduleFixedBackup(context, MORNING_WORK_NAME, 6);
        scheduleNextSunAlarm(context);
        LogStore.add(context, "Автосинк включён: страховка 01:00 и 06:00 + по восходу/закату");
    }

    private static void scheduleFixedBackup(Context context, String workName, int hour) {
        String label = (hour < 10 ? "0" : "") + hour + ":00";
        Data data = new Data.Builder().putString(KEY_TYPE, "страховка " + label).build();
        PeriodicWorkRequest request = new PeriodicWorkRequest.Builder(AutoSyncWorker.class, 24, TimeUnit.HOURS)
                .setInitialDelay(delayUntilNextHour(hour), TimeUnit.MILLISECONDS)
                .setInputData(data)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.MINUTES)
                .build();
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                workName, ExistingPeriodicWorkPolicy.REPLACE, request);
    }

    private static long delayUntilNextHour(int hour) {
        Calendar now = Calendar.getInstance();
        Calendar target = (Calendar) now.clone();
        target.set(Calendar.HOUR_OF_DAY, hour);
        target.set(Calendar.MINUTE, 0);
        target.set(Calendar.SECOND, 0);
        target.set(Calendar.MILLISECOND, 0);
        if (!target.after(now)) target.add(Calendar.DAY_OF_YEAR, 1);
        return target.getTimeInMillis() - now.getTimeInMillis();
    }

    public static void runOnceNow(Context context) {
        LogStore.add(context, "Ручной запуск синка...");
        Data data = new Data.Builder().putString(KEY_TYPE, "manual_run").build();
        OneTimeWorkRequest request = new OneTimeWorkRequest.Builder(AutoSyncWorker.class)
                .setInputData(data).build();
        WorkManager.getInstance(context).enqueue(request);
    }
}
