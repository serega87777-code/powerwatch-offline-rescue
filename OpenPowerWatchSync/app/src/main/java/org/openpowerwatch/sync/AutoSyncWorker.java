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
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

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
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.openpowerwatch.sync.Weather;

public class AutoSyncWorker extends Worker {

    private static final String WORK_NAME = "powerwatch-autosync";
    private static final String SUN_WORK_NAME = "powerwatch-sunsync";
    private static final String NIGHT_WORK_NAME = "powerwatch-backup-0100";
    private static final String MORNING_WORK_NAME = "powerwatch-backup-0600";
    private static final String BG_TEST_WORK_NAME = "powerwatch-bg-vibe-test";
    private static final String LIVE_TICK_NAME = "powerwatch-live-tick";
    private static final String KEY_TYPE = "type";
    private static final String KEY_TIME = "scheduled_time";
    private static final String KEY_LAST_MARK = "last_sun_mark";
    private static final String KEY_VIBE = "with_vibe";
    private static final int SUN_ALARM_REQ = 1001;
    private static final int WEATHER_ALARM_REQ = 1002;

    // === RETRY SYNC ON TIMEOUT (start small) ===
    // Один повторный прогон движка, если часы замолчали по Timeout на середине
    // очереди (наблюдалось: рассветный синк дошёл до 21-го кадра из 33 и упал).
    private static final long SYNC_RETRY_DELAY_MS = 7000L;

    // Задержка синка после сильной отметки: будильное соединение живёт ~4-5 с,
    // синк ставится на 45 с позже, чтобы не открыть второе соединение к тем же часам.
    private static final long SYNC_AFTER_MARK_DELAY_SEC = 45L;

    // Окно, внутри которого второй запуск считается дублем первого.
    // Полный прогон на двух часах укладывается в ~2 мин, ретрай по Timeout
    // добавляет ещё 7 с и второй прогон — всё внутри окна с запасом.
    private static final long SYNC_RUNNING_GRACE_MS = 5 * 60_000L;

    // === ОКНО БОДРОСТИ (№457) ===
    // Точный будильник (солнечный и погодный) открывает partial wake lock
    // на 90 секунд: CPU бодрствует, пока идут будильные BLE-соединения всех
    // часов (0 с и 12 с, каждое живёт 4-5 с) и мостик до синка.
    // Воркер, стартовав через 45 с, продлевает окно до конца синка — но не
    // дольше потолка 10 минут от старта окна. Релиз — в finally, рядом с
    // sync_running=false, и только собственником окна: если новая отметка
    // успела открыть свежее окно, старый синк его не захлопнет (счётчик
    // поколений). Каждый acquire — с жёстким таймаутом: протечка лок
    // невозможна даже если что-то упадёт посреди синка.
    private static final long WINDOW_FIRST_MS = 90_000L;
    private static final long WINDOW_CAP_MS = 10 * 60_000L;
    private static final Object WAKE_LOCK_GUARD = new Object();
    private static PowerManager.WakeLock sWakeLock;
    private static long sWindowStart = 0L;
    private static long sWindowDeadline = 0L;
    private static int sWindowGen = 0;

    private static final String CH_OK = "vibe_mark_ok";
    private static final String CH_ERR = "vibe_mark_err";
    private static final String CH_LIVE = "sun_live_update";
    private static final int LIVE_NOTIF_ID = 4242;
    private static final long[] SYNC_PATTERN = {
        0L, 100L, 200L, 100L, 600L,   // 1
        100L, 200L, 100L, 600L,       // 2
        100L, 200L, 100L, 600L,       // 3
        100L, 200L, 100L, 600L,       // 4
        100L, 200L, 100L, 600L,       // 5
        100L, 200L, 100L, 600L,       // 6
        100L, 200L, 100L, 600L        // 7
};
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
        Weather.refreshNow(app);

        long scheduledTime = getInputData().getLong(KEY_TIME, System.currentTimeMillis());

        // Тик живой сводки: только обновляет полоску и отсчёт, к часам не подключается.
        if (kind.equals("livetick")) {
            Weather.refreshNow(app);      // Эта строка обновляет погоду
            safePublishWithWeather(app);  // Эта строка обновляет уведомление
            // Погодная вибро-отметка: прогноз обновился — переносим будильник,
            // если обещанное время дождя/снега сдвинулось или отменилось.
            scheduleNextWeatherAlarm(app);
            // ФИЧА 2: тик сводки — главный носитель досылки пропущенных отметок.
            // Движок свободен, Bluetooth при необходимости поднимет сам sendAlarmVibe.
            PendingMarksStore.dispatchDue(app);
            return Result.success();
        }

        // Вибро-отметка: по восходу/закату шлём команду вибрации на сами часы.
        // Ветка оставлена для теста ("sunvibe тест") и для совместимости со старыми задачами.
        // Основной путь теперь: точный будильник SunAlarmReceiver -> notifyMark + разовый синк.
        if (kind.startsWith("sunvibe")) {
            String label = kind.endsWith("sunrise") ? "восход"
                    : kind.endsWith("sunset") ? "закат" : "фоно-тест";
            boolean vibeOn = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
                    .getBoolean("vibrate_on_sync", true);
            boolean respectDnd = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
                    .getBoolean("respect_dnd_watch", false);
            if (vibeOn && respectDnd) {
                NotificationManager dndNm =
                        (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
                int filter;
                try {
                    filter = dndNm != null ? dndNm.getCurrentInterruptionFilter()
                            : NotificationManager.INTERRUPTION_FILTER_ALL;
                } catch (Exception e) {
                    filter = NotificationManager.INTERRUPTION_FILTER_ALL;
                }
                if (filter != NotificationManager.INTERRUPTION_FILTER_ALL) {
                    LogStore.add(app, "Не беспокоить активно — вибрация на часы пропущена");
                    scheduleNextSunSync(app);
                    return Result.success();
                }
            }
            if (vibeOn) {
                LogStore.add(app, "Вибро-отметка (" + label + "): команда на часы");
                SyncEngine.get(app).queueVibe(new byte[] {(byte)0x84, (byte)0x40});
                Result r = syncAll(kind);
                scheduleNextSunSync(app);
                return r;
            } else {
                LogStore.add(app, "Вибро-отметка (" + label + "): выключена галочкой");
                scheduleNextSunSync(app);
                return Result.success();
            }
        }

        // === ЗАЩИТА ОТ ДВОЙНОГО ЗАПУСКА ===
        // В журнале наблюдались параллельные прогоны (дубли строк «Старт»,
        // «Автосинк включён» и фантомная «ошибка» при SYNC OK у обоих часов):
        // два воркера стартуют вместе, движок занят одним, второй отбирает у него
        // слушатель и пишет свой холостой итог как ошибку.
        // Если синк уже идёт и моложе SYNC_RUNNING_GRACE_MS — дубль тихо выходит.
        android.content.SharedPreferences spRun =
                app.getSharedPreferences("settings", Context.MODE_PRIVATE);
        if (spRun.getBoolean("sync_running", false)) {
            long started = spRun.getLong("sync_start_time", 0);
            long age = System.currentTimeMillis() - started;
            if (age < SYNC_RUNNING_GRACE_MS) {
                LogStore.add(app, "Автосинк (" + kind + "): дубль запуска пропущен — синк уже идёт");
                return Result.success();
            }
            // Флаг висит дольше окна — прошлый воркер, похоже, убит системой до finally.
            // Снимаем принудительно и продолжаем: без этого синк навсегда остался бы «занят».
            LogStore.add(app, "Автосинк: флаг sync_running висел " + (age / 60_000L)
                    + " мин — снят принудительно");
        }

        setFlag(app, "sync_running", true);
        setLong(app, "sync_start_time", System.currentTimeMillis());
        LogStore.add(app, "Автосинк (" + kind + "): запуск");
        // Окно бодрости: если будильная отметка недавно открывала лок — продлеваем
        // его до конца синка (с потолком). Окно истекло — живём без лока: CPU
        // во время doWork и так не спит, дублировать его не нужно.
        final int[] windowTicket = extendWakeWindow(app);
        Result r;
        try {
            r = syncAll(kind);
        } finally {
            setFlag(app, "sync_running", false);
            closeWakeWindow(app, windowTicket);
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

        // Обновляем живую сводку «Солнце» (капсула/уведомление) свежими временами.
        publishSunLive(app);

        // ФИЧА 2: досылка пропущенных отметок — после синка, когда движок свободен.
        // Если будильник сработал штатно, strongMark уже погасил записи и здесь пусто.
        PendingMarksStore.dispatchDue(app);

        // Автобэкап: не чаще раза в сутки, после завершения прогона.
        // Если папка бэкапа недоступна — Backup сам молча сохранит на телефон
        // и досохранит накопленное при следующей удачной записи.
        String backupReport = Backup.dailyCheck(app);
        if (backupReport != null) LogStore.add(app, backupReport);

        // Уведомление в конце прогона — только для фоно-теста.
        // Для реальных восходов/закатов вибро-отметку шлёт точный будильник (SunAlarmReceiver),
        // чтобы не вибрировать дважды и не сдвигать отметку на минуты синка.
        boolean enabled = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
                .getBoolean("vibrate_on_sync", true);
        if (enabled && kind.startsWith("sunvibe")) {
            notifyMark(app, kind, lastOk || partialSeen[0], System.currentTimeMillis());
        }
        return r;
    }

    private String eventKind() {
        String t = getInputData().getString(KEY_TYPE);
        if (t != null) return t;
        int hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
        return hour < 12 ? "sunrise" : "sunset";
    }

    private Result syncAll(String kind) {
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

        // Режимы часов: пауза — не трогать вообще; «за стеной» — только
        // в ночных страховках (01:00 и 06:00); обычный — во всех прогонах.
        android.content.SharedPreferences sp =
                app.getSharedPreferences("settings", Context.MODE_PRIVATE);
        boolean nightRun = kind != null && kind.startsWith("страховка");
        final Set<String> toSync = new HashSet<>();
        for (String m : macs) {
            String mode = sp.getString("mode_" + m, "normal");
            if ("pause".equals(mode)) {
                LogStore.add(app, "Автосинк: часы " + m + " на паузе — пропущены");
            } else if ("night".equals(mode) && !nightRun) {
                LogStore.add(app, "Автосинк: часы " + m + " за стеной (только ночью) — пропущены");
            } else {
                toSync.add(m);
            }
        }
        if (toSync.isEmpty()) {
            LogStore.add(app, "Автосинк: после фильтра не осталось часов, прогон пропущен");
            return Result.success();
        }

        LogStore.add(app, "Автосинк: в очереди " + toSync.size() + " час(ов)");

        // === RETRY SYNC ON TIMEOUT ===
        // Один прогон; если часы замолчали по Timeout — повторяем прогон
        // один раз (полное переподключение, очередь пересылается заново).
        final boolean[] timeoutSeen = {false};
        int pass = runEnginePass(app, toSync, timeoutSeen);
        if (pass == PASS_SKIPPED) {
            // Движок занят другим синком — как и раньше, прогон пропускаем без ретрая.
            lastOk = false;
            partialSeen[0] = false;
            return Result.success();
        }
        if (pass == PASS_FAIL && timeoutSeen[0]) {
            LogStore.add(app, "[Auto] RETRY: Timeout — повторный прогон через "
                    + (SYNC_RETRY_DELAY_MS / 1000L) + " с (попытка 1/1)");
            try {
                Thread.sleep(SYNC_RETRY_DELAY_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                lastOk = false;
                return Result.retry();
            }
            // Восстанавливаем вибро-команду: первый прогон мог частично или полностью
            // израсходовать очередь вибраций, без этой строки ретрай уйдёт без вибро-отметки.
            boolean withVibe = getInputData().getBoolean(KEY_VIBE, false);
            if (withVibe) SyncEngine.get(app).queueVibe(new byte[] {(byte)0x84, (byte)0x40}, 15);
            timeoutSeen[0] = false;
            pass = runEnginePass(app, toSync, timeoutSeen);
        }
        lastOk = (pass == PASS_OK);
        if (lastOk || partialSeen[0]) return Result.success();
        return Result.retry();
    }

    // Коды результата одного прогона движка.
    private static final int PASS_OK = 1;
    private static final int PASS_FAIL = 0;
    private static final int PASS_SKIPPED = -1;

    /**
     * Один полный прогон движка по всем часам из toSync.
     * Ретрай коннекта (status=133) остаётся внутри SyncEngine — здесь он не дублируется.
     * В timeoutSeen записывает, мелькал ли в статусах Timeout (решение о ретрае).
     */
    private int runEnginePass(Context app, Set<String> toSync, boolean[] timeoutSeen) {
        final CountDownLatch latch = new CountDownLatch(1);
        final boolean[] anyOk = {false};
        Handler main = new Handler(Looper.getMainLooper());
        final SyncEngine engine = SyncEngine.get(app);
        final SyncEngine.Listener prev = engine.getListener();
        final AutoListener listener =
                new AutoListener(engine, prev, app, latch, anyOk, partialSeen, timeoutSeen);
        main.post(() -> {
            if (engine.isBusy()) {
                LogStore.add(app, "Автосинк: движок занят другим синком, прогон пропущен");
                latch.countDown();
                return;
            }
            engine.setListener(listener);
            engine.clearQueue();
            for (String m : toSync) engine.queueMac(m);
            engine.startQueue(true);
        });
        if (engine.isBusy()) {
            return PASS_SKIPPED;
        }
        try {
            if (!latch.await(3, TimeUnit.MINUTES)) {
                LogStore.add(app, "Автосинк: не дождался результата за 3 минуты");
                unwindListener(app);
                return PASS_FAIL;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            unwindListener(app);
            return PASS_FAIL;
        }
        return anyOk[0] ? PASS_OK : PASS_FAIL;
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
        private final boolean[] anyOk;
        private final boolean[] partialSeen;
        private final boolean[] timeoutSeen;
        private final Handler main = new Handler(Looper.getMainLooper());
        private boolean released = false;

        AutoListener(SyncEngine engine, SyncEngine.Listener prev, Context app,
                     CountDownLatch done, boolean[] anyOk, boolean[] partialSeen,
                     boolean[] timeoutSeen) {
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
            this.timeoutSeen = timeoutSeen;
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
            if (s != null && s.contains("Timeout")) timeoutSeen[0] = true;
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

    // ================== ОКНО БОДРОСТИ (№457) ==================

    private static String clock(long t) {
        return new SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(new Date(t));
    }

    /** Открывает (или обновляет) окно бодрости в момент срабатывания будильника.
     *  Вызывается из SunAlarmReceiver перед сильной отметкой. */
    private static void openWakeWindow(Context app) {
        synchronized (WAKE_LOCK_GUARD) {
            long now = System.currentTimeMillis();
            try {
                if (sWakeLock == null) {
                    PowerManager pm =
                            (PowerManager) app.getSystemService(Context.POWER_SERVICE);
                    if (pm == null) return;
                    sWakeLock = pm.newWakeLock(
                            PowerManager.PARTIAL_WAKE_LOCK, "openpw:AlarmWindow");
                    sWakeLock.setReferenceCounted(false);
                }
                boolean fresh = !sWakeLock.isHeld();
                if (fresh) {
                    sWindowStart = now;
                    sWindowGen++;
                }
                long deadline = now + WINDOW_FIRST_MS;
                long cap = sWindowStart + WINDOW_CAP_MS;
                if (deadline > cap) deadline = cap;
                if (deadline > now) {
                    sWakeLock.acquire(deadline - now);
                    sWindowDeadline = deadline;
                }
                if (fresh) {
                    LogStore.add(app, "Окно бодрости: открыто — CPU не спит до "
                            + clock(deadline));
                }
            } catch (Throwable t) {
                LogStore.add(app, "Окно бодрости: не удалось открыть ("
                        + t.getClass().getSimpleName() + ")");
            }
        }
    }

    /** Воркер продлевает окно до конца синка (с потолком 10 минут от старта окна).
     *  Возвращает «билет» для закрытия или null, если окно уже истекло. */
    private static int[] extendWakeWindow(Context app) {
        synchronized (WAKE_LOCK_GUARD) {
            try {
                if (sWakeLock == null || !sWakeLock.isHeld()) return null;
                long now = System.currentTimeMillis();
                long cap = sWindowStart + WINDOW_CAP_MS;
                if (cap <= now) return null;
                sWakeLock.acquire(cap - now);
                sWindowDeadline = cap;
                LogStore.add(app, "Окно бодрости: продлено — CPU не спит до "
                        + clock(cap) + " (потолок)");
                return new int[]{ sWindowGen };
            } catch (Throwable t) {
                return null;
            }
        }
    }

    /** Закрывает окно только если его никто не переоткрыл с момента продления
     *  (счётчик поколений: свежая отметка успела открыть новое окно — старый
     *  синк своё захлопывание отменяет). */
    private static void closeWakeWindow(Context app, int[] ticket) {
        if (ticket == null) return;
        synchronized (WAKE_LOCK_GUARD) {
            try {
                if (sWakeLock != null && ticket[0] == sWindowGen) {
                    sWakeLock.release();
                    sWakeLock = null;
                    sWindowDeadline = 0L;
                    LogStore.add(app, "Окно бодрости: закрыто — синк завершён");
                }
            } catch (Throwable ignored) {}
        }
    }

    public static void notifyMark(Context ctx, String label, boolean ok, long eventTime) {
        NotificationManager nm =
                (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        long[] pattern = ok ? SYNC_PATTERN : PAT_ERR;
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

    /** Сильная отметка: разовый будильник «+1 минута» на каждом сохранённом часе —
     *  десять мощных толчков, слот очищается сам после срабатывания.
     *  Режим «пауза» пропускается, «за стеной» — нет: отметка должна приходить ко всем.
     *  Запуски разнесены на 12 с, чтобы BLE-соединения к разным часам не наложились.
     *  Используется и солнечной, и погодной веткой точного будильника.
     *  ФИЧА 2: kind — вид отметки для очереди досылки (KIND_SUN / KIND_WEATHER);
     *  после sendAlarmVibe запись в очереди гасится, чтобы досылка не продублировала её. */
    private static void strongMark(Context app, String kind) {
        android.content.SharedPreferences sp =
                app.getSharedPreferences("settings", Context.MODE_PRIVATE);
        Set<String> macs = SyncEngine.savedMacs(app);
        if (macs.isEmpty()) {
            LogStore.add(app, "Сильная отметка: список часов пуст");
            return;
        }
        Handler main = new Handler(Looper.getMainLooper());
        int i = 0;
        for (String m : macs) {
            String mode = sp.getString("mode_" + m, "normal");
            if ("pause".equals(mode)) {
                LogStore.add(app, "Сильная отметка: часы " + m + " на паузе — пропущены");
                continue;
            }
            final String mac = m;
            final long delayMs = i * 12000L;
            i++;
            LogStore.add(app, "Сильная отметка: " + mac + " — sendAlarmVibe через "
                    + (delayMs / 1000) + " с");
            main.postDelayed(() -> {
                try {
                    SyncEngine.get(app).sendAlarmVibe(mac);
                    // ФИЧА 2: отметка ушла на часы — гасим её в очереди досылки,
                    // чтобы на следующем тике dispatchDue не отправил её второй раз.
                    PendingMarksStore.markPlayed(app, mac, kind);
                } catch (Throwable t) {
                    LogStore.add(app, "Сильная отметка: ошибка для " + mac + ": " + t);
                }
            }, delayMs);
        }
        LogStore.add(app, "Сильная отметка: поставлена на " + i + " час(ов)");
    }

    // ================== ЖИВАЯ СВОДКА «СОЛНЦЕ» ==================
    // Постоянное (ongoing) беззвучное уведомление с временем ближайших
    // восхода и заката. ColorOS может показывать его как «живое оповещение»
    // (капсула у выреза камеры, экран блокировки, AOD) — управление в
    // Настройки -> Уведомления -> Живые оповещения. Времена показываются
    // те же, по которым звенит отметка (со сдвигом +5 минут из SunTimes).
    // Обновляется при планировании будильника и после каждого автосинка.

    private static String hhmm(long t) {
        return new SimpleDateFormat("HH:mm", Locale.getDefault()).format(new Date(t));
    }

    /** Публикует/обновляет постоянное уведомление-сводку «Солнце».
     *  Заголовок — ближайшее событие одним словом («Восход»/«Закат») для капсулы,
     *  первая строка — времена восхода и заката, вторая — отсчёт и прогресс дня/ночи. */
    private static void safePublishWithWeather(Context ctx) {
        // Сначала обновляем погоду (если класс Weather существует)
        Weather.refreshNow(ctx);
        LogStore.add(ctx, "Weather: погода запрошена (safePublish)");
        // Потом публикуем уведомление
        publishSunLive(ctx);
    }
    public static void publishSunLive(Context ctx) {
        android.content.SharedPreferences sp = ctx.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE);
        boolean show = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
                .getBoolean("show_countdown", true);
        if (!show) {
            try {
                NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null) nm.cancel(LIVE_NOTIF_ID);
            } catch (Exception ignored) {}
            return;
        }
        NotificationManager nm =
                (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null || !nm.areNotificationsEnabled()) return;
        Notification n = buildSunLiveNotification(ctx);
        if (n == null) return;
        nm.notify(LIVE_NOTIF_ID, n);

        // В журнал пишем только когда меняются сами времена — иначе тик заспамит журнал.
        try {
            android.content.SharedPreferences prefs =
                    ctx.getSharedPreferences("settings", Context.MODE_PRIVATE);
            String prevText = sp.getString("last_live_text", null);
            if (!sLastLiveBase.equals(prevText)) {
                sp.edit().putString("last_live_text", sLastLiveBase).apply();
                LogStore.add(ctx, "Живая сводка обновлена: " + sLastLiveBase);
            }
        } catch (Exception ignored) {}
    }

    private static String sLastLiveBase = "";

    /** Собирает уведомление-сводку без публикации. Используется и воркером,
     *  и ForegroundService (одна карточка в шторке на двоих). Может вернуть null,
     *  если времена посчитать не удалось — тогда сервис покажет запасную карточку. */
    public static Notification buildSunLiveNotification(Context ctx) {
        NotificationManager nm =
                (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return null;

        long now = System.currentTimeMillis();
        long sunrise = SunTimes.nextSunrise(now);
        long sunset = SunTimes.nextSunset(now);
        if (sunrise == -1 && sunset == -1) return null;

        // Первая строка: времена событий.
        StringBuilder sb = new StringBuilder();
        if (sunrise != -1) sb.append("Восход ").append(hhmm(sunrise));
        if (sunset != -1) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append("Закат ").append(hhmm(sunset));
        }
        String base = sb.toString();

        // Короткий заголовок капсулы: ближайшее событие одним словом.
        String title = "";

        // Отсчёт до ближайшего события.
        long nearest = (sunrise != -1 && sunset != -1) ? Math.min(sunrise, sunset)
                : (sunrise != -1 ? sunrise : sunset);
        long msLeft = Math.max(0, nearest - now);
        long hh = msLeft / 3600000;
        long mm = (msLeft % 3600000) / 60000;
        StringBuilder in = new StringBuilder("через ");
        if (hh > 0) in.append(hh).append(" ч ");
        in.append(mm).append(" мин");

        // Прогресс: днём — от восхода к закату, ночью — от заката к восходу.
        boolean day = (sunrise != -1 && sunset != -1 && sunset < sunrise);
        int pct = -1;
        long startP = -1, endP = -1;
        if (day) {
            endP = sunset;
            startP = SunTimes.nextSunrise(now - 24L * 3600_000L);
        } else if (sunrise != -1) {
            endP = sunrise;
            startP = SunTimes.nextSunset(now - 24L * 3600_000L);
        }
        if (startP != -1 && endP != -1 && startP < now && now < endP && endP > startP) {
            pct = (int) ((now - startP) * 100L / (endP - startP));
            if (pct < 0) pct = 0;
            if (pct > 100) pct = 100;
        }

        // Вторая строка: отсчёт и процент.
        String line2 = in.toString();
        if (pct >= 0) line2 += " · " + (day ? "день" : "ночь") + " " + pct + "%";
        String w = Weather.cached(ctx);
        if (w != null && !w.isEmpty()) line2 += " · " + w;
        String full = base + "\n" + line2;

        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CH_LIVE, "Солнце: живая сводка",
                    NotificationManager.IMPORTANCE_LOW);
            ch.setSound(null, null);
            ch.enableVibration(false);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
            b = new Notification.Builder(ctx, CH_LIVE);
        } else {
            b = new Notification.Builder(ctx);
        }
        b.setSmallIcon(android.R.drawable.ic_menu_today)
                .setContentTitle(title)
                .setContentText(base)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false);
        b.setStyle(new Notification.BigTextStyle().bigText(full));
        if (pct >= 0) b.setProgress(100, pct, false);
        if (pct >= 0) b.setColor(barColor(day, pct));
        if (Build.VERSION.SDK_INT >= 27) b.setColorized(true);
        try {
            Intent open = ctx.getPackageManager().getLaunchIntentForPackage(ctx.getPackageName());
            if (open != null) {
                b.setContentIntent(PendingIntent.getActivity(ctx, 0, open,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
            }
        } catch (Exception ignored) {}
        sLastLiveBase = base;
        return b.build();
    }

    /** Цвет полоски сводки: день — от бледно-жёлтой (#F6C95D) к оранжевой (#E65100),
     *  ночь — от голубой (#9FA8DA) к тёмно-синей (#1A237E), плавно по проценту. */
    static int barColor(boolean day, int pct) {
        int from = day ? 0xFFF6C95D : 0xFF9FA8DA;
        int to = day ? 0xFFE65100 : 0xFF1A237E;
        float t = Math.max(0, Math.min(100, pct)) / 100f;
        int r = (int) (((from >> 16) & 0xFF) + t * (((to >> 16) & 0xFF) - ((from >> 16) & 0xFF)));
        int g = (int) (((from >> 8) & 0xFF) + t * (((to >> 8) & 0xFF) - ((from >> 8) & 0xFF)));
        int bl = (int) ((from & 0xFF) + t * ((to & 0xFF) - (from & 0xFF)));
        return 0xFF000000 | (r << 16) | (g << 8) | bl;
    }

    /** Тест цвета полоски: последовательно перекрашивает капсулу в пять состояний
     *  (утро -> полдень -> предзакат -> сумерки -> ночь) с паузой 1,2 с.
     *  Bluetooth не трогает; в конце возвращает честный цвет по текущему времени. */
    public static void runColorTest(Context ctx) {
        LogStore.add(ctx, "Тест цвета: прогон пяти состояний полоски");
        Handler h = new Handler(Looper.getMainLooper());
        int[][] steps = { {0, 10}, {1, 40}, {1, 85}, {0, 15}, {0, 75} }; // {day, pct}
        for (int i = 0; i < steps.length; i++) {
            final boolean d = steps[i][0] == 1;
            final int pc = steps[i][1];
            h.postDelayed(() -> publishLiveForced(ctx, d, pc), 1200L * (i + 1));
        }
        h.postDelayed(() -> safePublishWithWeather(ctx), 1200L * (steps.length));
    }

    /** Показ капсулы с принудительным цветом полоски (для теста цвета). */
    private static void publishLiveForced(Context ctx, boolean day, int pct) {
        NotificationManager nm =
                (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null || !nm.areNotificationsEnabled()) return;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CH_LIVE, "Солнце: живая сводка",
                    NotificationManager.IMPORTANCE_LOW);
            ch.setSound(null, null);
            ch.enableVibration(false);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        String state = day ? "день" : "ночь";
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) b = new Notification.Builder(ctx, CH_LIVE);
        else b = new Notification.Builder(ctx);
        b.setSmallIcon(android.R.drawable.ic_menu_today)
                .setContentTitle("Тест цвета")
                .setContentText(state + " " + pct + "%")
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setStyle(new Notification.BigTextStyle().bigText("Тест цвета: " + state + " " + pct + "%"))
                .setProgress(100, pct, false)
                .setColor(barColor(day, pct))
                .setColorized(true);
        nm.notify(LIVE_NOTIF_ID, b.build());
    }

    public static void testBackgroundVibe(Context context) {
        Data data = new Data.Builder()
                .putString(KEY_TYPE, "sunvibe тест")
                .putLong(KEY_TIME, System.currentTimeMillis())
                .putBoolean(KEY_VIBE, true)
                .build();
        OneTimeWorkRequest request = new OneTimeWorkRequest.Builder(AutoSyncWorker.class)
                .setInitialDelay(60, TimeUnit.SECONDS)
                .setInputData(data)
                .build();
        WorkManager.getInstance(context).enqueueUniqueWork(
                BG_TEST_WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                request);
        LogStore.add(context, "Фоно-тест: задача на вибрацию через 60 секунд");
    }

    // ================== ТОЧНЫЕ БУДИЛЬНИКИ (AlarmManager) ==================
    // Вибро-отметки восход/закат срабатывают минута в минуту:
    // будильник (AlarmManager.setExactAndAllowWhileIdle) бьёт в момент события
    // СО СДВИГОМ +5 минут (поправка живёт в SunTimes.nextEvent),
    // шлёт уведомление-вибрацию и ставит синк в очередь WorkManager.
    // Сам синк остаётся в WorkManager — ему точность не критична.

    /** Приёмник точного будильника: вибро-отметка + синк + планирование следующего события.
     *  Обслуживает и солнечные события, и погодную отметку (тип "weather"). */
    public static final class SunAlarmReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            Context app = context.getApplicationContext();
            String kindExtra = intent.getStringExtra(KEY_TYPE);
            if ("weather".equals(kindExtra)) {
                handleWeatherAlarm(app, intent);
                return;
            }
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

            // Защита от ранней доставки: система иногда срабатывает будильник
            // на пару минут раньше события (наблюдалось на OPPO/ColorOS).
            // Тогда просто переставляем будильник на точный момент и ждём.
            if (now < eventTime - 90_000L) {
                armSunAlarm(app, eventTime);
                String when = new SimpleDateFormat("HH:mm", Locale.getDefault())
                        .format(new Date(eventTime));
                LogStore.add(app, "Будильник пришёл рано — отметка (" + label
                        + ") отложена до " + when);
                return;
            }

            // Дедупликация: одно и то же событие не должно отмечаться дважды
            // (например, при повторной доставке будильника).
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
            boolean respectDnd = sp.getBoolean("respect_dnd_watch", false);
            if (vibeOn) {
                NotificationManager dndNm =
                        (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
                int filter;
                try {
                    filter = dndNm != null ? dndNm.getCurrentInterruptionFilter()
                            : NotificationManager.INTERRUPTION_FILTER_ALL;
                } catch (Exception e) {
                    filter = NotificationManager.INTERRUPTION_FILTER_ALL;
                }
                if (respectDnd && filter != NotificationManager.INTERRUPTION_FILTER_ALL) {
                    LogStore.add(app, "Не беспокоить активно — вибрация на часы пропущена");
                } else {
                    LogStore.add(app, "Вибро-отметка (" + label + "): точный будильник сработал");
                    LogStore.add(app, "Вибро-отметка (" + label + "): дельта до события "
                            + ((eventTime - now) / 1000L) + " с");
                    // Окно бодрости: CPU бодрствует, пока отыгрываются будильные
                    // соединения всех часов и мостик до синка.
                    openWakeWindow(app);
                    strongMark(app, PendingMarksStore.KIND_SUN);
                    notifyMark(app, label, true, eventTime);
                }
            } else {
                LogStore.add(app, "Вибро-отметка (" + label + "): выключена галочкой");
            }

            // Синк — через WorkManager: переживёт Doze и не тормозит приёмник.
            // Ставится с задержкой, чтобы не открыть второе соединение к часам,
            // пока идёт будильное соединение сильной отметки.
            try {
                Data data = new Data.Builder()
                        .putString(KEY_TYPE, label.equals("восход") ? "sunrise" : "sunset")
                        .putLong(KEY_TIME, eventTime)
                        .putBoolean(KEY_VIBE, true)
                        .build();
                WorkManager.getInstance(app).enqueue(
                        new OneTimeWorkRequest.Builder(AutoSyncWorker.class)
                                .setInputData(data)
                                .setInitialDelay(SYNC_AFTER_MARK_DELAY_SEC, TimeUnit.SECONDS)
                                .build());
            } catch (Exception e) {
                LogStore.add(app, "Будильник: не удалось поставить синк в очередь");
            }

            scheduleNextSunAlarm(app);
        }
    }

    // ================== ПОГОДНАЯ ВИБРО-ОТМЕТКА ==================
    // Тот же приёмник SunAlarmReceiver (доп. манифеста не требует), тот же
    // точный будильник, только от аларма отличается типом "weather" и тем,
    // что время берётся из прогноза (Weather.scheduledVibeAt).

    /** Погодная ветка будильника: обещанный дождь/снег наступил — шлём сильную отметку. */
    private static void handleWeatherAlarm(Context app, Intent intent) {
        android.content.SharedPreferences sp =
                app.getSharedPreferences("settings", Context.MODE_PRIVATE);
        if (!sp.getBoolean("autosync", false)) {
            LogStore.add(app, "Погодный будильник: автосинк выключен, отметка пропущена");
            Weather.clearScheduledVibe(app);
            return;
        }
        long eventTime = intent.getLongExtra(KEY_TIME, 0);
        if (eventTime <= 0) eventTime = System.currentTimeMillis();

        // Отыграли — снимаем отметку из прогноза, чтобы не зазвенела второй раз.
        Weather.clearScheduledVibe(app);

        boolean vibeOn = sp.getBoolean("vibrate_on_sync", true);
        boolean respectDnd = sp.getBoolean("respect_dnd_watch", false);
        if (vibeOn) {
            NotificationManager dndNm =
                    (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
            int filter;
            try {
                filter = dndNm != null ? dndNm.getCurrentInterruptionFilter()
                        : NotificationManager.INTERRUPTION_FILTER_ALL;
            } catch (Exception e) {
                filter = NotificationManager.INTERRUPTION_FILTER_ALL;
            }
            if (respectDnd && filter != NotificationManager.INTERRUPTION_FILTER_ALL) {
                LogStore.add(app, "Не беспокоить активно — погодная вибрация на часы пропущена");
            } else {
                String when = new SimpleDateFormat("HH:mm", Locale.getDefault())
                        .format(new Date(eventTime));
                LogStore.add(app, "Погодная отметка (осадки, " + when
                        + "): точный будильник сработал — сильная отметка на часы");
                // Окно бодрости — так же, как для солнечной отметки.
                openWakeWindow(app);
                strongMark(app, PendingMarksStore.KIND_WEATHER);
                notifyMark(app, "осадки " + when, true, eventTime);
            }
        } else {
            LogStore.add(app, "Погодная отметка: выключена галочкой");
        }

        // Синк — с той же задержкой 45 с, что и после солнечной отметки:
        // сильная отметка поднимает свои соединения, им нельзя мешать.
        try {
            Data data = new Data.Builder()
                    .putString(KEY_TYPE, "weather")
                    .putLong(KEY_TIME, eventTime)
                    .putBoolean(KEY_VIBE, true)
                    .build();
            WorkManager.getInstance(app).enqueue(
                    new OneTimeWorkRequest.Builder(AutoSyncWorker.class)
                            .setInputData(data)
                            .setInitialDelay(SYNC_AFTER_MARK_DELAY_SEC, TimeUnit.SECONDS)
                            .build());
        } catch (Exception e) {
            LogStore.add(app, "Погодный будильник: не удалось поставить синк в очередь");
        }
    }

    private static PendingIntent weatherPendingIntent(Context context, long eventTime) {
        Intent i = new Intent(context, SunAlarmReceiver.class)
                .putExtra(KEY_TIME, eventTime)
                .putExtra(KEY_TYPE, "weather");
        return PendingIntent.getBroadcast(context, WEATHER_ALARM_REQ, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /** Ставит/переносит погодный точный будильник по текущему прогнозу.
     *  Вызывается после каждого обновления погоды (тик сводки, запуск синка).
     *  ФИЧА 2: назначенная отметка попадает в очередь досылки (с дедупликацией),
     *  отменённая прогнозом — из очереди гасится. */
    public static void scheduleNextWeatherAlarm(Context context) {
        AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        long at = Weather.scheduledVibeAt(context);
        if (at <= System.currentTimeMillis() + 30_000L) {
            // Осадков не обещано (или время уже прошло) — убираем будильник, если висел.
            try { am.cancel(weatherPendingIntent(context, 0)); } catch (Exception ignored) {}
            // ФИЧА 2: отметки из очереди досылки гасим — осадков больше не будет,
            // досылать нечего. Это и после штатного отыгрыша безопасно (уже погашено).
            cancelWeatherMarks(context);
            return;
        }
        PendingIntent pi = weatherPendingIntent(context, at);
        boolean exact = true;
        if (Build.VERSION.SDK_INT >= 31) {
            try { exact = am.canScheduleExactAlarms(); } catch (Exception e) { exact = false; }
        }
        try {
            if (exact) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
            else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
        } catch (SecurityException e) {
            try { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi); } catch (Exception ignored) {}
            exact = false;
        }
        // ФИЧА 2: прогноз обещает осадки — отметка попадает в очередь досылки.
        // Повторные вызовы на каждом тике гасятся дедупликацией в store.
        queueWeatherMarks(context, at);
        String when = new SimpleDateFormat("HH:mm", Locale.getDefault()).format(new Date(at));
        LogStore.add(context, "Погодный будильник: вибро на часы в " + when
                + (exact ? " (точный)" : " (неточный — разрешите точные будильники)"));
    }

    /** ФИЧА 2: записать погодную отметку в очередь досылки для всех непаузных часов. */
    private static void queueWeatherMarks(Context context, long at) {
        android.content.SharedPreferences sp =
                context.getSharedPreferences("settings", Context.MODE_PRIVATE);
        for (String m : SyncEngine.savedMacs(context)) {
            if ("pause".equals(sp.getString("mode_" + m, "normal"))) continue;
            PendingMarksStore.add(context, m, PendingMarksStore.KIND_WEATHER, at);
        }
    }

    /** ФИЧА 2: погасить погодные записи очереди для всех часов (прогноз отменился). */
    private static void cancelWeatherMarks(Context context) {
        for (String m : SyncEngine.savedMacs(context)) {
            PendingMarksStore.markPlayed(context, m, PendingMarksStore.KIND_WEATHER);
        }
    }

    private static PendingIntent sunPendingIntent(Context context, long eventTime) {
        Intent i = new Intent(context, SunAlarmReceiver.class).putExtra(KEY_TIME, eventTime);
        return PendingIntent.getBroadcast(context, SUN_ALARM_REQ, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /** Ставит точный будильник на указанный момент. Возвращает true, если будильник точный. */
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
        // Подчищаем остатки старой WorkManager-задачи sunvibe: с переходом на будильники
        // она больше не используется, а забытая копия могла бы вибрировать второй раз.
        try {
            WorkManager.getInstance(context).cancelUniqueWork(SUN_WORK_NAME);
        } catch (Exception ignored) {}

        long now = System.currentTimeMillis();
        long next = SunTimes.nextEvent(now);
        if (next == -1) {
            LogStore.add(context, "Будильник: не удалось рассчитать восход/закат");
            return;
        }
        // Страховка: не планируем событие, которое уже прошло.
        if (next <= now) next = SunTimes.nextEvent(now + 60_000L);
        if (next == -1) {
            LogStore.add(context, "Будильник: не удалось рассчитать восход/закат");
            return;
        }
        boolean exact = armSunAlarm(context, next);

        // ФИЧА 2: отметка записывается в очередь досылки в момент планирования.
        // Если будильник штатно сработает — strongMark погасит запись через markPlayed.
        // Если будильник не доставлен (телефон спал/убит) — ближайший тик сводки
        // увидит опоздание и досвоёт отметку через dispatchDue.
        // Повторные вызовы на каждом тике гасятся дедупликацией в store.
        android.content.SharedPreferences spM =
                context.getSharedPreferences("settings", Context.MODE_PRIVATE);
        for (String m : SyncEngine.savedMacs(context)) {
            if ("pause".equals(spM.getString("mode_" + m, "normal"))) continue;
            PendingMarksStore.add(context, m, PendingMarksStore.KIND_SUN, next);
        }

        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(next);
        String label = cal.get(Calendar.HOUR_OF_DAY) < 12 ? "восход" : "закат";
        String when = new SimpleDateFormat("dd.MM HH:mm", Locale.getDefault()).format(new Date(next));
        LogStore.add(context, "Следующая вибро-отметка: " + label + " в " + when
                + (exact ? " (точный будильник)"
                         : " (неточный — разрешите точные будильники в настройках приложения)"));

        // Обновляем живую сводку свежими временами восхода/заката.
        publishSunLive(context);
    }

    public static void schedule(Context context, long intervalHours) {
        try {
            WorkManager.getInstance(context).cancelUniqueWork(BG_TEST_WORK_NAME);
        } catch (Exception ignored) {}
        WorkManager wm = WorkManager.getInstance(context);
        wm.cancelUniqueWork(WORK_NAME);
        scheduleFixedBackup(context, NIGHT_WORK_NAME, 1);
        scheduleFixedBackup(context, MORNING_WORK_NAME, 6);
        scheduleNextSunAlarm(context);
        scheduleNextWeatherAlarm(context);

        // Тик живой сводки: обновляет полоску прогресса каждые 15 минут без синка.
        try {
            Data tickData = new Data.Builder().putString(KEY_TYPE, "livetick").build();
            PeriodicWorkRequest tickReq = new PeriodicWorkRequest.Builder(
                    AutoSyncWorker.class, 15, TimeUnit.MINUTES)
                    .setInputData(tickData)
                    .build();
            wm.enqueueUniquePeriodicWork(
                    LIVE_TICK_NAME, ExistingPeriodicWorkPolicy.REPLACE, tickReq);
        } catch (Exception ignored) {}

        LogStore.add(context, "Автосинк включён: страховка 01:00 и 06:00 + по восходу/закату + тик сводки каждые 15 мин");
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
        wm.cancelUniqueWork(LIVE_TICK_NAME);
        try {
            AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
            if (am != null) {
                am.cancel(sunPendingIntent(context, System.currentTimeMillis()));
                am.cancel(weatherPendingIntent(context, 0));
            }
        } catch (Exception ignored) {}
        try {
            NotificationManager nm =
                    (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(LIVE_NOTIF_ID);
        } catch (Exception ignored) {}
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
