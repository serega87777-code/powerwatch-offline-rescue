package org.openpowerwatch.sync;

import android.content.Context;
import android.os.Build;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;

/** Паттерн вибрации: сердцебиение (два удара + пауза, 5 циклов ≈ 5 сек). */
public final class Vibro {

    private static final long[] SYNC_PATTERN = {
            0L, 100L, 200L, 100L, 600L,   // цикл 1
            100L, 200L, 100L, 600L,       // цикл 2
            100L, 200L, 100L, 600L,       // цикл 3
            100L, 200L, 100L, 600L,       // цикл 4
            100L, 200L, 100L, 600L        // цикл 5
    };

    private Vibro() {}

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

    /** «Сердцебиение» (два удара + пауза, 5 циклов ≈ 5 сек). */
    public static void syncPattern(Context ctx) {
        Vibrator v = vibrator(ctx);
        if (v == null) {
            LogStore.add(ctx, "Вибро: вибратор недоступен");
            return;
        }
        v.vibrate(VibrationEffect.createWaveform(SYNC_PATTERN, -1));
        LogStore.add(ctx, "Вибро: паттерн запущен");
    }

    /** Ошибка: три коротких по 75 мс — оставляем как было. */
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
