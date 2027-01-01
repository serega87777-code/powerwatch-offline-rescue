package org.openpowerwatch.sync;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

import androidx.work.ExistingWorkPolicy;
import androidx.work.OneTimeWorkRequest;
import androidx.work.WorkManager;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * Очередь пропущенных вибро-отметок (ФИЧА 2: досылка). Сборка №454.
 *
 * РЕШЕНИЕ РАЗВИЛКИ 01.01 (постановка пользователя, трактовка 1):
 *  - Телефонная вибрация — это УВЕДОМЛЕНИЕ, а не отыгрыш. Если Bluetooth
 *    выключен, отметка НЕ снимается с очереди (markPlayed оставляет PENDING).
 *  - Лесенка досылки: попытки достучаться до часов на 1-й, 3-й, 6-й и 9-й
 *    минуте от момента события (LADDER_SEC = 60/180/360/540, все сдвиги
 *    считаются от plannedAt, не от предыдущей попытки).
 *  - Bluetooth включился в любой момент лесенки — на ближайшем слоте отметка
 *    досылается (журнал пишет «ДОСЫЛКА ... опоздание N с, попытка K»),
 *    остальные слоты отменяются.
 *  - Все четыре попытки мимо — отметка сгорает (BURNED) и ждёт следующего
 *    синка. Очередь не копит хвостов.
 *  - Напоминание: пока отметка ждёт Bluetooth, приложение показывает
 *    уведомление «Отметка ждёт Bluetooth» с временем следующей попытки —
 *    чтобы не пропустить 9-минутное окно.
 *
 *  Тикер лесенки: вложенный LadderWorker (WorkManager, тик раз в минуту,
 *  цепочка сама себя перезапускает, переживает смерть процесса).
 *
 *  ВАЖНО: sendAlarmVibe не подтверждает доставку (нет колбэка, свои ретраи
 *  внутри, результат виден только в журнале). Запись помечается SENT сразу
 *  после вызова — осознанное упрощение.
 *
 *  Хранилище: JSONArray в SharedPreferences("settings"), ключ pending_marks.
 */
public final class PendingMarksStore {
    private PendingMarksStore() {}

    private static final String KEY_QUEUE = "pending_marks";

    /** Лесенка досылки: секунды от момента события (трактовка 1, решение 01.01). */
    public static final long[] LADDER_SEC = {60L, 180L, 360L, 540L};

    /** Допуск на последний слот: минутный тик может прийти чуть позже 9-й минуты. */
    private static final long LAST_SLOT_TOL_MS = 60L * 1000;

    /** Сколько хранить записи любых состояний. */
    public static final long KEEP_MS = 24L * 60 * 60 * 1000;      // сутки

    /** Виды отметок. */
    public static final String KIND_SUN = "sun";
    public static final String KIND_WEATHER = "weather";

    /** @Deprecated Старый лимит досылки (2 часа). Оставлен для совместимости:
     *  служит страховкой expireOld, если лесенка не доигралась. */
    @Deprecated
    public static final long MAX_LATE_MS = 2L * 60 * 60 * 1000;   // 2 часа

    /** @Deprecated Старое льготное окно. Больше не используется. */
    @Deprecated
    public static final long GRACE_MS = 10L * 60 * 1000;          // 10 минут

    private static final String LADDER_WORK = "pending_ladder";
    private static final String TAG_LADDER = "mark_ladder";
    private static final String NOTIF_CHANNEL = "ladder_reminder";
    private static final int NOTIF_ID = 4747;

    private static SharedPreferences sp(Context c) {
        return c.getSharedPreferences("settings", Context.MODE_PRIVATE);
    }

    private static JSONArray read(Context ctx) {
        try {
            return new JSONArray(sp(ctx).getString(KEY_QUEUE, "[]"));
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    private static void write(Context ctx, JSONArray arr) {
        try {
            sp(ctx).edit().putString(KEY_QUEUE, arr.toString()).apply();
        } catch (Exception e) {
            LogStore.add(ctx, "Очередь: ошибка записи: " + e.getClass().getSimpleName());
        }
    }

    private static boolean btEnabled(Context ctx) {
        try {
            BluetoothManager bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
            BluetoothAdapter a = (bm == null) ? null : bm.getAdapter();
            return a != null && a.isEnabled();
        } catch (Throwable t) {
            return false;
        }
    }

    // =====================================================================
    // ЗАПУСК ТИКЕРА ЛЕСЕНКИ
    // =====================================================================
    private static void startLadder(Context ctx) {
        try {
            OneTimeWorkRequest w = new OneTimeWorkRequest.Builder(LadderWorker.class)
                    .addTag(TAG_LADDER)
                    .build();
            WorkManager.getInstance(ctx).enqueueUniqueWork(LADDER_WORK,
                    ExistingWorkPolicy.REPLACE, w);
        } catch (Throwable ignored) {}
    }

    // =====================================================================
    // ДОБАВЛЕНИЕ ОТМЕТКИ В ОЧЕРЕДЬ
    // Вызывается в воркере в момент планирования (закат, погодная вибрация).
    // Дедупликация: такая же отметка (тот же MAC и вид) с плановым временем
    // в пределах часа уже есть в очереди — повторно не ставим.
    // =====================================================================
    public static void add(Context ctx, String mac, String kind, long plannedAt) {
        if (mac == null || mac.trim().length() != 17 || kind == null) return;
        mac = mac.trim().toUpperCase(Locale.US);
        if (SyncEngine.isTimeOnlyMac(ctx, mac)) {
            LogStore.add(ctx, "Очередь: " + kind + " для " + mac + " не ставлю — режим «только время»");
            return;
        }
        long now = System.currentTimeMillis();
        if (plannedAt <= now - MAX_LATE_MS) {
            LogStore.add(ctx, "Очередь: " + kind + " для " + mac + " уже просрочена — не ставлю");
            return;
        }
        try {
            JSONArray arr = read(ctx);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                if (mac.equals(o.optString("mac")) && kind.equals(o.optString("kind"))) {
                    long p = o.optLong("plannedAt", 0);
                    if (Math.abs(p - plannedAt) < 60L * 60 * 1000) {
                        return; // такая отметка уже в очереди (или только что сыграла)
                    }
                }
            }
            JSONObject o = new JSONObject();
            o.put("mac", mac);
            o.put("kind", kind);
            o.put("plannedAt", plannedAt);
            o.put("addedAt", now);
            o.put("state", "PENDING");
            o.put("attempts", 0);
            arr.put(o);
            write(ctx, arr);
            SimpleDateFormat fmt = new SimpleDateFormat("HH:mm", Locale.getDefault());
            LogStore.add(ctx, "Очередь: + " + kind + " для " + mac
                    + " на " + fmt.format(new Date(plannedAt))
                    + " (всего " + arr.length() + ")");
            startLadder(ctx);
        } catch (Exception e) {
            LogStore.add(ctx, "Очередь: ошибка добавления: " + e.getClass().getSimpleName());
        }
    }

    // =====================================================================
    // ОТМЕТКА О ТОМ, ЧТО ВИБРАЦИЯ ОЫГРАЛА ШТАТНО
    // Если Bluetooth включён — как раньше: отметка уходит в PLAYED, досылка
    // не дублирует. Если Bluetooth выключен — телефонная вибрация считается
    // только УВЕДОМЛЕНИЕМ: отметка остаётся в очереди и стартует лесенка.
    // =====================================================================
    public static void markPlayed(Context ctx, String mac, String kind) {
        if (mac == null || mac.trim().length() != 17) return;
        mac = mac.trim().toUpperCase(Locale.US);
        long now = System.currentTimeMillis();
        boolean changed = false;
        boolean phoneOnly = false;
        try {
            JSONArray arr = read(ctx);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                if (!"PENDING".equals(o.optString("state"))) continue;
                if (!mac.equals(o.optString("mac"))) continue;
                if (kind != null && !kind.equals(o.optString("kind"))) continue;
                long p = o.optLong("plannedAt", 0);
                // штатная игра происходит около планового времени:
                // не раньше чем за 5 минут до и не позже чем через час после
                if (p <= now + 5L * 60 * 1000 && p >= now - 60L * 60 * 1000) {
                    if (btEnabled(ctx)) {
                        o.put("state", "PLAYED");
                        o.put("playedAt", now);
                        arr.put(i, o);
                        changed = true;
                    } else {
                        phoneOnly = true; // отметка остаётся — ждёт лесенку
                    }
                }
            }
            if (changed) {
                write(ctx, arr);
                LogStore.add(ctx, "Очередь: отметка " + (kind == null ? "" : kind)
                        + " для " + mac + " отыграла штатно — досылка отменена");
            } else if (phoneOnly) {
                LogStore.add(ctx, "Очередь: телефон отыграл " + (kind == null ? "" : kind)
                        + " для " + mac + ", но Bluetooth выключен — для часов это уведомление,"
                        + " не отыгрыш. Отметка ждёт лесенку (1/3/6/9 мин)");
                startLadder(ctx);
            }
        } catch (Exception e) {
            LogStore.add(ctx, "Очередь: ошибка markPlayed: " + e.getClass().getSimpleName());
        }
    }

    // =====================================================================
    // ДОСЫЛКА ПРОПУЩЕННОГО (точка входа для AutoSyncWorker)
    // Сигнатуры и поведение совместимы со старой версией: если Bluetooth
    // включён и слот лесенки уже наступил — досылаем самую старую отметку.
    // Если выключен — показываем, что отметка живёт в лесенке, и запускаем
    // тикер. Один sendAlarmVibe за вызов.
    // =====================================================================
    public static void dispatchDue(Context ctx) {
        try {
            expireOld(ctx);
            long now = System.currentTimeMillis();
            JSONArray arr = read(ctx);

            int target = -1;
            long bestPlanned = Long.MAX_VALUE;
            int pendingCount = 0;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                if (!"PENDING".equals(o.optString("state"))) continue;
                pendingCount++;
                long p = o.optLong("plannedAt", 0);
                boolean slotReached = false;
                for (long s : LADDER_SEC) {
                    if (now - p >= s * 1000L) { slotReached = true; break; }
                }
                if (slotReached && p < bestPlanned) {
                    bestPlanned = p;
                    target = i;
                }
            }
            if (pendingCount == 0) return;
            if (target < 0) { startLadder(ctx); return; } // лесенка ещё не начиналась
            if (!btEnabled(ctx)) {
                LogStore.add(ctx, "Очередь: Bluetooth выключен — отметка в лесенке (попытки на 1/3/6/9 минуте)");
                startLadder(ctx);
                return;
            }
            JSONObject o = arr.getJSONObject(target);
            if (dispatchOne(ctx, o, o.optInt("attempts", 0) + 1, now)) {
                arr.put(target, o);
                write(ctx, arr);
                cancelReminder(ctx);
            } else {
                startLadder(ctx);
            }
        } catch (Exception e) {
            LogStore.add(ctx, "Очередь: ошибка досылки: " + e.getClass().getSimpleName());
        }
    }

    /** Одна попытка досылки: busy-проверка, журнал, отметка SENT, sendAlarmVibe.
     *  Возвращает true, если досылка состоялась. */
    private static boolean dispatchOne(Context ctx, JSONObject o, int attempts, long now) throws Exception {
        SyncEngine engine = SyncEngine.get(ctx);
        if (engine.isBusy()) {
            LogStore.add(ctx, "Очередь: синк идёт — досылка отложена до следующего тика");
            return false;
        }
        String mac = o.optString("mac");
        String kind = o.optString("kind");
        long plannedAt = o.optLong("plannedAt", 0);
        long lateSec = Math.max(0L, (now - plannedAt) / 1000L);
        LogStore.add(ctx, "Очередь: ДОСЫЛКА «" + kind + "» для " + mac
                + " — опоздание " + lateSec + " с, попытка " + attempts);
        o.put("state", "SENT");
        o.put("attempts", attempts);
        o.put("sentAt", now);
        engine.sendAlarmVibe(mac);
        return true;
    }

    // =====================================================================
    // ТИК ЛЕСЕНКИ
    // Раз в минуту: проверяем, какие слоты наступили; Bluetooth включён —
    // досылаем; выключен — сжигаем слот и пишем в журнал, когда следующая.
    // Возвращает true, если тикер нужно продолжить.
    // =====================================================================
    private static boolean ladderTick(Context ctx) {
        try {
            expireOld(ctx);
            long now = System.currentTimeMillis();
            JSONArray arr = read(ctx);
            SimpleDateFormat fmt = new SimpleDateFormat("HH:mm", Locale.getDefault());
            boolean changed = false;
            boolean dispatched = false;
            int inWindow = 0;      // отметок ещё живых в лесенке
            long nextSlotAt = 0;   // время следующей ближайшей попытки
            int nextSlotNo = 0;    // её номер
            int waitingCount = 0;

            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                if (!"PENDING".equals(o.optString("state"))) continue;
                long p = o.optLong("plannedAt", 0);
                long elapsed = now - p;
                int reached = 0;
                for (long s : LADDER_SEC) {
                    if (elapsed >= s * 1000L) reached++;
                }
                int attempts = o.optInt("attempts", 0);

                if (reached <= attempts) {
                    // новых слотов нет: либо ещё до первой попытки, либо все посчитаны
                    if (attempts < LADDER_SEC.length) {
                        inWindow++;
                        waitingCount++;
                        if (nextSlotAt == 0) {
                            nextSlotNo = attempts + 1;
                            nextSlotAt = p + LADDER_SEC[attempts] * 1000L;
                        }
                    }
                    continue;
                }

                for (int k = attempts; k < reached; k++) {
                    if (dispatched) break;
                    int n = k + 1;
                    if (btEnabled(ctx)) {
                        if (dispatchOne(ctx, o, n, now)) {
                            arr.put(i, o);
                            changed = true;
                            dispatched = true;
                            cancelReminder(ctx);
                        }
                        // включён, но синк идёт — слот не сжигаем, ждём тик
                        break;
                    } else {
                        o.put("attempts", n);
                        String tail = (n < LADDER_SEC.length)
                                ? ", следующая в " + fmt.format(new Date(p + LADDER_SEC[n] * 1000L))
                                : ", попыток больше нет";
                        LogStore.add(ctx, "Лесенка: попытка " + n + "/" + LADDER_SEC.length
                                + " — Bluetooth выключен" + tail);
                        changed = true;
                    }
                }

                if (dispatched) continue;
                int a2 = o.optInt("attempts", 0);
                if (a2 >= LADDER_SEC.length) {
                    // четыре попытки мимо — сгорание (страховка и основной путь)
                    o.put("state", "BURNED");
                    o.put("burnedAt", now);
                    LogStore.add(ctx, "Лесенка: все " + LADDER_SEC.length
                            + " попытки мимо, Bluetooth так и не включился — отметка до следующего синка");
                    changed = true;
                } else {
                    inWindow++;
                    waitingCount++;
                    if (nextSlotAt == 0) {
                        nextSlotNo = a2 + 1;
                        nextSlotAt = p + LADDER_SEC[a2] * 1000L;
                    }
                }
            }
            if (changed) write(ctx, arr);
            if (inWindow > 0) {
                String text;
                if (nextSlotAt > now) {
                    text = "Ожидает отметок: " + waitingCount + ". Включите Bluetooth — попытка "
                            + nextSlotNo + "/" + LADDER_SEC.length + " в "
                            + fmt.format(new Date(nextSlotAt));
                } else {
                    text = "Ожидает отметок: " + waitingCount + ". Включите Bluetooth — отметка ждёт";
                }
                postReminder(ctx, text);
            }
            return inWindow > 0;
        } catch (Exception e) {
            LogStore.add(ctx, "Очередь: ошибка тика лесенки: " + e.getClass().getSimpleName());
            return false;
        }
    }

    // =====================================================================
    // НАПОМИНАНИЕ: УВЕДОМЛЕНИЕ, ПОКА ОТМЕТКА ЖДЁТ BLUETOOTH
    // =====================================================================
    private static void postReminder(Context ctx, String text) {
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                if (ctx.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                        != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    return; // права нет — напоминание не мешаем, журнал остаётся
                }
            }
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationChannel ch = new NotificationChannel(NOTIF_CHANNEL,
                        "Отметки ждут Bluetooth", NotificationManager.IMPORTANCE_DEFAULT);
                nm.createNotificationChannel(ch);
            }
            Notification.Builder b = (Build.VERSION.SDK_INT >= 26)
                    ? new Notification.Builder(ctx, NOTIF_CHANNEL)
                    : new Notification.Builder(ctx);
            int icon = (int) ctx.getApplicationInfo().icon;
            Intent it = new Intent();
            it.setClassName(ctx, "org.openpowerwatch.sync.MainActivity");
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            b.setSmallIcon(icon)
             .setContentTitle("Отметка ждёт Bluetooth")
             .setContentText(text)
             .setStyle(new Notification.BigTextStyle().bigText(text))
             .setContentIntent(PendingIntent.getActivity(ctx, 0, it,
                     PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE))
             .setAutoCancel(true)
             .setOnlyAlertOnce(true);
            nm.notify(NOTIF_ID, b.build());
        } catch (Throwable ignored) {}
    }

    private static void cancelReminder(Context ctx) {
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(NOTIF_ID);
        } catch (Throwable ignored) {}
    }

    // =====================================================================
    // ГАШЕНИЕ ПРОСРОЧЕННЫХ И УБОРКА СТАРИКОВ
    // Вызывается из ladderTick и dispatchDue. Страховка: если лесенка не
    // доигралась (смерть процесса и т. п.), отметка старше 2 часов гасится.
    // =====================================================================
    public static void expireOld(Context ctx) {
        long now = System.currentTimeMillis();
        boolean changed = false;
        SimpleDateFormat fmt = new SimpleDateFormat("HH:mm", Locale.getDefault());
        try {
            JSONArray arr = read(ctx);
            JSONArray out = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                String state = o.optString("state", "PENDING");
                long plannedAt = o.optLong("plannedAt", 0);
                long addedAt = o.optLong("addedAt", now);

                if (now - addedAt > KEEP_MS) {
                    changed = true; // запись старше суток — просто удаляем
                    continue;
                }
                if ("PENDING".equals(state) && plannedAt < now - MAX_LATE_MS) {
                    o.put("state", "EXPIRED");
                    o.put("expiredAt", now);
                    LogStore.add(ctx, "Очередь: отметка " + o.optString("kind")
                            + " для " + o.optString("mac") + " на "
                            + fmt.format(new Date(plannedAt))
                            + " истекла — досылка отменена (опоздание больше "
                            + (MAX_LATE_MS / 60000L) + " мин)");
                    changed = true;
                }
                out.put(o);
            }
            if (changed) write(ctx, out);
        } catch (Exception e) {
            LogStore.add(ctx, "Очередь: ошибка expireOld: " + e.getClass().getSimpleName());
        }
    }

    // =====================================================================
    // СВОДКА ДЛЯ РЕВИЗОРА И ЖУРНАЛА
    // =====================================================================
    public static String describe(Context ctx) {
        try {
            JSONArray arr = read(ctx);
            int pending = 0, sent = 0, played = 0, expired = 0, burned = 0;
            String next = null;
            long nextPlanned = Long.MAX_VALUE;
            SimpleDateFormat fmt = new SimpleDateFormat("HH:mm", Locale.getDefault());
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                String state = o.optString("state", "PENDING");
                if ("PENDING".equals(state)) {
                    pending++;
                    long p = o.optLong("plannedAt", Long.MAX_VALUE);
                    if (p < nextPlanned) {
                        nextPlanned = p;
                        next = o.optString("kind") + " " + o.optString("mac")
                                + " на " + fmt.format(new Date(p));
                    }
                }
                else if ("SENT".equals(state)) sent++;
                else if ("PLAYED".equals(state)) played++;
                else if ("BURNED".equals(state)) burned++;
                else if ("EXPIRED".equals(state)) expired++;
            }
            if (arr.length() == 0) return "Очередь досылок пуста";
            return "Очередь досылок: ждут " + pending
                    + (next != null ? " (ближайшая: " + next + ")" : "")
                    + ", дослано " + sent + ", отыграло " + played
                    + ", сгорело " + burned + ", истекло " + expired;
        } catch (Exception e) {
            return "Очередь досылок: ошибка чтения";
        }
    }

    /** Полная очистка очереди (для отладки). */
    public static void clearAll(Context ctx) {
        try {
            sp(ctx).edit().remove(KEY_QUEUE).apply();
            cancelReminder(ctx);
            LogStore.add(ctx, "Очередь: очищена полностью");
        } catch (Exception ignored) {}
    }

    // =====================================================================
    // МИНУТНЫЙ ТИКЕР ЛЕСЕНКИ
    // Живёт в WorkManager: переживает смерть процесса, манифест трогать
    // не нужно. Каждый тик либо досылает, либо сжигает слот и ставит
    // следующий тик через минуту — пока в окне есть живые отметки.
    // =====================================================================
    public static class LadderWorker extends Worker {
        public LadderWorker(Context c, WorkerParameters p) {
            super(c, p);
        }

        @Override
        public Result doWork() {
            Context c = getApplicationContext();
            boolean again = ladderTick(c);
            if (again) {
                try {
                    OneTimeWorkRequest w = new OneTimeWorkRequest.Builder(LadderWorker.class)
                            .addTag(TAG_LADDER)
                            .setInitialDelay(60L, TimeUnit.SECONDS)
                            .build();
                    WorkManager.getInstance(c).enqueueUniqueWork(LADDER_WORK,
                            ExistingWorkPolicy.REPLACE, w);
                } catch (Throwable ignored) {}
            } else {
                cancelReminder(c);
            }
            return Result.success();
        }
    }
}
