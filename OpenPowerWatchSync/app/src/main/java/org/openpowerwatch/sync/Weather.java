package org.openpowerwatch.sync;

import android.content.Context;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

/** Текущая погода и ближайший прогноз для живой сводки.
 *  Источник - Open-Meteo (без ключей и регистрации).
 *  Обновление - только из фонового тика (воркер); UI и publishSunLive читают кэш. */
public final class Weather {
    private Weather() {}

    private static final String KEY_LAT = "lat";
    private static final String KEY_LON = "lon";
    private static final String KEY_LINE = "weather_line";

    public static String cached(Context ctx) {
        try {
            return ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
                    .getString(KEY_LINE, "");
        } catch (Exception e) { return ""; }
    }

    public static void refreshNow(Context ctx) {
        android.content.SharedPreferences sp =
                ctx.getSharedPreferences("settings", Context.MODE_PRIVATE);
        double lat = Double.longBitsToDouble(sp.getLong(KEY_LAT, 0));
        double lon = Double.longBitsToDouble(sp.getLong(KEY_LON, 0));
        if (lat == 0.0 && lon == 0.0) return;
        LogStore.add(ctx, "Weather: запрос с координатами " + lat + ", " + lon);

        try {
            String url = "https://api.open-meteo.com/v1/forecast?latitude=" + lat
                    + "&longitude=" + lon
                    + "&current=weather_code,precipitation,temperature_2m"
                    + "&hourly=weather_code,precipitation"
                    + "&forecast_days=1"
                    + "&timezone=auto";

            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(5000);
            c.setReadTimeout(5000);
            BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream()));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
            r.close();

            JSONObject root = new JSONObject(sb.toString());
            JSONObject cur = root.getJSONObject("current");
            double precip = cur.optDouble("precipitation", 0.0);
            int code = cur.optInt("weather_code", -1);
            double temp = cur.optDouble("temperature_2m", Double.NaN);

            String nowText = describe(code, precip);
            String nowText = describe(code, precip);
if (nowText.isEmpty()) {
    LogStore.add(ctx, "Weather: код не распознан: code=" + code + " precip=" + precip);
    return;
}
            if (nowText.isEmpty()) return;

            String text = nowText;
            if (!Double.isNaN(temp)) {
                text = text + ", " + String.format(Locale.getDefault(), "%+.0f°", temp);
            }

            // Прогноз на ближайший час (следующий час в массиве hourly).
            try {
                JSONObject hourly = root.optJSONObject("hourly");
                if (hourly != null) {
                    JSONArray times = hourly.optJSONArray("time");
                    JSONArray codes = hourly.optJSONArray("weather_code");
                    JSONArray precs = hourly.optJSONArray("precipitation");
                    if (times != null && codes != null) {
                        // Находим текущий час: время в формате "2026-12-18T21:00".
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
                    }
                }
            } catch (Exception ignored) {}

            sp.edit().putString(KEY_LINE, text).apply();
LogStore.add(ctx, "Weather: СОХРАНЕНО в кэш: " + text);
        } catch (Exception e) {
  LogStore.add(ctx, "Weather: ОШИБКА: " + e.getClass().getSimpleName()
          + ": " + e.getMessage());
        }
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
