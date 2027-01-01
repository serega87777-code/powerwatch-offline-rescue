package org.openpowerwatch.sync;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Очередь пропущенных вибро-отметок (ФИЧА 2: досылка).
 *  Зачем: если телефон спал, Bluetooth был выключен или воркера убила система,
 *  запланированная отметка (закатная или погодная) не дошла до часов. Эта
 *  очередь помнит такие отметки и досылает их при ближайшем запуске воркера,
 *  пока не истечёт срок годности.
 *
 *  Как устроено:
 *  - Каждая отметка ставится в очередь в момент ПЛАНИРОВАНИЯ (add).
 *  - Когда отметка реально отыграла штатным путём — вызывается markPlayed,
 *    и запись уходит в состояние PLAYED (досылка не будет дублировать).
 *  - Если отметка просрочена (прошло больше GRACE_MS с планового времени,
 *    а PLAYED так и не появилось) — воркер вызывает dispatchDue: очередь
 *    проверяет SyncEngine.isBusy() и досылает самую старую отметку через
 *    sendAlarmVibe, помечая её SENT.
 *  - Отметки, опоздавшие больше чем на MAX_LATE_MS, гасятся (EXPIRED):
 *    досылка закатной вибрации спустя полдня не имеет смысла.
 *  - Все записи живут не дольше KEEP_MS, потом удаляются целиком.
 *
 *  ВАЖНО: sendAlarmVibe не подтверждает доставку (нет колбэка, свои ретраи
 *  внутри, результат виден только в журнале). По решению из бэклога v2
 *  ("одна попытка = один sendAlarmVibe") запись помечается SENT сразу после
 *  вызова. Это осознанное упрощение, а не oversight.
 *
 *  Хранилище: JSONArray в SharedPreferences("settings"), ключ pending_marks. */
public final class PendingMarksStore {
    private PendingMarksStore() {}

    private static final String KEY_QUEUE = "pending_marks";

    /** Сколько времени после планового момента отметка ещё досылается. */
    public static final long MAX_LATE_MS = 2L * 60 * 60 * 1000;   // 2 часа

    /** Дать штатному пути шанс отыграть отметку: раньше этого срока очередь молчит. */
    public static final long GRACE_MS = 10L * 60 * 1000;          // 10 минут

    /** Сколько хранить записи любых состояний. */
    public static final long KEEP_MS = 24L * 60 * 60 * 1000;      // сутки

    /** Виды отметок. */
    public static final String KIND_SUN = "sun";
    public static final String KIND_WEATHER = "weather";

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
        } catch (Exception e) {
            LogStore.add(ctx, "Очередь: ошибка добавления: " + e.getClass().getSimpleName());
        }
    }

    // =====================================================================
    // ОТМЕТКА О ТОМ, ЧТО ВИБРАЦИЯ ОЫГРАЛА ШТАТНО
    // Вызывается в том месте воркера/приёмника, где вибро-отметка реально
    // ушла на часы штатным путём (не через досылку). Гасит запись очереди,
    // чтобы досылка не продублировала уже сыгравшую вибрацию.
    // =====================================================================
    public static void markPlayed(Context ctx, String mac, String kind) {
        if (mac == null || mac.trim().length() != 17) return;
        mac = mac.trim().toUpperCase(Locale.US);
        long now = System.currentTimeMillis();
        boolean changed = false;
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
                    o.put("state", "PLAYED");
                    o.put("playedAt", now);
                    arr.put(i, o);
                    changed = true;
                }
            }
            if (changed) {
                write(ctx, arr);
                LogStore.add(ctx, "Очередь: отметка " + (kind == null ? "" : kind)
                        + " для " + mac + " отыграла штатно — досылка отменена");
            }
        } catch (Exception e) {
            LogStore.add(ctx, "Очередь: ошибка markPlayed: " + e.getClass().getSimpleName());
        }
    }

    // =====================================================================
    // ДОСЫЛКА ПРОПУЩЕННОГО
    // Вызывается воркером: в начале doWork (после проверки дубля запуска),
    // после завершения синка и в приёмнике загрузки телефона.
    // За один вызов досылается ОДНА отметка — самая старая. Остальные ждут
    // следующего тика, чтобы не строить очередь GATT-соединений.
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
                if (p <= now - GRACE_MS && now - p <= MAX_LATE_MS && p < bestPlanned) {
                    bestPlanned = p;
                    target = i;
                }
            }
            if (pendingCount == 0) return;
            if (target < 0) return; // есть PENDING, но все ещё в льготном окне — штатный путь не истёк

            SyncEngine engine = SyncEngine.get(ctx);
            if (engine.isBusy()) {
                LogStore.add(ctx, "Очередь: синк идёт — досылка отложена до следующего тика ("
                        + pendingCount + " в ожидании)");
                return;
            }

            JSONObject o = arr.getJSONObject(target);
            String mac = o.optString("mac");
            String kind = o.optString("kind");
            int attempts = o.optInt("attempts", 0) + 1;
            long lateMin = (now - bestPlanned) / 60000L;

            LogStore.add(ctx, "Очередь: ДОСЫЛКА «" + kind + "» для " + mac
                    + " — опоздание " + lateMin + " мин, попытка " + attempts);

            o.put("state", "SENT");
            o.put("attempts", attempts);
            o.put("sentAt", now);
            arr.put(target, o);
            write(ctx, arr);

            engine.sendAlarmVibe(mac);
        } catch (Exception e) {
            LogStore.add(ctx, "Очередь: ошибка досылки: " + e.getClass().getSimpleName());
        }
    }

    // =====================================================================
    // ГАШЕНИЕ ПРОСРОЧЕННЫХ И УБОРКА СТАРИКАОВ
    // Вызывается из dispatchDue, отдельно можно из любого тика.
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
            int pending = 0, sent = 0, played = 0, expired = 0;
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
                else if ("EXPIRED".equals(state)) expired++;
            }
            if (arr.length() == 0) return "Очередь досылок пуста";
            return "Очередь досылок: ждут " + pending
                    + (next != null ? " (ближайшая: " + next + ")" : "")
                    + ", отправлено " + sent + ", отыграло " + played
                    + ", истекло " + expired;
        } catch (Exception e) {
            return "Очередь досылок: ошибка чтения";
        }
    }

    /** Полная очистка очереди (для отладки). */
    public static void clearAll(Context ctx) {
        try {
            sp(ctx).edit().remove(KEY_QUEUE).apply();
            LogStore.add(ctx, "Очередь: очищена полностью");
        } catch (Exception ignored) {}
    }
}
