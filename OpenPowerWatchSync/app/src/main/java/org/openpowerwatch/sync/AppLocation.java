package org.openpowerwatch.sync;

import android.content.Context;
import android.content.SharedPreferences;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Handler;
import android.os.Looper;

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
            LocationManager lm =
                    (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
            if (lm == null) return;
            Location best = bestLastKnown(lm);
            if (best != null) save(ctx, best.getLatitude(), best.getLongitude());
        } catch (Exception ignored) {
        }
    }

    /** Колбэк для запроса свежих координат.
     *  Если error != null и lat == 0 — произошла ошибка (текст в error).
     *  Если error != null, но координаты есть — отдана устаревшая точка. */
    public interface GpsCallback {
        void onResult(double lat, double lon, float accuracy, String error);
    }

    /** Запрашивает свежую GPS-точку. При успехе сохраняет координаты и
     *  вызывает onResult(широта, долгота, точность в метрах, null).
     *  Таймаут — 20 секунд, потом отдаётся последняя известная точка. */
    public static void requestCurrent(Context ctx, final GpsCallback cb) {
        try {
            boolean fine = android.os.Build.VERSION.SDK_INT < 23
                    || ctx.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)
                        == android.content.pm.PackageManager.PERMISSION_GRANTED;
            boolean coarse = android.os.Build.VERSION.SDK_INT < 23
                    || ctx.checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION)
                        == android.content.pm.PackageManager.PERMISSION_GRANTED;
            if (!fine && !coarse) {
                cb.onResult(0, 0, 0, "Нет разрешения на местоположение");
                return;
            }
            LocationManager lm = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
            if (lm == null) {
                cb.onResult(0, 0, 0, "Служба местоположения недоступна");
                return;
            }

            final Handler handler = new Handler(Looper.getMainLooper());
            final boolean[] done = { false };

            final LocationListener listener = new LocationListener() {
                @Override public void onLocationChanged(Location loc) {
                    if (done[0] || loc == null) return;
                    done[0] = true;
                    handler.removeCallbacksAndMessages(null);
                    stopUpdates(lm, this);
                    save(ctx, loc.getLatitude(), loc.getLongitude());
                    cb.onResult(loc.getLatitude(), loc.getLongitude(), loc.getAccuracy(), null);
                }
                @Override public void onProviderDisabled(String p) {}
                @Override public void onProviderEnabled(String p) {}
                @SuppressWarnings("deprecation")
                @Override public void onStatusChanged(String p, int s, android.os.Bundle ex) {}
            };

            boolean any = false;
            if (fine && lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 0, 0,
                        listener, Looper.getMainLooper());
                any = true;
            }
            try {
                if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                    lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 0, 0,
                            listener, Looper.getMainLooper());
                    any = true;
                }
            } catch (Exception ignored) {
            }

            if (!any) {
                Location best = bestLastKnown(lm);
                if (best != null) {
                    save(ctx, best.getLatitude(), best.getLongitude());
                    cb.onResult(best.getLatitude(), best.getLongitude(),
                            best.getAccuracy(), "GPS выключен, отдана последняя известная точка");
                } else {
                    cb.onResult(0, 0, 0, "GPS и сеть выключены, кэша нет");
                }
                return;
            }

            handler.postDelayed(() -> {
                if (done[0]) return;
                done[0] = true;
                stopUpdates(lm, listener);
                Location best = bestLastKnown(lm);
                if (best != null) {
                    save(ctx, best.getLatitude(), best.getLongitude());
                    cb.onResult(best.getLatitude(), best.getLongitude(),
                            best.getAccuracy(), "Свежей точки нет за 20 с, отдан кэш");
                } else {
                    cb.onResult(0, 0, 0, "За 20 с координаты не получены — выйдите на открытое небо");
                }
            }, 20000);
        } catch (Exception e) {
            cb.onResult(0, 0, 0, "Ошибка GPS: " + e.getMessage());
        }
    }

    private static void stopUpdates(LocationManager lm, LocationListener l) {
        try {
            for (String pr : lm.getAllProviders()) lm.removeUpdates(l);
        } catch (Exception ignored) {
        }
    }

    private static Location bestLastKnown(LocationManager lm) {
        Location best = null;
        for (String provider : lm.getProviders(true)) {
            Location l = lm.getLastKnownLocation(provider);
            if (l != null && (best == null || l.getTime() > best.getTime())) best = l;
        }
        return best;
    }

    private AppLocation() {}
                                          }
