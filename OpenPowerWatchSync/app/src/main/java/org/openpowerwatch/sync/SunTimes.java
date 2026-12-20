package org.openpowerwatch.sync;

/**
 * Расчёт восхода и заката по полному алгоритму NOAA.
 * Координаты Егорьевска. Версия 3.
 *
 * Версия 2: учтены уравнение времени, эксцентриситет орбиты,
 * уравнение центра и нутация наклона оси. Ошибка вместо ±9...+11 минут
 * (декабрь) стала ±1-2 минуты круглый год.
 *
 * Версия 3: единая поправка отметки MARK_OFFSET_MS (+5 минут) для восхода
 * и заката — вместо прежней закатной компенсации +3 минуты. Будильник
 * срабатывает ПОСЛЕ реального события, чтобы вибрация не обгоняла солнце,
 * и оба события ведут себя одинаково. "Чистый" расчёт forDay() не тронут.
 */
public final class SunTimes {

    private static final double RAD = Math.PI / 180.0;
    private static double LAT = 55.369;
    private static double LON = 39.038;
    /** Поправка вибро-отметки: будильник ставится на 5 минут позже расчётного
     *  момента события. Реальный закат приходит на ~1-2 минуты позже расчёта
     *  (идеальный горизонт, уровень моря), плюс ColorOS иногда доставляет
     *  будильник на пару минут раньше — с поправкой +5 отметка в обоих случаях
     *  не обгоняет солнце. Заменяет прежнюю закатную компенсацию +3 минуты. */
    private static final long MARK_OFFSET_MS = 5 * 60 * 1000L;

    private static void refreshCoords() {
        LAT = AppLocation.getLatitude();
        LON = AppLocation.getLongitude();
    }
    /** Зенит для восхода/заката: 90° + рефракция 0.566° + радиус Солнца 0.267° */
    private static final double ZENITH = 90.833;

    /** Возвращает пару [восход, закат] в миллисекундах для суток,
        содержащих момент nowMs, либо null (не бывает для наших широт).
        Возвращает ЧИСТЫЕ расчётные моменты, без поправки отметки. */
    public static long[] forDay(long nowMs) {
        refreshCoords();
        int tz = java.util.TimeZone.getDefault().getOffset(nowMs);
        long localMidnight = (nowMs - tz) - ((nowMs - tz) % 86400000L);

        // Юлианская дата локального полудня
        double jd = (localMidnight + 43200000L) / 86400000.0 + 2440587.5;
        // Время в юлианских СТОЛЕТИЯХ от эпохи J2000 — это t для всех формул NOAA
        double t = (jd - 2451545.0) / 36525.0;

        // Геометрическая средняя долгота Солнца (градусы)
        double L0 = (280.46646 + t * (36000.76983 + t * 0.0003032)) % 360;
        // Средняя аномалия (радианы)
        double M = Math.toRadians((357.52911 + t * (35999.05029 - 0.0001537 * t)) % 360);
        // Эксцентриситет орбиты Земли
        double e = 0.016708634 - t * (0.000042037 + 0.0000001267 * t);
        // Уравнение центра
        double C = Math.sin(M) * (1.914602 - t * (0.004817 + 0.000014 * t))
                 + Math.sin(2 * M) * (0.019993 - 0.000101 * t)
                 + Math.sin(3 * M) * 0.000289;
        // Истинная и видимая долгота Солнца
        double trueLong = (L0 + C) % 360;
        double omega = 125.04 - 1934.136 * t;
        double lam = Math.toRadians(trueLong - 0.00569 - 0.00478 * Math.sin(Math.toRadians(omega)));
        // Наклон оси Земли (нутация учтена приблизительно)
        double eps = Math.toRadians(23.439291 - 0.0130042 * t);
        // Склонение Солнца
        double decl = Math.asin(Math.sin(eps) * Math.sin(lam));

        // Уравнение времени, минуты (NOAA)
        double y = Math.tan(eps / 2) * Math.tan(eps / 2);
        double L0r = Math.toRadians(L0);
        double eot = 4 * Math.toDegrees(
                y * Math.sin(2 * L0r)
                - 2 * e * Math.sin(M)
                + 4 * e * y * Math.sin(M) * Math.cos(2 * L0r)
                - 0.5 * y * y * Math.sin(4 * L0r)
                - 1.25 * e * e * Math.sin(2 * M));

        // Часовой угол для зенита 90.833°
        double cosH = (Math.cos(ZENITH * RAD) - Math.sin(LAT * RAD) * Math.sin(decl))
                    / (Math.cos(LAT * RAD) * Math.cos(decl));
        if (cosH > 1 || cosH < -1) return null;
        double H = Math.toDegrees(Math.acos(cosH));

        // Истинный солнечный полдень в миллисекундах эпохи
        long solarNoon = localMidnight + 43200000L
                - (long) (LON * 240000)
                - (long) (eot * 60000);

        return new long[]{ solarNoon - (long) (H * 4 * 60000),
                           solarNoon + (long) (H * 4 * 60000) };
    }

    /** Ближайший будущий восход после nowMs — со сдвигом отметки (+5 минут). */
    public static long nextSunrise(long nowMs) {
        for (int d = 0; d <= 1; d++) {
            long[] t2 = forDay(nowMs + d * 86400000L);
            if (t2 == null) continue;
            long s = t2[0] + MARK_OFFSET_MS;
            if (s > nowMs) return s;
        }
        return -1;
    }

    /** Ближайший будущий закат после nowMs — со сдвигом отметки (+5 минут). */
    public static long nextSunset(long nowMs) {
        for (int d = 0; d <= 1; d++) {
            long[] t2 = forDay(nowMs + d * 86400000L);
            if (t2 == null) continue;
            long s = t2[1] + MARK_OFFSET_MS;
            if (s > nowMs) return s;
        }
        return -1;
    }

    /** Ближайший будущий восход или закат после момента nowMs —
        со сдвигом отметки (+5 минут). */
    public static long nextEvent(long nowMs) {
        long best = -1;
        for (int d = 0; d <= 1; d++) {
            long[] t2 = forDay(nowMs + d * 86400000L);
            if (t2 == null) continue;
            long sunrise = t2[0] + MARK_OFFSET_MS;
            if (sunrise > nowMs && (best == -1 || sunrise < best)) best = sunrise;
            long sunset = t2[1] + MARK_OFFSET_MS;
            if (sunset > nowMs && (best == -1 || sunset < best)) best = sunset;
        }
        return best;
    }

    private SunTimes() {}
}
