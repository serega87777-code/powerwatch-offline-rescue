package org.openpowerwatch.sync;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Восстанавливает автосинк и будильник солнца после перезагрузки телефона. */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !"android.intent.action.QUICKBOOT_POWERON".equals(action)) {
            return;
        }
        try {
            boolean autosync = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
                    .getBoolean("autosync", false);
            if (autosync) {
                AutoSyncWorker.schedule(context, 12);
                LogStore.add(context, "BOOT: автосинк восстановлен после перезагрузки");
            } else {
                LogStore.add(context, "BOOT: автосинк выключен — восстановление не требуется");
            }
        } catch (Exception e) {
            LogStore.add(context, "BOOT: ошибка восстановления: " + e.getClass().getSimpleName());
        }
    }
}
