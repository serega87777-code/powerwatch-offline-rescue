package org.openpowerwatch.sync;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Восстанавливает автосинк и будильник солнца после перезагрузки телефона.
 *  ФИЧА 2: при загрузке также досылает пропущенные вибро-отметки из очереди
 *  (PendingMarksStore.dispatchDue) — записи, застрявшие на время выключения. */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        // ФИЧА 2: досылка пропущенных отметок после перезагрузки.
        // Диспетчер сам проверит режимы часов и свободность движка,
        // при пустой очереди или отсутствии опоздавших сделает ничего.
        try {
            PendingMarksStore.dispatchDue(context.getApplicationContext());
        } catch (Exception ignored) {}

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
