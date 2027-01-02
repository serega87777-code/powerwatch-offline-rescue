package org.openpowerwatch.sync;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** Постоянный журнал: записи с меткой времени живут 24 часа и затем удаляются.
 *  При достижении 300 записей журнал сбрасывается в файл на SD (SAF)
 *  и из памяти остаются только последние 20 записей.
 *  При экспорте каждая запись выпрямляется в одну строку, поэтому
 *  файл журнала занимает не больше ~300 строк и целиком помещается
 *  во вложение чата.
 *
 *  Сборка №455: каждая запись дополнительно уходит на диск (LogDisk)
 *  — файл pw_log.txt на внутренней памяти, переживает свайп приложения
 *  и перезагрузку. Правка минимимальная: одна строка в add(). */
public final class LogStore {
    private static final long RETENTION_MS = 24L * 60 * 60 * 1000;
    private static final int PART_SIZE = 300;
    private static final int KEEP_AFTER_PART = 20;

    private LogStore() {}

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("log", Context.MODE_PRIVATE);
    }

    /** Добавляет запись в журнал и чистит записи старше 24 часов. */
    public static void add(Context c, String message) {
        try {
            // НОВОЕ (№455): дубль каждой записи на диск — до ротации,
            // чтобы на pw_log.txt попадало вообще всё, включая записи,
            // которые потом уезжают в SD-часть или вычищаются по сроку.
            LogDisk.append(c, message == null ? "" : message);
            JSONArray arr = new JSONArray(prefs(c).getString("entries", "[]"));
            long now = System.currentTimeMillis();
            JSONObject e = new JSONObject();
            e.put("t", now);
            e.put("m", message == null ? "" : message);
            arr.put(e);
            JSONArray fresh = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null && now - o.optLong("t", 0) <= RETENTION_MS) fresh.put(o);
            }

            // Ротация: при достижении PART_SIZE сбрасываем журнал в файл на SD.
            if (fresh.length() >= PART_SIZE) {
                if (Backup.saveLogPart(c, fresh)) {
                    JSONArray kept = new JSONArray();
                    int from = Math.max(0, fresh.length() - KEEP_AFTER_PART);
                    for (int i = from; i < fresh.length(); i++) {
                        kept.put(fresh.optJSONObject(i));
                    }
                    fresh = kept;
                }
            }

            prefs(c).edit().putString("entries", fresh.toString()).apply();
        } catch (Exception ignored) {}
    }

    /** Возвращает записи за последние 24 часа, свежие сверху.
     *  Многострочные записи (например, стектрейсы) выпрямляются в одну строку,
     *  чтобы файл журнала был компактным и целиком уходил во вложение. */
    public static List<String> last24h(Context c) {
        List<String> out = new ArrayList<>();
        try {
            JSONArray arr = new JSONArray(prefs(c).getString("entries", "[]"));
            long now = System.currentTimeMillis();
            SimpleDateFormat fmt = new SimpleDateFormat("dd.MM HH:mm", Locale.getDefault());
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                long t = o.optLong("t", 0);
                if (now - t > RETENTION_MS) continue;
                String msg = o.optString("m", "").replace("\r", "").replace("\n", " | ");
                out.add(fmt.format(new Date(t)) + "  " + msg);
            }
        } catch (Exception ignored) {}
        Collections.reverse(out);
        return out;
    }
}
