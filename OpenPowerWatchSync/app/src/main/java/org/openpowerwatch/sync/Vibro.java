package org.openpowerwatch.sync;

import android.content.Context;
import android.os.Build;
import android.os.VibrationEffect;
import android.os.Vibrator;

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

    public static void syncPattern(Context ctx) {
        Vibrator vib = (Vibrator) ctx.getSystemService(Context.VIBRATOR_SERVICE);
        if (vib == null || !vib.hasVibrator()) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vib.vibrate(VibrationEffect.createWaveform(SYNC_PATTERN, -1));
        } else {
            vib.vibrate(SYNC_PATTERN, -1);
        }
    }
}
