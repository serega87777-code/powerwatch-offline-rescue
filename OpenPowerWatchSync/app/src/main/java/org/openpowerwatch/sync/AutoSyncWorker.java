package org.openpowerwatch.sync;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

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

import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Background auto-sync.
 * Режим: синк на страховки 01:00 и 06:00; по восходу/закату — только вибро-отметка.
 * Вибрация теперь идёт через системное уведомление: канал с нашим паттерном,
 * проигрывает её сама система Android — фоновые ограничения прошивки её не глушат.
 * Если уведомления запрещены — честный откат на прямой вибромотор.
 */
public class AutoSyncWorker extends Worker {

    private static final String WORK_NAME = "powerwatch-autosync";
    private static final String SUN_WORK_NAME = "powerwatch-sunsync";
    private static final String NIGHT_WORK_NAME = "powerwatch-backup-0100";
    private static final String MORNING_WORK_NAME = "powerwatch-backup-0600";
    private static final String BG_TEST_WORK_NAME = "powerwatch-bg-vibe-test";
    private static final String KEY_TYPE = "type";

    /** Каналы отметок: отдельные для успеха и ошибки — у каждого свой паттерн. */
    private static final String CH_OK = "vibe_mark_ok";
    private static final String CH_ERR = "vibe_mark_err";
    /** Успех: Д-К-К-К-Д (длинный, три коротких, длинный). */
    private static final long[] PAT_OK = {0, 600, 250, 150, 250, 150, 250, 600};
    /** Ошибка: три коротких. */
    private static final long[] PAT_ERR = {0, 75, 120, 75, 120, 75};

    private boolean lastOk;
    private final boolean[] partialSeen = {false};

    public AutoSyncWorker(@NonNull Context context, @NonNull WorkerParameters params) {
        super(context, params);
    }

    @NonNull
    @Override
    public Result doWork() {
        Context app = getApplicationContext();
        String kind = eventKind();
        // Вибро-отметка: по восходу/закату только вибрируем, часы не трогаем.
        if (kind.startsWith("sunvibe")) {
    String label = kind.endsWith("sunrise") ? "восход"
            : kind.endsWith("sunset") ? "закат" : "фоно-тест";
    boolean vibeOn = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
            .getBoolean("vibrate_on_sync", true);
    if (vibeOn) {
        notifyMark(app, label, true);
        
        // ДОБАВЛЕНО: перебор команд вибрации
Set<String> macs = SyncEngine.savedMacs(app);
for (final String mac : macs) {
    final SyncEngine engine = SyncEngine.get(app);
    
    // 1. Скрыть анимацию синка (84 41)
    new Handler(Looper.getMainLooper()).postDelayed(() -> {
        engine.sendVibeCommand(mac, new byte[]{(byte) 0x84, 0x41});
    }, 0);
    
    // 2. Старт синка активности (81 0F 00 81 10)
    new Handler(Looper.getMainLooper()).postDelayed(() -> {
        engine.sendVibeCommand(mac, new byte[]{(byte) 0x81, 0x0F, 0x00, (byte) 0x81, 0x10});
    }, 2000);
    
    // 3. Старт синка бега (81 0F 00 80 10)
    new Handler(Looper.getMainLooper()).postDelayed(() -> {
        engine.sendVibeCommand(mac, new byte[]{(byte) 0x81, 0x0F, 0x00, (byte) 0x80, 0x10});
    }, 4000);
}
        } 
    } else {
        LogStore.add(app, "Вибро-отметка (" + label + "): выключена галочкой");
    }
    scheduleNextSunSync(app);
    return Result.success();
        }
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
        String state = lastOk ? "ok" : (partialSeen[0] ? "partial" : "fail");
        app.getSharedPreferences("settings", Context.MODE_PRIVATE)
                .edit().putString("last_sync_state", state).apply();
        LogStore.add(app, "Автосинк (" + kind + "): результат — "
                + ("ok".equals(state) ? "успех"
                   : "partial".equals(state) ? "частично (не все часы)" : "ошибка"));
        // Страховки 01:00 и 06:00 всегда тихие: журнал всё запишет.
        boolean enabled = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
                .getBoolean("vibrate_on_sync", true);
        if (enabled && !kind.startsWith("страховка")) {
            notifyMark(app, kind, lastOk || partialSeen[0]);
        }
        return r;
    }

    /** Какое событие мы отрабатываем: метка из данных задачи, при отсутствии — оценка по времени суток. */
    private String eventKind() {
        String t = getInputData().getString(KEY_TYPE);
        if (t != null) return t;
        int hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
        return hour < 12 ? "sunrise" : "sunset";
    }

    private Result syncAll() {
        lastOk = false;
        partialSeen[0] = false;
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
        final boolean[] anyOk = {false};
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
        lastOk = anyOk[0];
        if (anyOk[0] || partialSeen[0]) return Result.success();
        return Result.retry();
    }

    /** Если после таймаута наш слушатель всё ещё висит на движке — снимаем его. */
    private static void unwindListener(Context app) {
        try {
            SyncEngine engine = SyncEngine.get(app);
            SyncEngine.Listener cur = engine.getListener();
            if (cur instanceof AutoListener) {
                engine.setListener(((AutoListener) cur).getPrev());
            }
        } catch (Exception ignored) {}
    }

    /**
     * Слушатель движка для фонового прогона.
     */
    static final class AutoListener implements SyncEngine.Listener {
        private final SyncEngine engine;
        private final SyncEngine.Listener prev;
        private final Context app;
        private final CountDownLatch done;
        private final boolean[] anyOk;
        private final boolean[] partialSeen;
        private final Handler main = new Handler(Looper.getMainLooper());
        private boolean released = false;

        AutoListener(SyncEngine engine, SyncEngine.Listener prev, Context app,
                     CountDownLatch done, boolean[] anyOk, boolean[] partialSeen) {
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
            anyOk[0] = ok;
            engine.setListener(prev);
            done.countDown();
        }

        @Override public void onStatus(String s) {
            if (s != null && s.contains("PARTIAL")) partialSeen[0] = true;
            if (prev != null) prev.onStatus("[Auto] " + s);
            else LogStore.add(app, "[Auto] " + s);
        }

        @Override public void onLog(String s) {
            if (prev != null) prev.onLog("[Auto] " + s);
            else LogStore.add(app, "[Auto] " + s);
        }

        @Override public void onSyncResult(boolean ok) {
            main.post(() -> release(ok));
            if (prev != null) prev.onLog("[Auto] finished, ok=" + ok);
            else LogStore.add(app, "[Auto] finished, ok=" + ok);
        }

        @Override public void onScanFinished(Map<String, BluetoothDevice> found) { }
    }

    private static void setFlag(Context ctx, String key, boolean v) {
        ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putBoolean(key, v).apply();
    }
    private static void setLong(Context ctx, String key, long v) {
        ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putLong(key, v).apply();
    }

    /**
     * Вибро-отметка через системное уведомление: канал с нашим паттерном,
     * вибрацию проигрывает сама система — прошивке труднее её заглушить.
     * Если уведомления запрещены — честный откат на прямой вибромотор.
     */
    public static void notifyMark(Context ctx, String label, boolean ok) {
        NotificationManager nm =
                (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        long[] pattern = ok ? PAT_OK : PAT_ERR;
        String channelId = ok ? CH_OK : CH_ERR;
        boolean viaSystem = false;
        if (nm != null && nm.areNotificationsEnabled()) {
            String title = ok ? "Отметка: " + label : "Отметка: " + label + " — ошибка";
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
                        .setContentText("Вибрацию проигрывает система")
                        .setTimeoutAfter(20000)
                        .setAutoCancel(true)
                        .build();
            } else {
                n = new Notification.Builder(ctx)
                        .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                        .setContentTitle(title)
                        .setContentText("Вибрацию проигрывает система")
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

    /** Прямая вибрация по типу события (используется кнопкой «Тест ошибки» на экране). */
    public static void vibrateByType(Context ctx, String type, boolean ok) {
        if (ok) Vibro.syncPattern(ctx); else Vibro.errorPattern(ctx);
    }

    /** Тест фонового пути: та же задача воркера через 60 секунд, отдельное имя. */
    public static void testBackgroundVibe(Context context) {
        Data data = new Data.Builder().putString(KEY_TYPE, "sunvibe тест").build();
        OneTimeWorkRequest request = new OneTimeWorkRequest.Builder(AutoSyncWorker.class)
                .setInitialDelay(60, TimeUnit.SECONDS)
                .setInputData(data)
                .build();
        WorkManager.getInstance(context).enqueueUniqueWork(
                BG_TEST_WORK_NAME, ExistingWorkPolicy.REPLACE, request);
        LogStore.add(context, "Фоно-тест: задача на вибрацию через 60 секунд");
    }

    /** Ставит одноразовую отметку на ближайший восход или закат. */
    public static void scheduleNextSunSync(Context context) {
        long now = System.currentTimeMillis();
        long next = SunTimes.nextEvent(now);
        if (next == -1) {
            LogStore.add(context, "Автосинк: не удалось рассчитать восход/закат");
            return;
        }
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(next);
        String type = "sunvibe " + (cal.get(Calendar.HOUR_OF_DAY) < 12 ? "sunrise" : "sunset");
        Data data = new Data.Builder().putString(KEY_TYPE, type).build();
        OneTimeWorkRequest request = new OneTimeWorkRequest.Builder(AutoSyncWorker.class)
                .setInitialDelay(next - now, TimeUnit.MILLISECONDS)
                .setInputData(data)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.MINUTES)
                .build();
        WorkManager.getInstance(context).enqueueUniqueWork(SUN_WORK_NAME, ExistingWorkPolicy.REPLACE, request);
        String when = new SimpleDateFormat("dd.MM HH:mm", Locale.getDefault()).format(new Date(next));
        LogStore.add(context, "Следующая вибро-отметка: "
                + (type.endsWith("sunrise") ? "восход" : "закат") + " в " + when);
    }

    private static String nextEventType() {
        long now = System.currentTimeMillis();
        long next = SunTimes.nextEvent(now);
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(next == -1 ? now : next);
        return cal.get(Calendar.HOUR_OF_DAY) < 12 ? "sunrise" : "sunset";
    }

    /** Страховки 01:00 и 06:00 + ближайший солнечный якорь. */
    public static void schedule(Context context, long intervalHours) {
        WorkManager wm = WorkManager.getInstance(context);
        wm.cancelUniqueWork(WORK_NAME);
        scheduleFixedBackup(context, NIGHT_WORK_NAME, 1);
        scheduleFixedBackup(context, MORNING_WORK_NAME, 6);
        scheduleNextSunSync(context);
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
        LogStore.add(context, "Запуск разового автосинка (кнопка)");
        Data data = new Data.Builder().putString(KEY_TYPE, nextEventType()).build();
        OneTimeWorkRequest request = new OneTimeWorkRequest.Builder(AutoSyncWorker.class)
                .setInputData(data)
                .build();
        WorkManager.getInstance(context).enqueue(request);
    }

    public static void cancel(Context context) {
        WorkManager wm = WorkManager.getInstance(context);
        wm.cancelUniqueWork(WORK_NAME);
        wm.cancelUniqueWork(NIGHT_WORK_NAME);
        wm.cancelUniqueWork(MORNING_WORK_NAME);
        wm.cancelUniqueWork(SUN_WORK_NAME);
        LogStore.add(context, "Автосинк выключен");
    }
}
}
