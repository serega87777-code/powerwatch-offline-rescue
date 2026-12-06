package org.openpowerwatch.sync;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import androidx.annotation.Nullable;

import java.util.Calendar;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

public class ForegroundService extends Service {
    private static final String CHANNEL_ID = "fg_sync_channel";
    private static final int NOTIF_ID = 991;
    private Handler handler;
    private Runnable updater;

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
        handler = new Handler(Looper.getMainLooper());
        updater = new Runnable() {
            @Override
            public void run() {
                updateNotif();
                handler.postDelayed(this, 60000); // Обновление раз в минуту
            }
        };
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startForeground(NOTIF_ID, buildNotif());
        handler.post(updater);
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        if (handler != null) handler.removeCallbacks(updater);
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) { return null; }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "Фоновая работа", NotificationManager.IMPORTANCE_LOW);
            ch.setSound(null, null);
            ch.enableVibration(false);
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    private Notification buildNotif() {
        long next = SunTimes.nextEvent(System.currentTimeMillis());
        String title = "Слежение за солнцем";
        String text = "Считаем время...";

        if (next != -1) {
            Calendar cal = Calendar.getInstance();
            cal.setTimeInMillis(next);
            boolean isRise = cal.get(Calendar.HOUR_OF_DAY) < 12;
            long diff = next - System.currentTimeMillis();
            long h = TimeUnit.MILLISECONDS.toHours(diff);
            long m = TimeUnit.MILLISECONDS.toMinutes(diff) % 60;
            
            String timeStr = String.format(Locale.US, "%02d:%02d", cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE));
            
            if (isRise) {
                title = "Восход через " + (h > 0 ? h + " ч " : "") + m + " мин";
                text = "🌅 Точное время: " + timeStr;
            } else {
                title = "Закат через " + (h > 0 ? h + " ч " : "") + m + " мин";
                text = "🌇 Точное время: " + timeStr;
            }
        }

        Notification n;
        if (Build.VERSION.SDK_INT >= 26) {
            n = new Notification.Builder(this, CHANNEL_ID)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setSmallIcon(android.R.drawable.ic_menu_compass)
                    .setOngoing(true)
                    .build();
        } else {
            n = new Notification.Builder(this)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setSmallIcon(android.R.drawable.ic_menu_compass)
                    .setOngoing(true)
                    .build();
        }
        return n;
    }

    private void updateNotif() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) nm.notify(NOTIF_ID, buildNotif());
    }
        }
