package org.openpowerwatch.sync;

import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;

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
 * Режим: синк на ближайший восход/закат (по SunTimes),
 * плюс два фиксированных страховочных прогона ежедневно в 01:00 и 06:00.
 * После синка — вибрация по типу события (если включена галочкой).
 * Состояние задачи пишется в prefs, чтобы приложение могло показывать индикатор.
 * Результат различает: успех / частично (не все часы) / ошибка.
 * Все запуски (в том числе ночные) пишутся в постоянный журнал LogStore.
 */
public class AutoSyncWorker extends Worker {

    private static final String WORK_NAME = "powerwatch-autosync";
    private static final String SUN_WORK_NAME = "powerwatch-sunsync";
    /** Фиксированные страховочные прогоны: 01:00 и 06:00 ежедневно. */
    private static final String NIGHT_WORK_NAME = "powerwatch-backup-0100";
    private static final String MORNING_WORK_NAME = "powerwatch-backup-0600";
    /** Отдельная задача фонового теста вибрации — якорь восхода/заката не трогает. */
    private static final String BG_TEST_WORK_NAME = "powerwatch-bg-vibe-test";
    private static final String KEY_TYPE = "type";

    /** Флаг успеха последнего синка (для вибрации). */
    private boolean lastOk;

    /** Метка «был частичный результат» из последнего статуса движка. */
    private final boolean[] partialSeen = {false};

    public AutoSyncWorker(@NonNull Context context, @NonNull WorkerParameters params) {
        super(context, params);
    }

    @NonNull
    @Override
    public Result doWork() {
        Context app = getApplicationContext();
        String kind = eventKind();
        // Режим «вибро-отметка»: по восходу/закату только вибрируем,
        // часы не трогаем. Синк остаётся на страховках 01:00/06:00
        // и на разовой кнопке. Решение владельца 04-12.
        if (kind.startsWith("sunvibe")) {
            String label = kind.endsWith("sunrise") ? "восход"
                    : kind.endsWith("sunset") ? "закат" : "фоно-тест";
            LogStore.add(app, "Вибро-отметка (" + label + "): вибрация без синка");
            boolean vibeOn = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
                    .getBoolean("vibrate_on_sync", true);
            if (vibeOn) vibrateByType(app, kind, true);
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
            // В любом случае (успех, ошибка, ретрай) — планируем следующий синк
            // на ближайший восход или закат. Цепочка замыкается сама.
            scheduleNextSunSync(app);
        }
        setLong(app, "last_sync_time", System.currentTimeMillis());
        setFlag(app, "last_sync_ok", lastOk);
        // Результат для индикатора: ok / partial / fail
        String state = lastOk ? "ok" : (partialSeen[0] ? "partial" : "fail");
        app.getSharedPreferences("settings", Context.MODE_PRIVATE)
                .edit().putString("last_sync_state", state).apply();
        LogStore.add(app, "Автосинк (" + kind + "): результат — "
                + ("ok".equals(state) ? "успех"
                   : "partial".equals(state) ? "частично (не все часы)" : "ошибка"));
        boolean enabled = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
                .getBoolean("vibrate_on_sync", true);
        // Страховочные прогоны (01:00 и 06:00) всегда тихие: владелец спит,
        // журнал всё запишет, при ошибке бэкофф дожмёт сам.
        if (enabled && !kind.startsWith("страховка")) {
            vibrateByType(app, kind, lastOk || partialSeen[0]);
        }
        return r;
    }

    /** Какое событие мы отрабатываем: берём метку из данных задачи, при отсутствии — грубая оценка по времени суток. */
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
        // Часть часов нашлась — это нормальный «частичный» результат:
        // ретрай не нужен, иначе спящие часы гоняют задачу по кругу.
        if (anyOk[0] || partialSeen[0]) return Result.success();
        return Result.retry();
    }

    /** Если после таймаута наш слушатель всё ещё висит на движке — снимаем его и возвращаем прежнего. */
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
     * Все ссылки (latch, anyOk, partialSeen, движок, прежний слушатель)
     * приходят через конструктор — никаких обращений к чужим локальным переменным.
     * Если приложения нет на экране (prev == null), пишет лог движка
     * прямо в постоянный журнал, чтобы ночные прогоны были прозрачными.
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
            // Если на движке остался наш слушатель от зависшего прошлого прогона —
            // разворачиваем его, чтобы [Auto] не налипал.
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

        /** Однократное освобождение воркера с восстановлением прежнего слушателя. */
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
            // Освобождение откладываем на следующий шаг главного потока:
            // статус PARTIAL успеет дойти до нас раньше, чем воркер проснётся.
            main.post(() -> release(ok));
            if (prev != null) prev.onLog("[Auto] finished, ok=" + ok);
            else LogStore.add(app, "[Auto] finished, ok=" + ok);
        }

        @Override public void onScanFinished(Map<String, BluetoothDevice> found) { }
    }

    /** Хелперы записи состояния в prefs — читаются приложением для индикатора. */
    private static void setFlag(Context ctx, String key, boolean v) {
        ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putBoolean(key, v).apply();
    }
    private static void setLong(Context ctx, String key, long v) {
        ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putLong(key, v).apply();
    }

    /**
     * Вибрация по типу события (публичный — вызывается и тестовыми кнопками).
     * Успех (восход и закат): «длинная — три коротких — длинная» (Vibro).
     * Ошибка: три коротких по 75 мс.
     */
    public static void vibrateByType(Context ctx, String type, boolean ok) {
        if (!ok) {
            Vibro.errorPattern(ctx);
        } else {
            Vibro.syncPattern(ctx);
        }
    }

    /** Тест фонового пути вибрации: та же задача воркера через 60 секунд.
        Отдельное имя — якорь восхода/заката не пересоздаётся и не отменяется. */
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

    /** Ставит одноразовый синк на ближайший восход или закат. */
    public static void scheduleNextSunSync(Context context) {
        long now = System.currentTimeMillis();
        long next = SunTimes.nextEvent(now);
        if (next == -1) {
            LogStore.add(context, "Автосинк: не удалось рассчитать восход/закат");
            return;
        }
        // Определяем, восход это или закат: событие до полудня — восход, после — закат.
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

    /** Тип ближайшего солнечного события — для разового запуска по кнопке. */
    private static String nextEventType() {
        long now = System.currentTimeMillis();
        long next = SunTimes.nextEvent(now);
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(next == -1 ? now : next);
        return cal.get(Calendar.HOUR_OF_DAY) < 12 ? "sunrise" : "sunset";
    }

    /**
     * Страховка: два фиксированных ежедневных прогона (01:00 и 06:00) + ближайший солнечный.
     * Параметр intervalHours больше не используется — оставлен, чтобы не менять вызов в MainActivity.
     */
    public static void schedule(Context context, long intervalHours) {
        WorkManager wm = WorkManager.getInstance(context);
        // Гасим прежнюю дрейфующую 12-часовую страховку, если была включена.
        wm.cancelUniqueWork(WORK_NAME);
        scheduleFixedBackup(context, NIGHT_WORK_NAME, 1);
        scheduleFixedBackup(context, MORNING_WORK_NAME, 6);
        scheduleNextSunSync(context);
        LogStore.add(context, "Автосинк включён: страховка 01:00 и 06:00 + по восходу/закату");
    }

    /** Один фиксированный ежедневный прогон: период 24 ч, якорь — заданный час (местное время). */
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

    /** Миллис до ближайшего наступления заданного часа (по местному времени телефона). */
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
                
