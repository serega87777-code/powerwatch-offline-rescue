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
import android.graphics.Color;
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

public class AutoSyncWorker extends Worker {

    private static final String WORK_NAME = "powerwatch-autosync";
    private static final String SUN_WORK_NAME = "powerwatch-sunsync";
    private static final String NIGHT_WORK_NAME = "powerwatch-backup-0100";
    private static final String MORNING_WORK_NAME = "powerwatch-backup-0600";
    private static final String BG_TEST_WORK_NAME = "powerwatch-bg-vibe-test";
    private static final String KEY_TYPE = "type";
    private static final String KEY_TIME = "scheduled_time";
    private static final String KEY_LAST_MARK = "last_sun_mark";
    private static final int SUN_ALARM_REQ = 1001;
    private static final String LIVE_TICK_NAME = "powerwatch-live-tick";
    private static final String CH_STATE = "sync_state_card";
    private static final int STATE_NOTIF_ID = 4243;

    private static final String CH_OK = "vibe_mark_ok";
    private static final String CH_ERR = "vibe_mark_err";
    private static final String CH_LIVE = "sun_live_update";
    private static final int LIVE_NOTIF_ID = 4242;
    private static final long[] PAT_OK = {0, 600, 250, 150, 250, 150, 250, 600};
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

        // Тик живой сводки: только двигает полоску, к часам не подключается.
        if (kind.equals("livetick")) {
            publishSunLive(app);
            return Result.success();
        }

        long scheduledTime = getInputData().getLong(KEY_TIME, System.currentTimeMillis());

        // Вибро-отметка: по восходу/закату шлём команду вибрации на сами часы.
        // Ветка оставлена для теста ("sunvibe тест") и для совместимости со старыми задачами.
        // Основной путь теперь: точный будильник SunAlarmReceiver -> notifyMark + разовый синк.
        if (kind.startsWith("sunvibe")) {
            String label = kind.endsWith("sunrise") ? "восход"
                    : kind.endsWith("sunset") ? "закат" : "фоно-тест";
            boolean vibeOn = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
                    .getBoolean("vibrate_on_sync", true);
            if (vibeOn) {
                LogStore.add(app, "Вибро-отметка (" + label + "): команда на часы");
                SyncEngine.get(app).queueVibe(new byte[] {(byte)0x84, (byte)0x40});
                Result r = syncAll();
                scheduleNextSunSync(app);
                return r;
            } else {
                LogStore.add(app, "Вибро-отметка (" + label + "): выключена галочкой");
                scheduleNextSunSync(app);
                return Result.success();
            }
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

        // Обновляем живую сводку «Солнце» (капсула/уведомление) свежими временами.
        publishSunLive(app);

        // Карточка о проблеме — только когда прогон не удался полностью;
        // при успехе молчим и снимаем прежнюю карточку, если была.
        if (!"ok".equals(state)) notifyState(app, state);
        else clearStateCard(app);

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
        long[] pattern = ok ? PAT_OK : PAT_ERR;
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

    // ================== ЖИВАЯ СВОДКА «СОЛНЦЕ» ==================
    // Постоянное (ongoing) беззвучное уведомление с временем ближайших
    // восхода и заката. ColorOS может показывать его как «живое оповещение»
    // (капсула у выреза камеры, экран блокировки, AOD) — управление в
    // Настройки -> Уведомления -> Живые оповещения. Времена показываются
    // те же, по которым звенит отметка (со сдвигом +5 минут из SunTimes).
    // Обновляется при планировании будильника, после каждого автосинка
    // и тиком каждые 15 минут; полоска переливается из светлого в тёмный.

    private static String hhmm(long t) {
        return new SimpleDateFormat("HH:mm", Locale.getDefault()).format(new Date(t));
    }

    /** Публикует/обновляет постоянное уведомление-сводку «Солнце». */
    public static void publishSunLive(Context ctx) {
        NotificationManager nm =
                (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null || !nm.areNotificationsEnabled()) return;

        long now = System.currentTimeMillis();
        long sunrise = SunTimes.nextSunrise(now);
        long sunset = SunTimes.nextSunset(now);
        if (sunrise == -1 && sunset == -1) return;

        // Короткий заголовок капсулы: ближайшее событие одним словом.
        String title;
        if (sunrise != -1 && sunset != -1) title = (sunrise < sunset) ? "Восход" : "Закат";
        else if (sunrise != -1) title = "Восход";
        else title = "Закат";

        StringBuilder sb = new StringBuilder();
        if (sunrise != -1) sb.append("Восход ").append(hhmm(sunrise));
        if (sunset != -1) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append("Закат ").append(hhmm(sunset));
        }
        String base = sb.toString();

        // Прогресс: днём — от восхода к закату, ночью — от заката к восходу.
        int pct = -1;
        boolean isDay = (sunrise != -1 && sunset != -1 && now > sunrise && now < sunset);
        long start = -1, end = -1;
        if (isDay) {
            start = SunTimes.nextSunrise(now - 24L * 3600_000L); // самый свежий восход
            end = sunset;
        } else if (sunrise != -1) {
            start = SunTimes.nextSunset(now - 24L * 3600_000L);  // самый свежий закат
            end = sunrise;
        }
        if (start != -1 && end != -1 && start < now && now < end && end > start) {
            pct = (int) ((now - start) * 100L / (end - start));
            if (pct < 0) pct = 0;
            if (pct > 100) pct = 100;
        }

        String text = (pct >= 0)
                ? base + " · " + (isDay ? "день" : "ночь") + " " + pct + "%"
                : base;

        // Цвет капсулы: перетекает из светлого в тёмный по ходу суток.
        // Днём — от бледно-жёлтого к глубокому оранжевому (рассвет к закату),
        // ночью — от сумеречного к тёмно-синему (закат к рассвету).
        // Обновляется на каждом тике, то есть ступенями раз в 15 минут.
        int color;
        if (pct >= 0) {
            float f = pct / 100f;
            color = lerpColor(isDay ? 0xFFF6C95D : 0xFF9FA8DA,
                              isDay ? 0xFFE65100 : 0xFF1A237E, f);
        } else {
            color = isDay ? 0xFFF59A3C : 0xFF5C6BC0;
        }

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
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setColor(color);
        if (pct >= 0) b.setProgress(100, pct, false);
        try {
            Intent open = ctx.getPackageManager().getLaunchIntentForPackage(ctx.getPackageName());
            if (open != null) {
                b.setContentIntent(PendingIntent.getActivity(ctx, 0, open,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
            }
        } catch (Exception ignored) {}
        nm.notify(LIVE_NOTIF_ID, b.build());

        // В журнал пишем только когда меняются сами времена — иначе тик заспамит журнал.
        android.content.SharedPreferences sp =
                ctx.getSharedPreferences("settings", Context.MODE_PRIVATE);
        String prevText = sp.getString("last_live_text", null);
        if (!base.equals(prevText)) {
            sp.edit().putString("last_live_text", base).apply();
            LogStore.add(ctx, "Живая сводка обновлена: " + base);
        }
    }

    /** Плавный переход между двумя цветами: f от 0 (c1) до 1 (c2). */
    private static int lerpColor(int c1, int c2, float f) {
        int r = Math.round(Color.red(c1) + (Color.red(c2) - Color.red(c1)) * f);
        int g = Math.round(Color.green(c1) + (Color.green(c2) - Color.green(c1)) * f);
        int bl = Math.round(Color.blue(c1) + (Color.blue(c2) - Color.blue(c1)) * f);
        return Color.rgb(r, g, bl);
    }

    /** Тихая карточка о неполадке прогона: без звука и вибрации. */
    public static void notifyState(Context ctx, String state) {
        NotificationManager nm =
                (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null || !nm.areNotificationsEnabled()) return;
        String text = "partial".equals(state)
                ? "Прогон завершён частично: не все часы ответили"
                : "Прогон завершился ошибкой";
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CH_STATE, "Состояние синка",
                    NotificationManager.IMPORTANCE_LOW);
            ch.setSound(null, null);
            ch.enableVibration(false);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
            b = new Notification.Builder(ctx, CH_STATE);
        } else {
            b = new Notification.Builder(ctx);
        }
        b.setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentTitle("Open PW Sync")
                .setContentText(text)
                .setAutoCancel(true)
                .setOnlyAlertOnce(true);
        try {
            Intent open = ctx.getPackageManager().getLaunchIntentForPackage(ctx.getPackageName());
            if (open != null) {
                b.setContentIntent(PendingIntent.getActivity(ctx, 0, open,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
            }
        } catch (Exception ignored) {}
        nm.notify(STATE_NOTIF_ID, b.build());
        LogStore.add(ctx, "Карточка состояния: " + text);
    }

    /** Убирает карточку о неполадке, когда всё снова хорошо. */
    public static void clearStateCard(Context ctx) {
        try {
            NotificationManager nm =
                    (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(STATE_NOTIF_ID);
        } catch (Exception ignored) {}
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

    // ================== ТОЧНЫЕ БУДИЛЬНИКИ (AlarmManager) ==================
    // Вибро-отметки восход/закат срабатывают минута в минуту:
    // будильник (AlarmManager.setExactAndAllowWhileIdle) бьёт в момент события
    // СО СДВИГОМ +5 минут (поправка живёт в SunTimes.nextEvent),
    // шлёт уведомление-вибрацию и ставит синк в очередь WorkManager.
    // Сам синк остаётся в WorkManager — ему точность не критична.

    /** Приёмник точного будильника: вибро-отметка + синк + планирование следующего события. */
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
            if (vibeOn) {
                LogStore.add(app, "Вибро-отметка (" + label + "): точный будильник сработал");
                SyncEngine.get(app).queueVibe(new byte[] {(byte)0x84, (byte)0x40});
                notifyMark(app, label, true, eventTime);
            } else {
                LogStore.add(app, "Вибро-отметка (" + label + "): выключена галочкой");
            }

            // Синк — через WorkManager: переживёт Doze и не тормозит приёмник.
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
        WorkManager wm = WorkManager.getInstance(context);
        wm.cancelUniqueWork(WORK_NAME);
        scheduleFixedBackup(context, NIGHT_WORK_NAME, 1);
        scheduleFixedBackup(context, MORNING_WORK_NAME, 6);
        scheduleNextSunAlarm(context);
        scheduleLiveTick(context);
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

    /** Периодический тик живой сводки: обновляет полоску и цвет капсулы каждые 15 минут. */
    private static void scheduleLiveTick(Context context) {
        try {
            Data data = new Data.Builder().putString(KEY_TYPE, "livetick").build();
            PeriodicWorkRequest request = new PeriodicWorkRequest.Builder(
                    AutoSyncWorker.class, 15, TimeUnit.MINUTES)
                    .setInputData(data)
                    .build();
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                    LIVE_TICK_NAME, ExistingPeriodicWorkPolicy.REPLACE, request);
        } catch (Exception ignored) {}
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
            if (am != null) am.cancel(sunPendingIntent(context, System.currentTimeMillis()));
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
