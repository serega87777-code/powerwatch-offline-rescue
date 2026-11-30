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
 * плюс страховочный периодический синк раз в 12 часов.
 * После синка — вибрация по типу события (если включена галочкой).
 * Состояние задачи пишется в prefs, чтобы приложение могло показывать индикатор.
 * Результат различает: успех / частично (не все часы) / ошибка.
 * Все запуски (в том числе ночные) пишутся в постоянный журнал LogStore.
 *
 * Патчи 30.11:
 *  - если приложение закрыто, логи движка пишутся в LogStore самим воркером
 *    (раньше они пересылались только слушателю экрана и терялись в фоне);
 *  - авто-слушатель не налипает: налипший авто-слушатель разматывается,
 *    слушатель восстанавливается и после таймаута, а не только по результату;
 *  - «движок занят» пишется в журнал явно, вместо молчаливого пропуска;
 *  - runOnceNow подставляет корректный тип события (восход/закат).
 */
public class AutoSyncWorker extends Worker {

    private static final String WORK_NAME = "powerwatch-autosync";
    private static final String SUN_WORK_NAME = "powerwatch-sunsync";
    private static final String KEY_TYPE = "type";

    /** Флаг успеха последнего синка (для вибрации). */
    private boolean lastOk;

    public AutoSyncWorker(@NonNull Context context, @NonNull WorkerParameters params) {
        super(context, params);
    }

    @NonNull
    @Override
    public Result doWork() {
        Context app = getApplicationContext();
        String kind = eventKind();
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
        if (enabled) {
            vibrateByType(app, kind, lastOk || partialSeen[0]);
        }
        return r;
    }

    /** Метка «был частичный результат» из последнего статуса движка. */
    private final boolean[] partialSeen = {false};

    /** Слушатель движка для авто-режима. Знает своего prev — так проще распутывать налипание. */
    private class AutoListener implements SyncEngine.Listener {
        final SyncEngine.Listener prev;
        AutoListener(SyncEngine.Listener prev) { this.prev = prev; }

        @Override public void onStatus(String s) {
            if (s != null && s.contains("PARTIAL")) partialSeen[0] = true;
            if (prev != null) {
                // статус уходит на экран без префикса: MainActivity парсит «Connecting to ...»
                prev.onStatus(s);
            } else {
                LogStore.add(getApplicationContext(), "[Auto] " + s);
            }
        }
        @Override public void onLog(String s) {
            String tagged = "[Auto] " + s;
            if (prev != null) prev.onLog(tagged);
            else LogStore.add(getApplicationContext(), tagged);
        }
        @Override public void onSyncResult(boolean ok) {
            anyOk[0] = ok;
            String tail = "[Auto] finished, ok=" + ok;
            if (prev != null) prev.onLog(tail);
            else LogStore.add(getApplicationContext(), tail);
            SyncEngine engine = SyncEngine.get(getApplicationContext());
            if (engine.getListener() == this) engine.setListener(prev);
            latch.countDown();
        }
        @Override public void onScanFinished(Map<String, BluetoothDevice> found) { }
    }

    private final CountDownLatch[] latchHolder = {null};
    private CountDownLatch latch() { return latchHolder[0]; }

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
        latchHolder[0] = latch;
        final boolean[] anyOk = {false};
        Handler main = new Handler(Looper.getMainLooper());
        final SyncEngine[] engRef = {null};
        final AutoListener[] autoRef = {null};
        main.post(() -> {
            final SyncEngine engine = SyncEngine.get(app);
            engRef[0] = engine;
            if (engine.isBusy()) {
                LogStore.add(app, "Автосинк: движок занят другим прогоном, попытка пропущена");
                latch.countDown();
                return;
            }
            SyncEngine.Listener prev = engine.getListener();
            if (prev instanceof AutoListener) {
                // Налипший авто-слушатель от прошлого прогона: разматываем, не заворачиваем.
                prev = ((AutoListener) prev).prev;
            }
            AutoListener auto = new AutoListener(prev);
            autoRef[0] = auto;
            engine.setListener(auto);
            engine.clearQueue();
            for (String m : macs) engine.queueMac(m);
            engine.startQueue(true);
        });
        try {
            if (!latch.await(3, TimeUnit.MINUTES)) {
                // Восстанавливаем слушатель и при таймауте — иначе [Auto] налипнет на следующий прогон.
                main.post(() -> {
                    SyncEngine engine = engRef[0] != null ? engRef[0] : SyncEngine.get(app);
                    if (autoRef[0] != null && engine.getListener() == autoRef[0]) {
                        engine.setListener(autoRef[0].prev);
                    }
                });
                LogStore.add(app, "Автосинк: не дождался результата за 3 минуты");
                return Result.retry();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Result.retry();
        }
        lastOk = anyOk[0];
        // Часть часов нашлась — это нормальный «частичный» результат:
        // ретрай не нужен, иначе спящие часы гоняют задачу по кругу.
        if (anyOk[0] || partialSeen[0]) return Result.success();
        return Result.retry();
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
     * Восход: один длинный 1200 мс. Закат: пять коротких по 200 мс с паузами 300.
     * Ошибка: три коротких по 75 мс с паузами 150.
     */
    public static void vibrateByType(Context ctx, String type, boolean ok) {
        Vibrator v;
        if (Build.VERSION.SDK_INT >= 31) {
            VibratorManager vm = (VibratorManager) ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
            if (vm == null) return;
            v = vm.getDefaultVibrator();
        } else {
            v = (Vibrator) ctx.getSystemService(Context.VIBRATOR_SERVICE);
        }
        if (v == null || !v.hasVibrator()) return;

        if (!ok) { // ошибка: три коротких по 75 мс
            long[] timings = {0, 75, 150, 75, 150, 75};
            v.vibrate(VibrationEffect.createWaveform(timings, -1));
            return;
        }
        if ("sunrise".equals(type)) { // восход: один длинный
            v.vibrate(VibrationEffect.createOneShot(1200, VibrationEffect.DEFAULT_AMPLITUDE));
        } else { // закат и тест: пять коротких
            long[] timings = {0, 200, 300, 200, 300, 200, 300, 200, 300, 200};
            v.vibrate(VibrationEffect.createWaveform(timings, -1));
        }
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
        String type = cal.get(Calendar.HOUR_OF_DAY) < 12 ? "sunrise" : "sunset";
        Data data = new Data.Builder().putString(KEY_TYPE, type).build();
        OneTimeWorkRequest request = new OneTimeWorkRequest.Builder(AutoSyncWorker.class)
                .setInitialDelay(next - now, TimeUnit.MILLISECONDS)
                .setInputData(data)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.MINUTES)
                .build();
        WorkManager.getInstance(context).enqueueUniqueWork(SUN_WORK_NAME, ExistingWorkPolicy.REPLACE, request);
        String when = new SimpleDateFormat("dd.MM HH:mm", Locale.getDefault()).format(new Date(next));
        LogStore.add(context, "Следующий автосинк: " + type + " в " + when);
    }

    /** Страховка: периодический синк + ближайший солнечный. */
    public static void schedule(Context context, long intervalHours) {
        PeriodicWorkRequest request = new PeriodicWorkRequest.Builder(AutoSyncWorker.class, intervalHours, TimeUnit.HOURS)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.MINUTES)
                .build();
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, request);
        scheduleNextSunSync(context);
        LogStore.add(context, "Автосинк включён: каждые " + intervalHours + " ч + по восходу/закату");
    }

    /** Разовый запуск по кнопке: тип события берём как у ближайшего восхода/заката. */
    public static void runOnceNow(Context context) {
        String type = "sunset";
        long next = SunTimes.nextEvent(System.currentTimeMillis());
        if (next != -1) {
            Calendar cal = Calendar.getInstance();
            cal.setTimeInMillis(next);
            type = cal.get(Calendar.HOUR_OF_DAY) < 12 ? "sunrise" : "sunset";
        }
        Data data = new Data.Builder().putString(KEY_TYPE, type).build();
        OneTimeWorkRequest request = new OneTimeWorkRequest.Builder(AutoSyncWorker.class)
                .setInputData(data)
                .build();
        WorkManager.getInstance(context).enqueue(request);
    }

    public static void cancel(Context context) {
        WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME);
        WorkManager.getInstance(context).cancelUniqueWork(SUN_WORK_NAME);
        LogStore.add(context, "Автосинк выключен");
    }
}