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

// Предполагаем, что эти классы существуют в проекте, иначе сборка упадет на них
import org.openpowerwatch.sync.Weather;
import org.openpowerwatch.sync.SyncEngine;
import org.openpowerwatch.sync.LogStore;
import org.openpowerwatch.sync.Backup;
import org.openpowerwatch.sync.Vibro;
import org.openpowerwatch.sync.SunTimes;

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
    private static final int SUN_ALARM_REQ = 1001;

    private static final String CH_OK = "vibe_mark_ok";
    private static final String CH_ERR = "vibe_mark_err";
    private static final String CH_LIVE = "sun_live_update";
    private static final int LIVE_NOTIF_ID = 4242;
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

        // Тик живой сводки: только обновляет полоску и отсчёт, к часам не подключается.
        if (kind.equals("livetick")) {
            Weather.refreshNow(app);      
            safePublishWithWeather(app);          
            return Result.success();
        }

        // Вибро-отметка: по восходу/закату шлём команду вибрации на сами часы.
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
                SyncEngine.get(app).queueVibe(new byte {(byte)0x84, (byte)0x40});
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
        String state = lastOk ? "ok" : (partialSeen ? "partial" : "fail");
        app.getSharedPreferences("settings", Context.MODE_PRIVATE)
                .edit().putString("last_sync_state", state).apply();
        
        LogStore.add(app, "Автосинк (" + kind + "): результат — "
                + ("ok".equals(state) ? "успех"
                   : "partial".equals(state) ? "частично (не все часы)" : "ошибка"));

        safePublishWithWeather(app);

        String backupReport = Backup.dailyCheck(app);
        if (backupReport != null) LogStore.add(app, backupReport);

        boolean enabled = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
                .getBoolean("vibrate_on_sync", true);
        if (enabled && kind.startsWith("sunvibe")) {
            notifyMark(app, kind, lastOk || partialSeen, System.currentTimeMillis());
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

        @Override
        public void onStatus(String s) {
            if (s != null && s.contains("PARTIAL")) {
                // partialSeen logic remains if needed
            }
            String prefixed = "[Auto] " + s;
            if (prev != null) prev.onStatus(prefixed);
            LogStore.add(app, prefixed);
        }

        @Override
        public void onLog(String s) {
            String prefixed = "[Auto] " + s;
            if (prev != null) prev.onLog(prefixed);
            LogStore.add(app, prefixed);
        }

        @Override
        public void onSyncResult(boolean ok) {
            main.post(() -> release(ok));
            String msg = "[Auto] finished, ok=" + ok;
            if (prev != null) prev.onLog(msg);
            LogStore.add(app, msg);
        }

        @Override
        public void onScanFinished(Map<String, BluetoothDevice> found) {
            // Пустая реализация
        }
    }

    private static void setFlag(Context ctx, String key, boolean v) {
        ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putBoolean(key, v).apply();
    }

    private static void setLong(Context ctx, String key, long v) {
        ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putLong(key, v).apply();
    }

    public static void notifyMark(Context ctx, String label, boolean ok, long eventTime) {
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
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
                NotificationChannel ch = new NotificationChannel(channelId, "Sync Events", NotificationManager.IMPORTANCE_DEFAULT);
                ch.setSound(null, null);
                ch.enableVibration(true);
                ch.setVibrationPattern(pattern);
                ch.setShowBadge(false);
                nm.createNotificationChannel(ch);

                n = new Notification.Builder(ctx, channelId)
                        .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                        .setContentTitle(title)
                        .setContentText(text)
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
            if (ok) {
                Vibro.syncPattern(ctx);
            } else {
                Vibro.errorPattern(ctx);
            }
        }
    }

    public static void vibrateByType(Context ctx, String type, boolean ok) {
        if (ok) Vibro.syncPattern(ctx); else Vibro.errorPattern(ctx);
    }

    private static String hhmm(long t) {
        return new SimpleDateFormat("HH:mm", Locale.getDefault()).format(new Date(t));
    }

    private static void safePublishWithWeather(Context ctx) {
        Weather.refreshNow(ctx);
        publishSunLive(ctx);
    }

    public static void publishSunLive(Context ctx) {
        NotificationManager nm =
                (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null || !nm.areNotificationsEnabled()) return;
        Notification n = buildSunLiveNotification(ctx);
        if (n == null) return;
        nm.notify(LIVE_NOTIF_ID, n);

        try {
            android.content.SharedPreferences sp =
                    ctx.getSharedPreferences("settings", Context.MODE_PRIVATE);
            String prevText = sp.getString("last_live_text", null);
            if (!sLastLiveBase.equals(prevText)) {
                sp.edit().putString("last_live_text", sLastLiveBase).apply();
                LogStore.add(ctx, "Живая сводка обновлена: " + sLastLiveBase);
            }
        } catch (Exception ignored) {}
    }

    private static String sLastLiveBase = "";

    public static Notification buildSunLiveNotification(Context ctx) {
        NotificationManager nm =
                (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return null;

        long now = System.currentTimeMillis();
        long sunrise = SunTimes.nextSunrise(now);
        long sunset = SunTimes.nextSunset(now);
        if (sunrise == -1 && sunset == -1) return null;

        StringBuilder sb = new StringBuilder();
        if (sunrise != -1) sb.append("Восход ").append(hhmm(sunrise));
        if (sunset != -1) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append("Закат ").append(hhmm(sunset));
        }
        String base = sb.toString();

        String title;
        if (sunrise != -1 && sunset != -1) title = (sunrise < sunset) ? "Восход" : "Закат";
        else if (sunrise != -1) title = "Восход";
        else title = "Закат";

        long nearest = (sunrise != -1 && sunset != -1) ? Math.min(sunrise, sunset)
                : (sunrise != -1 ? sunrise : sunset);
        long msLeft = Math.max(0, nearest - now);
        long hh = msLeft / 3600000;
        long mm = (msLeft % 3600000) / 60000;
        StringBuilder in = new StringBuilder("через ");
        if (hh > 0) in.append(hh).append(" ч ");
        in.append(mm).append(" мин");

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

        String line2 = in.toString();
        if (pct >= 0) line2 += " · " + (day ? "день" : "ночь") + " " + pct + "%";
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
        b.setSmallIcon(android.R.drawable.ic_menu_info_details)
                .setContentTitle(title)
                .setContentText(full)
                .setOngoing(true)
                .setPriority(Notification.PRIORITY_LOW)
                .setShowWhen(false);

        return b.build();
    }

    // ================= ИСПРАВЛЕННЫЙ SunAlarmReceiver =================
    // Здесь была вся проблема со скобками. Теперь структура верна.
    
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
            // на пару минут раньше события.
            if (now < eventTime - 90_000L) {
                armSunAlarm(app, eventTime);
                String when = new SimpleDateFormat("HH:mm", Locale.getDefault())
                        .format(new Date(eventTime));
                LogStore.add(app, "Будильник пришёл рано — отметка (" + label
                        + ") отложена до " + when);
                return;
            }

            // Дедупликация: одно и то же событие не должно отмечаться дважды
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
                    SyncEngine.get(app).queueVibe(new byte {(byte)0x84, (byte)0x40});
                    notifyMark(app, label, true, eventTime);
                }
            } else {
                LogStore.add(app, "Вибро-отметка (" + label + "): выключена галочкой");
            }

            // Синк — через WorkManager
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

    // Вспомогательные методы для будильника (заглушки, если их нет в другом месте)
    private static void armSunAlarm(Context app, long time) {
        // Реализация установки будильника через AlarmManager
        AlarmManager am = (AlarmManager) app.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        
        Intent i = new Intent(app, SunAlarmReceiver.class);
        PendingIntent pi = PendingIntent.getBroadcast(app, SUN_ALARM_REQ, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        
        if (Build.VERSION.SDK_INT >= 23) {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, time, pi);
        } else {
            am.setExact(AlarmManager.RTC_WAKEUP, time, pi);
        }
    }

    private static void scheduleNextSunAlarm(Context app) {
        long now = System.currentTimeMillis();
        long nextSunrise = SunTimes.nextSunrise(now);
        long nextSunset = SunTimes.nextSunset(now);
        
        // Логика планирования следующего будильника (упрощенно)
        // В реальном коде здесь должна быть логика выбора ближайшего события + сдвиг на 5 минут
        long nextEvent = (nextSunrise != -1 && nextSunset != -1) 
                ? Math.min(nextSunrise, nextSunset) 
                : (nextSunrise != -1 ? nextSunrise : nextSunset);
        
        if (nextEvent != -1) {
            armSunAlarm(app, nextEvent + 5 * 60 * 1000); // +5 минут как в оригинале
        }
    }
    
    private static void scheduleNextSunSync(Context app) {
        // Логика планирования периодического синка
        // Заглушка, замените на реальную логику WorkManager
    }
}
