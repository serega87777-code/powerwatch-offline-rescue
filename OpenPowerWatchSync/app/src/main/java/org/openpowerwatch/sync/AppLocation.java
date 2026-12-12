package org.openpowerwatch.sync;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Хранит координаты для расчёта восхода/заката.
 * Использует SharedPreferences для сохранения между запусками.
 */
public final class AppLocation {
    private static final String PREFS = "app_location";
    private static final String KEY_LAT = "lat";
    private static final String KEY_LON = "lon";

    // Запасной вариант — центр Егорьевска (если кэш пуст)
    public static final double DEFAULT_LAT = 55.3825;
    public static final double DEFAULT_LON = 39.2342;

    /**
     * Возвращает массив [широта, долгота].
     * Если сохранённых данных нет — возвращает запасные координаты.
     */
    public static double get(Context ctx) {
        SharedPreferences p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return new double {
                Double.longBitsToDouble(p.getLong(KEY_LAT, Double.doubleToLongBits(DEFAULT_LAT))),
                Double.longBitsToDouble(p.getLong(KEY_LON, Double.doubleToLongBits(DEFAULT_LON)))
        };
    }

    /** Сохраняет координаты в кэш. */
    public static void save(Context ctx, double lat, double lon) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putLong(KEY_LAT, Double.doubleToRawLongBits(lat))
                .putLong(KEY_LON, Double.doubleToRawLongBits(lon))
                .apply();
    }

    /**
     * Пытается обновить координаты из кэша системы (без запроса разрешения).
     * Вызывается при старте приложения.
     */
    public static void autoRefresh(Context ctx) {
        try {
            // Если разрешения нет, просто ничего не делаем (работаем на старых координатах)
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
                if (l != null && (best == null || l.getTime() > best.getTime())) {
                    best = l;
                }
            }
            if (best != null) {
                save(ctx, best.getLatitude(), best.getLongitude());
            }
        } catch (Exception ignored) {
            // Игнорируем ошибки, чтобы приложение не падало
        }
    }
}
