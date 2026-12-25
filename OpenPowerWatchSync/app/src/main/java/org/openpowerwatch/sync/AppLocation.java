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

    // Запасной вариант — Егорьевск (если кэш пуст)
    public static final double DEFAULT_LAT = 55.369;
    public static final double DEFAULT_LON = 39.038;

    /** Точность, при которой свежий замер считается достаточным и отдаётся сразу. */
    private static final int GOOD_ACCURACY_M = 30;
    /** Сколько ждём свежую точку. */
    private static final long TIMEOUT_MS = 20000;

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
                .putLong(KEY_LAT, Double.doubleToLongBits(lat))
                .putLong(KEY_LON, Double.doubleToLongBits(lon))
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
if (best != null) {
    double dLat = getLatitude(), dLon = getLongitude();
    double dAcc = Math.abs(dLat - DEFAULT_LAT) + Math.abs(dLon - DEFAULT_LON);
    boolean savedIsDefault = dAcc < 0.000001;
    boolean bestIsBetter = best.getAccuracy() <= GOOD_ACCURACY_M || savedIsDefault;
    LogStore.add(ctx, "AppLocation: autoRefresh " + (bestIsBetter ? "обновил" : "пропустил (кэш грубее)")
            + " координаты: " + best.getLatitude() + ", " + best.getLongitude()
            + " (" + best.getProvider() + ", ±" + Math.round(best.getAccuracy()) + " м)");
    if (bestIsBetter) save(ctx, best.getLatitude(), best.getLongitude());
}
        } catch (Exception ignored) {
        }
    }

    /**
     * Колбэк запроса свежих координат.
     * note == null — свежий замер со спутников.
     * note != null и координаты не нулевые — отдался кэш или грубая точка, причина в note.
     * note != null и координаты нулевые — ничего не получили, причина в note.
     */
    public interface GpsCallback {
        void onResult(double lat, double lon, float accuracy, String note);
    }

    /** Запрашивает свежую GPS-точку. При успехе сохраняет координаты.
     *  Логика: слушаем GPS и сеть до 60 секунд; хорошую точность (до 30 м)
     *  отдаём сразу, грубую — копим и в конце отдаём лучшую. */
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
            final LocationManager lm =
                    (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
            if (lm == null) {
                cb.onResult(0, 0, 0, "Служба местоположения недоступна");
                return;
            }

            final Handler handler = new Handler(Looper.getMainLooper());
            final boolean[] done = { false };
            final Location[] best = { null };
            final LocationListener[] listenerBox = new LocationListener[1];

            // Останавливает прослушку и отдаёт результат (если точка есть)
            final Runnable finish = new Runnable() {
                @Override public void run() {
                    if (done[0]) return;
                    done[0] = true;
                    handler.removeCallbacksAndMessages(null);
                    try {
                        if (listenerBox[0] != null) lm.removeUpdates(listenerBox[0]);
                    } catch (Exception ignored) {}
                    Location b = best[0];
                    if (b != null) {
                        save(ctx, b.getLatitude(), b.getLongitude());
                        if (b.getAccuracy() <= GOOD_ACCURACY_M) {
                            cb.onResult(b.getLatitude(), b.getLongitude(),
                                    b.getAccuracy(), null);
                        } else {
                            cb.onResult(b.getLatitude(), b.getLongitude(),
                                    b.getAccuracy(),
                                    "точка получена, но грубая (сеть, не спутники)");
                        }
                    }
                }
            };

            final LocationListener listener = new LocationListener() {
                @Override public void onLocationChanged(Location loc) {
                    if (done[0] || loc == null) return;
                    if (best[0] == null || loc.getAccuracy() < best[0].getAccuracy()) {
                        best[0] = loc;
                    }
                    if (loc.getAccuracy() <= GOOD_ACCURACY_M) finish.run();
                }
                @Override public void onProviderDisabled(String p) {}
                @Override public void onProviderEnabled(String p) {}
                @SuppressWarnings("deprecation")
                @Override public void onStatusChanged(String p, int s, android.os.Bundle ex) {}
            };
            listenerBox[0] = listener;

            boolean any = false;
            try {
                if (fine && lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                    lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000, 1f,
                            listener, Looper.getMainLooper());
                    any = true;
                }
            } catch (Exception ignored) {
            }
            try {
                if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                    lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 1000, 1f,
                            listener, Looper.getMainLooper());
                    any = true;
                }
            } catch (Exception ignored) {
            }

            if (!any) {
                Location c = bestLastKnown(lm);
                if (c != null) {
                    save(ctx, c.getLatitude(), c.getLongitude());
                    cb.onResult(c.getLatitude(), c.getLongitude(), c.getAccuracy(),
                            "GPS и сеть выключены, отдана последняя известная точка");
                } else {
                    cb.onResult(0, 0, 0, "GPS и сеть выключены, кэша нет");
                }
                return;
            }

            handler.postDelayed(() -> {
                if (done[0]) return;
                if (best[0] != null) {
                    finish.run();
                    return;
                }
                done[0] = true;
                handler.removeCallbacksAndMessages(null);
                try {
                    if (listenerBox[0] != null) lm.removeUpdates(listenerBox[0]);
                } catch (Exception ignored) {}
                Location c = bestLastKnown(lm);
                if (c != null) {
                    save(ctx, c.getLatitude(), c.getLongitude());
                    cb.onResult(c.getLatitude(), c.getLongitude(), c.getAccuracy(),
                  "спутники не пойманы за " + (TIMEOUT_MS / 1000) + " с, отдан кэш (последняя известная точка)");
                } else {
                    cb.onResult(0, 0, 0, "За " + (TIMEOUT_MS / 1000) + " с координаты не получены — выйдите на открытое небо");

                }
            }, TIMEOUT_MS);
        } catch (Exception e) {
            cb.onResult(0, 0, 0, "Ошибка GPS: " + e.getMessage());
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
