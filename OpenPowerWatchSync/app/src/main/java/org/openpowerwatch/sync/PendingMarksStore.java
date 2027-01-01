package org.openpowerwatch.sync;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.content.Context;
import android.content.SharedPreferences;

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

/** Очередь пропущенных вибро-отметок (ФИЧА 2: досылка), редакция сборки №454.
 *
 *  Как устроено:
 *  - Каждая отметка ставится в очередь в момент ПЛАНИРОВАНИЯ (add).
 *  - Если отметка отыграла штатным путём при ВКЛЮЧЁННОМ Bluetooth — markPlayed
 *    гасит её (PLAYED), досылка не дублирует.
 *  - Если Bluetooth был ВЫКЛЮЧЕН, телефонная вибрация считается только
 *    уведомлением, не отыгрышем: отметка остаётся в очереди и попадает
 *    на «лесенку досылки» — попытки на 1-й, 3-й, 6-й и 9-й минутах
 *    от события (LADDER_SEC). Тик лесенки раз в 60 секунд, воркер
 *    LadderWorker перезапускает сам себя, пока есть живые слоты.
 *  - Все четыре попытки мимо (или лесенка не доигралась, а последний слот
 *    прошёл больше минуты назад) — отметка сгорает (BURNED): «не вышло —
 *    до следующего синка точно получится». Хвостов очередь не копит.
 *  - При удачной попытке журнал пишет «ДОСЫЛКА ... опоздание N мин,
 *    попытка K» — дельта опоздания пишется в каждой строке (Шаг 2).
 *
 *  ВАЖНО: sendAlarmVibe не подтверждает доставку (нет колбэка, свои ретраи
 *  внутри, результат виден только в журнале). Одна попытка = один
 *  sendAlarmVibe, запись помечается SENT сразу после вызова. Осознанное
 *  упрощение, а не oversight.
 *
 *  Хранилище: JSONArray в SharedPreferences("settings"), ключ pending_marks. */
public final class PendingMarksStore {
    private PendingMarksStore() {}

    private static final String KEY_QUEUE = "pending_marks";
    private static final String WORK_TICK = "pending_ladder_tick";

    /** Лесенка досылки: попытки на 1-й, 3-й, 6-й и 9-й минутах от события. */
    public static final int[] LADDER_SEC = {60, 180, 360, 540};

    /** Минута допуска после последнего слота: не успела — отметка сгорает. */
    public static final long BURN_AFTER_MS = 60L * 1000;

    /** Сколько хранить записи любых состояний. */
    public static final long KEEP_MS = 24L * 60 * 60 * 1000;      // сутки

    /** Старые константы оставлены, чтобы не ломать компиляцию внешних вызовов. */
    @Deprecated public static final long GRACE_MS = 10L * 60 * 1000;
    @Deprecated public static final long MAX_LATE_MS = 2L * 60 * 60 * 1000;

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

    /** Bluetooth включён? Ошибка чтения считается «выключен» — безопаснее. */
    private static boolean btEnabled(Context ctx) {
        try {
            BluetoothManager bm =
                    (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
            BluetoothAdapter a = (bm == null) ? null : bm.getAdapter();
            return a != null && a.isEnabled();
        } catch (Throwable t) {
            return false;
        }
    }

    /** Сколько слотов лесенки уже прошло с момента события. */
    private static int slotsElapsed(long sinceMs) {
        int n = 0;
        for (int s : LADDER_SEC) {
            if (sinceMs >= s * 1000L) n++;
        }
        return n;
    }

    /** Следующий незакрытый слот (мс от события) или -1, если слоты кончились. */
    private static long nextSlotMs(long sinceMs) {
        for (int s : LADDER_SEC) {
            if (sinceMs < s * 1000L) return s * 1000L;
        }
        return -1;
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
            scheduleLadder(ctx);
        } catch (Exception e) {
            LogStore.add(ctx, "Очередь: ошибка добавления: " + e.getClass().getSimpleName());
        }
    }

    // =====================================================================
    // ОТМЕТКА О ТОМ, ЧТО ВИБРАЦИЯ ОЫГРАЛА ШТАТНО
    // Bluetooth включён — отметка ушла на часы штатно, гасим запись (PLAYED).
    // Bluetooth выключен — телефонная вибрация это УВЕДОМЛЕНИЕ, а не отыгрыш:
    // отметка остаётся в очереди и встанет на лесенку досылки.
    // =====================================================================
    public static void markPlayed(Context ctx, String mac, String kind) {
        if (mac == null || mac.trim().length() != 17) return;
        mac = mac.trim().toUpperCase(Locale.US);
        long now = System.currentTimeMillis();
        boolean played = false;
        boolean notifiedOnly = false;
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
                        played = true;
                    } else {
                        notifiedOnly = true;
                    }
                }
            }
            if (played) {
                write(ctx, arr);
                LogStore.add(ctx, "Очередь: отметка " + (kind == null ? "" : kind)
                        + " для " + mac + " отыграла штатно — досылка отменена");
            } else if (notifiedOnly) {
                write(ctx, arr); // состояние могло обновиться (attempts), сохраняем
                LogStore.add(ctx, "Очередь: телефон отыграл " + (kind == null ? "" : kind)
                        + " для " + mac + ", но Bluetooth выключен — для часов это "
                        + "уведомление, не отыгрыш. Отметка ждёт лесенку досылки");
                scheduleLadder(ctx);
            }
        } catch (Exception e) {
            LogStore.add(ctx, "Очередь: ошибка markPlayed: " + e.getClass().getSimpleName());
        }
    }

    // =====================================================================
    // ТОЧКА ВХОДА ДЛЯ ВОРКЕРА (сигнатуры не менялись — AutoSyncWorker трогать
    // не нужно). Сжигает просроченных, делает одну попытку лесенки,
    // перевзводит тик на следующую минуту.
    // =====================================================================
    public static void dispatchDue(Context ctx) {
        try {
            dispatchLadder(ctx);
            scheduleLadder(ctx);
        } catch (Exception e) {
            LogStore.add(ctx, "Очередь: ошибка досылки: " + e.getClass().getSimpleName());
        }
    }

    /** Один тик лесенки. Возвращает true, если в очереди остались живые отметки. */
    private static boolean dispatchLadder(Context ctx) {
        long now = System.currentTimeMillis();
        try {
            JSONArray arr = read(ctx);

            // --- Сгорание: последний слот прошёл больше минуты назад ---
            boolean changed = false;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                if (!"PENDING".equals(o.optString("state"))) continue;
                long p = o.optLong("plannedAt", 0);
                if (now - p > LADDER_SEC[LADDER_SEC.length - 1] * 1000L + BURN_AFTER_MS) {
                    o.put("state", "BURNED");
                    o.put("burnedAt", now);
                    arr.put(i, o);
                    changed = true;
                    LogStore.add(ctx, "Очередь: отметка " + o.optString("kind")
                            + " для " + o.optString("mac") + " — все "
                            + LADDER_SEC.length + " попыток мимо, Bluetooth так и не "
                            + "включился (сыграно попыток: " + o.optInt("attempts", 0)
                            + "). Отметка до следующего синка");
                }
            }
            if (changed) write(ctx, arr);

            // --- Одна попытка: самая старая отметка, у которой подошёл слот ---
            int target = -1;
            long bestPlanned = Long.MAX_VALUE;
            int targetSlots = 0;
            int pendingCount = 0;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                if (!"PENDING".equals(o.optString("state"))) continue;
                pendingCount++;
                long p = o.optLong("plannedAt", 0);
                int slots = slotsElapsed(now - p);
                if (slots > o.optInt("attempts", 0) && slots <= LADDER_SEC.length
                        && p < bestPlanned) {
                    bestPlanned = p;
                    targetSlots = slots;
                    target = i;
                }
            }

            boolean alive = pendingCount > 0;

            if (target >= 0) {
                JSONObject o = arr.getJSONObject(target);
                String mac = o.optString("mac");
                String kind = o.optString("kind");
                long lateSec = (now - bestPlanned) / 1000L;

                SyncEngine engine = SyncEngine.get(ctx);
                if (engine != null && engine.isBusy()) {
                    LogStore.add(ctx, "Очередь: синк идёт — попытка отложена до следующего тика");
                } else if (btEnabled(ctx)) {
                    int attempts = o.optInt("attempts", 0) + 1;
                    LogStore.add(ctx, "Очередь: ДОСЫЛКА «" + kind + "» для " + mac
                            + " — опоздание " + lateSec + " с, попытка " + attempts);
                    o.put("state", "SENT");
                    o.put("attempts", attempts);
                    o.put("sentAt", now);
                    arr.put(target, o);
                    write(ctx, arr);
                    engine.sendAlarmVibe(mac);
                } else {
                    int attempts = targetSlots;
                    o.put("attempts", attempts);
                    write(ctx, arr);
                    SimpleDateFormat fmt = new SimpleDateFormat("HH:mm", Locale.getDefault());
                    if (attempts < LADDER_SEC.length) {
                        long nextAt = bestPlanned + LADDER_SEC[attempts] * 1000L;
                        LogStore.add(ctx, "Очередь: попытка " + attempts + " мимо для "
                                + kind + " (" + mac + ") — Bluetooth выключен, следующая в "
                                + fmt.format(new Date(nextAt)));
                    } else {
                        // четвёртый слот потрачен впустую: ждём минуты допуска,
                        // на следующем тике отметка сгорит
                        LogStore.add(ctx, "Очередь: попытка " + attempts + " мимо для "
                                + kind + " (" + mac + ") — Bluetooth выключен. "
                                + "Лесенка кончилась: отметка снимется с очереди");
                    }
                }
            }
            return alive;
        } catch (Exception e) {
            LogStore.add(ctx, "Очередь: ошибка тика: " + e.getClass().getSimpleName());
            return false;
        }
    }

    // =====================================================================
    // ПЕРЕЗАПУСК ТИКА ЛЕСЕНКИ
    // Внешний вызов (add/markPlayed/dispatchDue): KEEP — если тик уже стоит
    // в очереди, не дублируем. Сам воркер перевзводит себя через REPLACE.
    // =====================================================================
    public static void scheduleLadder(Context ctx) {
        try {
            if (!hasPending(ctx)) return;
            WorkManager.getInstance(ctx).enqueueUniqueWork(WORK_TICK,
                    ExistingWorkPolicy.KEEP,
                    new OneTimeWorkRequest.Builder(LadderWorker.class)
                            .setInitialDelay(60, TimeUnit.SECONDS)
                            .build());
        } catch (Throwable t) {
            LogStore.add(ctx, "Очередь: тик не взведён: " + t.getClass().getSimpleName());
        }
    }

    private static boolean hasPending(Context ctx) {
        try {
            JSONArray arr = read(ctx);
            for (int i = 0; i < arr.length(); i++) {
                if ("PENDING".equals(arr.getJSONObject(i).optString("state"))) return true;
            }
        } catch (Exception ignored) {}
        return false;
    }

    /** Тик лесенки: раз в минуту, перезапускает сам себя, пока есть живые отметки. */
    public static class LadderWorker extends Worker {
        public LadderWorker(Context c, WorkerParameters p) { super(c, p); }

        @Override public Result doWork() {
            Context ctx = getApplicationContext();
            try {
                boolean more = dispatchLadder(ctx);
                if (more) {
                    WorkManager.getInstance(ctx).enqueueUniqueWork(WORK_TICK,
                            ExistingWorkPolicy.REPLACE,
                            new OneTimeWorkRequest.Builder(LadderWorker.class)
                                    .setInitialDelay(60, TimeUnit.SECONDS)
                                    .build());
                }
            } catch (Throwable t) {
                LogStore.add(ctx, "Очередь: тик лесенки упал: "
                        + t.getClass().getSimpleName());
            }
            return Result.success();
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
                else if ("EXPIRED".equals(state)) expired++;
                else if ("BURNED".equals(state)) burned++;
            }
            if (arr.length() == 0) return "Очередь досылок пуста";
            return "Очередь досылок: ждут " + pending
                    + (next != null ? " (ближайшая: " + next + ")" : "")
                    + ", отправлено " + sent + ", отыграло " + played
                    + ", сгорело " + burned + ", истекло " + expired;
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
