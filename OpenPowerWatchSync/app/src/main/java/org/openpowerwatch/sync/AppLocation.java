package org.openpowerwatch.sync;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Хранит координаты для расчёта восхода/заката.
 * Координаты сохраняются в SharedPreferences, читаются статическими методами.
 */
public final class AppLocation {
    private static final String PREFS = "app_location";
    private static final String KEY_LAT = "lat";
    private static final String KEY_LON = "lon";

    /** Контекст приложения — задаётся один раз в MainActivity.onCreate. */
    private static Context appCtx;

    // Запасной вариант — центр Егорьевска (если кэш пуст)
    public static final double DEFAULT_LAT = 55.3825;
    public static final double DEFAULT_LON = 39.2342;

    /** Вызвать один раз при старте приложения. */
    public static void init(Context ctx) {
        appCtx = ctx.getApplicationContext();
    }

    private static SharedPreferences prefs() {
        if (appCtx == null) return null;
        return appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** Широта: сохранённая или запасная. */
    public static double getLatitude() {
        SharedPreferences p = prefs();
        if (p == null) return DEFAULT_LAT;
        return Double.longBitsToDouble(p.getLong(KEY_LAT, Double.doubleToLongBits(DEFAULT_LAT)));
    }

    /** Долгота: сохранённая или запасная. */
    public static double getLongitude() {
        SharedPreferences p = prefs();
        if (p == null) return DEFAULT_LON;
        return Double.longBitsToDouble(p.getLong(KEY_LON, Double.doubleToLongBits(DEFAULT_LON)));
    }

    /** Сохраняет координаты. */
    public static void save(Context ctx, double lat, double lon) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putLong(KEY_LAT, Double.doubleToRawLongBits(lat))
                .putLong(KEY_LON, Double.doubleToRawLongBits(lon))
                .apply();
    }

    /** Тихо обновляет координаты из кэша системы (без запроса разрешения). */
    public static void autoRefresh(Context ctx) {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 23
                    && ctx.checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION)
                        != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                return;
            }
            android.location.LocationManager lm =
                    (android.location.LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
            android.location.Location best = null;
            for (String provider : lm.getProviders(true)) {
                android.location.Location l = lm.getLastKnownLocation(provider);
                if (l != null && (best == null || l.getTime() > best.getTime())) best = l;
            }
            if (best != null) save(ctx, best.getLatitude(), best.getLongitude());
        } catch (Exception ignored) {
        }
    }

    private AppLocation() {}
}
