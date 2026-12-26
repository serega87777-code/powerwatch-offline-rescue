package org.openpowerwatch.sync;

import android.content.Context;
import android.util.Log;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import org.json.JSONArray;
import org.json.JSONObject;

/** Текущая погода и ближайший прогноз для живой сводки.
 *  Источник - Open-Meteo (без ключей и регистрации).
 *  Обновление - только из фонового тика (воркер); UI и publishSunLive читают кэш.
 *
 *  БОНУС: просмотр почасового прогноза. Если в ближайшие 2 часа обещают
 *  дождь, снег или грозу (и сейчас осадков нет) - время начала осадков
 *  сохраняется в настройках ("weather_vibe_at"). Воркер (AutoSyncWorker)
 *  ставит на этот момент точный будильник, и часы отыгрывают VIBE x15. */
public final class Weather {
    private Weather() {}

    private static final String KEY_LINE = "weather_line";
    private static final String KEY_VIBE_AT = "weather_vibe_at";
    private static final String TAG = "PW_WEATHER";
    private static long lastFetch = 0;

    /** Миллисекунды обещанного начала осадков (0 - осадков не обещано). */
    public static long scheduledVibeAt(Context ctx) {
        try {
            return ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
                    .getLong(KEY_VIBE_AT, 0L);
        } catch (Exception e) {
            return 0L;
        }
    }

    /** Снимает запланированную вибрацию (после отыгрыша или отмены). */
    public static void clearScheduledVibe(Context ctx) {
        try {
            ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
                    .edit().remove(KEY_VIBE_AT).apply();
        } catch (Exception ignored) {}
    }

    public static String cached(Context ctx) {
        try {
            return ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
                    .getString(KEY_LINE, "");
        } catch (Exception e) {
            Log.e(TAG, "Ошибка чтения кэша погоды", e);
            return "";
        }
    }

    public static void refreshNow(Context ctx) {
        android.content.SharedPreferences sp =
                ctx.getSharedPreferences("settings", Context.MODE_PRIVATE);

        // Координаты берём из AppLocation (GPS/кэш, Егорьевск), а не из settings.
        double lat = AppLocation.getLatitude();
        double lon = AppLocation.getLongitude();

        Log.d(TAG, "Координаты для запроса: lat=" + lat + ", lon=" + lon);
        if (lat == 0.0 && lon == 0.0) {
            Log.e(TAG, "Координаты нулевые — запрос погоды не будет выполнен!");
            return;
        }
        if (System.currentTimeMillis() - lastFetch < 15 * 60 * 1000L) return;
        LogStore.add(ctx, "Weather: запрос с координатами " + lat + ", " + lon);

        try {
            String url = "https://api.open-meteo.com/v1/forecast?latitude=" + lat
                    + "&longitude=" + lon
                    + "&current=weather_code,precipitation,temperature_2m"
                    + "&hourly=weather_code,precipitation"
                    + "&forecast_days=1"
                    + "&timezone=auto";

            Log.d(TAG, "Запрос к API: " + url);

            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(5000);
            c.setReadTimeout(5000);
            BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream()));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
            r.close();

            String response = sb.toString();
            Log.d(TAG, "Ответ от API (первые 200 символов): " + response.substring(0, Math.min(200, response.length())));

            JSONObject root = new JSONObject(response);
            JSONObject cur = root.optJSONObject("current");
            if (cur == null) {
                LogStore.add(ctx, "Weather: в ответе нет current");
                Log.e(TAG, "В ответе API нет объекта current");
                return;
            }
            double precip = cur.optDouble("precipitation", 0.0);
            int code = cur.optInt("weather_code", -1);
            double temp = cur.optDouble("temperature_2m", Double.NaN);

            Log.d(TAG, "Получено: code=" + code + ", precip=" + precip + ", temp=" + temp);

            String nowText = describe(code, precip);
            if (nowText.isEmpty()) {
                LogStore.add(ctx, "Weather: код не распознан: code=" + code + " precip=" + precip);
                Log.e(TAG, "Не удалось описать погоду: code=" + code + ", precip=" + precip);
                return;
            }

            boolean nowWet = isPrecip(code, precip);

            String text = nowText;
            if (!Double.isNaN(temp)) {
                text = text + ", " + String.format(Locale.getDefault(), "%+.0f°", temp);
            }

            // Прогноз на ближайший час + поиск обещанного дождя/снега
            try {
                JSONObject hourly = root.optJSONObject("hourly");
                if (hourly != null) {
                    JSONArray times = hourly.optJSONArray("time");
                    JSONArray codes = hourly.optJSONArray("weather_code");
                    JSONArray precs = hourly.optJSONArray("precipitation");
                    if (times != null && codes != null) {
                        String nowIso = cur.optString("time", "");
                        int idx = 0;
                        for (int i = 0; i < times.length(); i++) {
                            if (times.optString(i, "").equals(nowIso)) { idx = i; break; }
                        }
                        int next = idx + 1;
                        if (next < codes.length()) {
                            int nCode = codes.optInt(next, -1);
                            double nPrecip = precs != null ? precs.optDouble(next, 0.0) : 0.0;
                            String nextText = describe(nCode, nPrecip);
                            if (!nextText.isEmpty() && !nextText.equals(nowText)) {
                                text = text + " · через час " + nextText.toLowerCase(Locale.getDefault());
                            }
                        }

                        // Планирование вибро-отметки на начало осадков.
                        // Смотрим ближайшие 2 часа вперёд. Если осадки уже идут
                        // сейчас - ничего не планируем (пользователь и так видит).
                        if (!nowWet) {
                            long vibeAt = 0L;
                            String vibeKind = null;
                            for (int i = idx; i < codes.length() && i <= idx + 2; i++) {
                                int hCode = codes.optInt(i, -1);
                                double hPrecip = precs != null ? precs.optDouble(i, 0.0) : 0.0;
                                if (isPrecip(hCode, hPrecip)) {
                                    long t = parseIsoTime(times.optString(i, ""));
                                    if (t > System.currentTimeMillis()) {
                                        vibeAt = t;
                                        vibeKind = describe(hCode, hPrecip);
                                    }
                                    break; // только ПЕРВОЕ наступление осадков
                                }
                            }
                            if (vibeAt > 0L) {
                                if (sp.getLong(KEY_VIBE_AT, 0L) != vibeAt) {
                                    sp.edit().putLong(KEY_VIBE_AT, vibeAt).apply();
                                    SimpleDateFormat fmt = new SimpleDateFormat("HH:mm", Locale.getDefault());
                                    LogStore.add(ctx, "Weather: осадки (" + vibeKind
                                            + ") обещаны в " + fmt.format(new Date(vibeAt))
                                            + " — вибро-отметка часов запланирована");
                                }
                            } else {
                                if (sp.contains(KEY_VIBE_AT)) {
                                    sp.edit().remove(KEY_VIBE_AT).apply();
                                    LogStore.add(ctx, "Weather: осадки из прогноза ушли — вибро-отметка отменена");
                                }
                            }
                        } else {
                            if (sp.contains(KEY_VIBE_AT)) {
                                sp.edit().remove(KEY_VIBE_AT).apply();
                            }
                        }
                    }
                }
            } catch (Exception ignored) {}

            sp.edit().putString(KEY_LINE, text).apply();
            LogStore.add(ctx, "Weather: СОХРАНЕНО в кэш: " + text);
            Log.d(TAG, "ИТОГОВЫЙ ТЕКСТ ПОГОДЫ: " + text);
            lastFetch = System.currentTimeMillis();
        } catch (Exception e) {
            LogStore.add(ctx, "Weather: ОШИБКА: " + e.getClass().getSimpleName()
                    + ": " + e.getMessage());
            Log.e(TAG, "Ошибка при запросе погоды", e);
        }
    }

    /** Разбор времени Open-Meteo "2026-12-26T15:00" (локальное время). */
    private static long parseIsoTime(String iso) {
        try {
            SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm", Locale.US);
            fmt.setTimeZone(TimeZone.getDefault());
            Date d = fmt.parse(iso);
            return d == null ? 0L : d.getTime();
        } catch (Exception e) {
            return 0L;
        }
    }

    /** Идут ли в этот час осадки (дождь/снег/гроза) по коду или величине. */
    private static boolean isPrecip(int code, double precip) {
        if (precip > 0.1) return true;
        return (code >= 51 && code <= 67) || (code >= 71 && code <= 86) || code >= 95;
    }

    private static String describe(int code, double precip) {
        if (code >= 71 && code <= 77) return "Снег";
        if (code >= 85 && code <= 86) return "Снег";
        if (code >= 51 && code <= 57) return "Дождь";
        if (code >= 61 && code <= 67) return "Дождь";
        if (code >= 80 && code <= 82) return "Дождь";
        if (code >= 95) return "Гроза";
        if (code == 45 || code == 48) return "Туман";
        if (precip > 0.1) return "Осадки";
        if (code == 0) return "Ясно";
        if (code >= 1 && code <= 3) return "Облачно";
        return "";
    }
}
