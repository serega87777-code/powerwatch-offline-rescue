package org.openpowerwatch.sync;

import android.content.Context;
import android.os.Build;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;

/** Единый паттерн вибрации автосинка: длинная — три коротких — длинная. */
public final class Vibro {

    private static final long LONG_MS = 1200;  // длинный сигнал
    private static final long SHORT_MS = 150;  // короткий сигнал
    private static final long GAP_MS = 200;    // пауза между сигналами

    // createWaveform: чётные индексы — вибрация (0 = сразу старт), нечётные — паузы
    private static final long[] SYNC_PATTERN = {
            0L, LONG_MS, GAP_MS,        // длинная
            SHORT_MS, GAP_MS,           // короткая 1
            SHORT_MS, GAP_MS,           // короткая 2
            SHORT_MS, GAP_MS,           // короткая 3
            LONG_MS                     // финальная длинная
    };

    private Vibro() {}

    /** Вибратор: на Android 12+ — через VibratorManager, как в остальном проекте. */
    private static Vibrator vibrator(Context ctx) {
        Vibrator v;
        if (Build.VERSION.SDK_INT >= 31) {
            VibratorManager vm = (VibratorManager) ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
            if (vm == null) return null;
            v = vm.getDefaultVibrator();
        } else {
            v = (Vibrator) ctx.getSystemService(Context.VIBRATOR_SERVICE);
        }
        return (v != null && v.hasVibrator()) ? v : null;
    }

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
}
