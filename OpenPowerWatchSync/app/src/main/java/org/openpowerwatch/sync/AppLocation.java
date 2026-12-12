package org.openpowerwatch.sync;

import android.content.Context;
import android.location.Location;
import android.location.LocationManager;

/** Координаты для расчёта восхода/заката. Тихо берутся из кэша системы,
 *  без GPS-чипа и без диалогов. Обновление не чаще раза в 6 часов. */
public final class AppLocation {

    private static final long REFRESH_COOLDOWN_MS = 6 * 60 * 60 * 1000L;
    private static final long CACHE_TTL_MS = 24 * 60 * 60 * 1000L;

    private static volatile double lat = 55.38; // Егорьевск по умолчанию
    private static volatile double lon = 39.03;
    private static volatile long lastRefresh = -REFRESH_COOLDOWN_MS;

    private AppLocation() {}

    public static void autoRefresh(Context ctx) {
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - lastRefresh < REFRESH_COOLDOWN_MS) return;
        try {
            LocationManager lm = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
            if (lm == null) return;
            Location best = null;
            for (String p : lm.getProviders(true)) {
                Location l = lm.getLastKnownLocation(p);
                if (l != null && (best == null || l.getTime() > best.getTime())) best = l;
            }
            if (best != null && now - best.getTime() < CACHE_TTL_MS) {
                lat = best.getLatitude();
                lon = best.getLongitude();
                lastRefresh = now;
                LogStore.add(ctx, String.format(java.util.Locale.US,
                        "Координаты обновлены: %.4f, %.4f", lat, lon));
            } else {
                LogStore.add(ctx, "Координаты: свежий кэш недоступен, работаем по прежним");
            }
        } catch (SecurityException e) {
            // Разрешения нет — молча работаем по сохранённым/дефолтным координатам
        } catch (Exception ignored) {}
    }

    public static double getLatitude() { return lat; }
    public static double getLongitude() { return lon; }
}
