/** «Длинная — три коротких — длинная». Вызывается и тестами, и реальным автосинком. */
public static void syncPattern(Context ctx) {
    Vibrator v = vibrator(ctx);
    if (v == null) {
        LogStore.add(ctx, "Вибро: вибратор недоступен");
        return;
    }
    v.vibrate(VibrationEffect.createWaveform(SYNC_PATTERN, -1));
    LogStore.add(ctx, "Вибро: паттерн запущен");
}

/** Ошибка: три коротких по 75 мс — оставляем как было, чтобы сигнал был отличим. */
public static void errorPattern(Context ctx) {
    Vibrator v = vibrator(ctx);
    if (v == null) {
        LogStore.add(ctx, "Вибро: вибратор недоступен (ошибка)");
        return;
    }
    long[] timings = {0, 75, 150, 75, 150, 75};
    v.vibrate(VibrationEffect.createWaveform(timings, -1));
    LogStore.add(ctx, "Вибро: паттерн ошибки запущен");
}
