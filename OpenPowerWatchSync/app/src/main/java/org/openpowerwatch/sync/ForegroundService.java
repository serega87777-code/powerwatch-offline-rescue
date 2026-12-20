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

public class ForegroundService extends Service {
    // Тот же id, что у живой сводки воркера: сервис и воркер обновляют ОДНУ карточку.
    private static final int NOTIF_ID = 4242;
    // Старый кадр из прежних сборок (иконка-компас) — убираем при старте.
    private static final int OLD_NOTIF_ID = 991;
    private static final String CHANNEL_ID = "fg_sync_channel";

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
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) nm.cancel(OLD_NOTIF_ID);
        handler.removeCallbacks(updater);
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
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID,
                    "Фоновая работа", NotificationManager.IMPORTANCE_LOW);
            ch.setSound(null, null);
            ch.enableVibration(false);
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    /** Единственная карточка в шторке — та же живая сводка, что и у воркера. */
    private Notification buildNotif() {
        Notification n = AutoSyncWorker.buildSunLiveNotification(this);
        if (n != null) return n;
        // Запасной кадр, если времена посчитать не удалось.
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            b = new Notification.Builder(this, CHANNEL_ID);
        } else {
            b = new Notification.Builder(this);
        }
        return b.setContentTitle("Слежение за солнцем")
                .setContentText("Считаем время...")
                .setSmallIcon(android.R.drawable.ic_menu_compass)
                .setOngoing(true)
                .build();
    }

    private void updateNotif() {
        // Обновляем ту же сводку (id 4242) — публикует её воркер.
        AutoSyncWorker.publishSunLive(this);
    }
}
