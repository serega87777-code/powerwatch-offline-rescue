package org.openpowerwatch.sync;

import android.content.Context;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import org.json.JSONObject;

public final class Weather {
    private Weather() {}

    private static final String KEY_LINE = "weather_line";

    public static String cached(Context ctx) {
        try {
            return ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
                    .getString(KEY_LINE, "");
        } catch (Exception e) { return ""; }
    }

    public static void refreshNow(Context ctx) {
        try {
            double lat = AppLocation.getLatitude();
            double lon = AppLocation.getLongitude();
            String url = "https://api.open-meteo.com/v1/forecast?latitude=" + lat
                    + "&longitude=" + lon + "&current=weather_code,precipitation"
                    + "&timezone=auto";
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(5000);
            c.setReadTimeout(5000);
            BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream()));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
            r.close();

            JSONObject cur = new JSONObject(sb.toString()).getJSONObject("current");
            double precip = cur.optDouble("precipitation", 0.0);
            int code = cur.optInt("weather_code", -1);
            String text = describe(code, precip);
            if (!text.isEmpty()) {
                ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
                        .edit().putString(KEY_LINE, text).apply();
            }
        } catch (Exception ignored) {
            // Игнорируем ошибки сети
        }
    }

    private static String describe(int code, double precip) {
        if (code >= 71 && code <= 77) return "Снег";
        if (code >= 85 && code <= 86) return "Снегопад";
        if (code >= 51 && code <= 57) return "Морось";
        if (code >= 61 && code <= 67) return "Дождь";
        if (code >= 80 && code <= 82) return "Ливень";
        if (code >= 95) return "Гроза";
        if (code == 45 || code == 48) return "Туман";
        if (precip > 0.1) return "Осадки";
        if (code == 0) return "Ясно";
        if (code >= 1 && code <= 3) return "Облачно";
        return "";
    }
    }
