пакет org.openpowerwatch.sync;

import android.content.Context;
import android.content.SharedPreferences;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Handler;
import android.os.Looper;

/**
 * Хранить координаты для расчёта восхода/заката.
 * Координаты выбора в SharedPreferences читаются статистическими методами.
 *
 * Логика обновления местоположения:
 * - сначала активируем спутники (GPS): если они показали точку с лучшим шагом —
 * берём её сразу и не ждём больше;
 * - если спутники молчат (помещение, неожиданное появление неба) — по требованию
 * отведенного времени берём точку с сотовых вышек и Wi-Fi (сеть):
 * она грубее, но доступнее;
 * - если вы не сдвинулись дальше MIN_MOVE_M от сохранённой точки —
 * координаты не трогаем: вы находитесь на прежнем месте, данные актуальны.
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

    /** Точность (м), при которой замер считается хорошим, и ожидание заканчивается сразу. */
    private static final int GOOD_ACCURACY_M = 30;
    /** Сколько ждём свежую точку (мс). */
    private static final long TIMEOUT_MS = 20000;
    /** Если новая точка ближе к этому расстоянию (м) к сохранённой — координаты не обновляются. */
    private static final int MIN_MOVE_M = 250;

    /** Вызов один раз при запуске приложения. */
    public static void init(Context ctx) {
        appCtx = ctx.getApplicationContext();
    }

    private static SharedPreferences prefs() {
        if (appCtx == null) return null;
        return appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** Сохранённые координаты оказались с запасными (кэш ещё пуст). */
    private static boolean isDefaultSaved() {
        двойной dLat = getLatitude(), dLon = getLongitude();
        return Math.abs(dLat - DEFAULT_LAT) + Math.abs(dLon - DEFAULT_LON) < 0.000001;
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

    /** Тихо обновляет координаты из кэш-системы (без запроса разрешения). */
    public static void autoRefresh(Context ctx) {
        try {
            если (android.os.Build.VERSION.SDK_INT >= 23
                    && ctx.checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION)
                        != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                return;
            }
            LocationManager lm =
                    (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
            if (lm == null) return;
            Location best = bestLastKnown(lm);
            if (best == null) return;

            boolean savedIsDefault = isDefaultSaved();
            float[] dist = new float[1];
            Location.distanceBetween(getLatitude(), getLongitude(),
                    best.getLatitude(), best.getLongitude(), dist);
            boolean movedEnough = savedIsDefault || dist[0] >= MIN_MOVE_M;
            логическое значение bestIsBetter = movedEnough
                    && (savedIsDefault || best.getAccuracy() <= GOOD_ACCURACY_M);
            LogStore.add(ctx, "AppLocation: autoRefresh "
                    + (bestIsBetter ? "обновил"
                        : (movedEnough ? "пропустил (кэш грубее)"
                            : "пропустил (сдвиг меньше" + MIN_MOVE_M + "м)"))
                    + " координаты: " + best.getLatitude() + ", " + best.getLongitude()
                    + " (" + best.getProvider() + ", ±" + Math.round(best.getAccuracy()) + " м)");
            if (bestIsBetter) save(ctx, best.getLatitude(), best.getLongitude());
        } catch (Exception ignored) {
        }
    }

    /**
     * Колбэк запроса новых координат.
     * note == null — свежий замер со спутника.
     * примечание != null и координаты не нулевые — отдан кэш, вышки или грубая точка, причина в примечании.
     * note != null и координаты нулевых — ничего не получено, причина в примечании.
     */
    публичный интерфейс GpsCallback {
        void onResult(double lat, double lon, float accuracy, String note);
    }

    /** Запрашивает свежую точку. При успехе сохраните координаты.
     * Логика: слушаем GPS и сеть до 20 секунд.
     * - хорошая точка (до 30 м) со спутником — берём сразу;
     * - хорошая точка от сети — тоже берём (бывает редко);
     * - спутники молчат — в конце отдаём лучшее из пойманного (сеть или кэш);
     * - если сдвиг от сохранённой точки меньше 250 м — координаты не менялись,
     * обновлять не нужно (данные и так актуальны). */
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

            // Останавливает прослушку и отдает результат (если точка есть)
            final Runnable finish = new Runnable() {
                @Override public void run() {
                    если (done[0]) return;
                    done[0] = true;
                    handler.removeCallbacksAndMessages(null);
                    try {
                        if (listenerBox[0] != null) lm.removeUpdates(listenerBox[0]);
                    } catch (Exception ignored) {}
                    Местоположение b = best[0];
                    если (b == null) вернуть;
                    boolean fromGps = LocationManager.GPS_PROVIDER.equals(b.getProvider());

                    // Проверка «а надо ли вообще обновлять»: не сдвинулись — не трогаем
                    если (!isDefaultSaved()) {
                        float[] dist = new float[1];
                        Location.distanceBetween(getLatitude(), getLongitude(),
                                b.getLatitude(), b.getLongitude(), dist);
                        if (dist[0] < MIN_MOVE_M) {
                            cb.onResult(getLatitude(), getLongitude(), b.getAccuracy(),
                                    "сдвиг всего" + Math.round(dist[0])
                                            + "м — вы на прежнем месте, координаты не менялись");
                            return;
                        }
                    }

                    save(ctx, b.getLatitude(), b.getLongitude());
                    если (fromGps) {
                        cb.onResult(b.getLatitude(), b.getLongitude(), b.getAccuracy(),
                                b.getAccuracy() <= GOOD_ACCURACY_M ? null
                                        : "точка со спутников, но грубая (±"
                                            + Math.round(b.getAccuracy()) + " м)");
                    } else {
                        cb.onResult(b.getLatitude(), b.getLongitude(), b.getAccuracy(),
                                "спутники не успели, взяли точку с вышек/сети (±"
                                        + Math.round(b.getAccuracy()) + " м)");
                    }
                }
            };

            final LocationListener listener = new LocationListener() {
                @Override public void onLocationChanged(Location loc) {
                    if (done[0] || loc == null) return;
                    boolean fromGps = LocationManager.GPS_PROVIDER.equals(loc.getProvider());
                    Местоположение cur = best[0];

                    if (fromGps && loc.getAccuracy() <= GOOD_ACCURACY_M) {
                        // Отличная спутниковая точка — дальше ждать нечего
                        best[0] = loc;
                        finish.run();
                        return;
                    }
                    if (cur == null) {
                        best[0] = loc;
                    } else {
                        boolean curGps = LocationManager.GPS_PROVIDER.equals(cur.getProvider());
                        // Спутниковая точка всегда ценнее сети при равной точности
                        if ((fromGps && !curGps) || loc.getAccuracy() < cur.getAccuracy()) {
                            best[0] = loc;
                        }
                    }
                    // Сетевая точка с лучшим достижением тоже достаточна (редко, но бывает)
                    if (!fromGps && loc.getAccuracy() <= GOOD_ACCURACY_M) finish.run();
                }
                @Override public void onProviderDisabled(String p) {}
                @Override public void onProviderEnabled(String p) {}
                @SuppressWarnings("deprecation")
                @Override public void onStatusChanged(String p, int s, android.os.Bundle ex) {}
            };
            listenerBox[0] = listener;

            логическое значение any = false;
            try {
                if (fine && lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                    lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000, 1f,
                            слушатель, Looper.getMainLooper());
                    any = true;
                }
            } catch (Exception ignored) {
            }
            try {
                если (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                    lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 1000, 1f,
                            слушатель, Looper.getMainLooper());
                    any = true;
                }
            } catch (Exception ignored) {
            }

            если (!any) {
                Location c = bestLastKnown(lm);
                если (c != null) {
                    save(ctx, c.getLatitude(), c.getLongitude());
                    cb.onResult(c.getLatitude(), c.getLongitude(), c.getAccuracy(),
                            «GPS и сеть выключены, отдана последняя известная точка»);
                } else {
                    cb.onResult(0, 0, 0, "GPS и сеть выключены, кэша нет");
                }
                return;
            }

            handler.postDelayed(() -> {
                если (done[0]) return;
                если (best[0] != null) {
                    finish.run();
                    return;
                }
                done[0] = true;
                handler.removeCallbacksAndMessages(null);
                try {
                    if (listenerBox[0] != null) lm.removeUpdates(listenerBox[0]);
                } catch (Exception ignored) {}
                Location c = bestLastKnown(lm);
                если (c != null) {
                    save(ctx, c.getLatitude(), c.getLongitude());
                    cb.onResult(c.getLatitude(), c.getLongitude(), c.getAccuracy(),
                            "спутники не пойманы за " + (TIMEOUT_MS / 1000)
                                    + "с, отдан кэш (последняя известная точка)");
                } else {
                    cb.onResult(0, 0, 0, "За " + (TIMEOUT_MS / 1000)
                            + "координаты не получены — выйдите на открытое небо");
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
        возвращать лучший результат;
    }

    private AppLocation() {}
}
