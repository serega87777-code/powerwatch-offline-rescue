package org.openpowerwatch.sync;

import android.content.Context;

import androidx.work.Data;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.OneTimeWorkRequest;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkManager;

import java.util.Calendar;
import java.util.concurrent.TimeUnit;

public class AutoSyncWorker extends androidx.work.Worker {

    public static final String KEY_TYPE = "type";
    public static final String KEY_TIME = "time";
    public static final String WORK_NAME = "autosync-1h";
    public static final String MORNING_WORK_NAME = "autosync-morning";
    public static final String SUN_WORK_NAME = "autosync-sun";
    public static final String NIGHT_WORK_NAME = "autosync-night";

    public AutoSyncWorker(Context context, androidx.work.WorkerParameters params) {
        super(context, params);
    }

    @Override
    public Result doWork() {
        Context ctx = getApplicationContext();
        String type = getInputData().getString(KEY_TYPE);
        if (type == null) type = "auto";

        if (!SyncEngine.get(ctx).hasQueuedVibe()) {
            LogStore.add(ctx, "Автосинк: в очереди 2 час(ов)");
        }
        syncAll(ctx);

        boolean ok = SyncEngine.get(ctx).lastRunAllOk();
        LogStore.add(ctx, "[Auto] finished, ok=" + ok);

        if ("vibetest".equals(type)) {
            LogStore.add(ctx, "Вибро-отметка (фоно-тест): команда на часы");
            SyncEngine.get(ctx).queueVibe(new byte[] {(byte)0x84, (byte)0x40}, 3);
            SyncEngine.get(ctx).enqueue("0C:F3:EE:00:F0:56");
            SyncEngine.get(ctx).enqueue("0C:F3:EE:20:CC:04");
        }

        return ok ? Result.success() : Result.retry();
    }

    private void syncAll(Context ctx) {
        for (String mac : Prefs.getSavedWatches(ctx)) {
            LogStore.add(ctx, "[Auto] Connecting " + mac + " ...");
            SyncEngine.get(ctx).enqueue(mac);
        }
    }

    private static String eventKind(String type) {
        return type == null ? "auto" : type;
    }

    /** Расписание: страховка 01:00 и 06:00 + по восходу/закату. */
    public static void schedule(Context context) {
        scheduleHourly(context, 1, NIGHT_WORK_NAME);
        scheduleHourly(context, 6, MORNING_WORK_NAME);
        scheduleSun(context);
    }

    private static void scheduleHourly(Context ctx, int hour, String workName) {
        long delay = delayUntilNextHour(hour);
        String label = (hour < 10 ? "0" : "") + hour + ":00";
        Data data = new Data.Builder().putString(KEY_TYPE, "страховка " + label).build();
        PeriodicWorkRequest request = new PeriodicWorkRequest.Builder(AutoSyncWorker.class, 24, TimeUnit.HOURS)
                .setInitialDelay(delay, TimeUnit.MILLISECONDS)
                .setInputData(data)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.MINUTES)
                .build();
        WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(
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

    private static void scheduleSun(Context ctx) {
        long now = System.currentTimeMillis();
        long next = SunTimes.nextEvent(now);
        if (next == -1) return;
        long delay = Math.max(1000, next - now);
        String type = nextEventType();
        Data data = new Data.Builder().putString(KEY_TYPE, "sunvibe").build();
        OneTimeWorkRequest request = new OneTimeWorkRequest.Builder(AutoSyncWorker.class)
                .setInitialDelay(delay, TimeUnit.MILLISECONDS)
                .setInputData(data)
                .build();
        WorkManager.getInstance(ctx).enqueueUniqueWork(
                SUN_WORK_NAME, ExistingWorkPolicy.REPLACE, request);
    }

    public static void runOnceNow(Context context) {
        LogStore.add(context, "Запуск разового автосинка (кнопка)");
        Data data = new Data.Builder()
                .putString(KEY_TYPE, nextEventType())
                .putLong(KEY_TIME, System.currentTimeMillis())
                .build();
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

    private static String nextEventType() {
        long now = System.currentTimeMillis();
        long next = SunTimes.nextEvent(now);
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(next == -1 ? now : next);
        return cal.get(Calendar.HOUR_OF_DAY) < 12 ? "sunrise" : "sunset";
    }
}
