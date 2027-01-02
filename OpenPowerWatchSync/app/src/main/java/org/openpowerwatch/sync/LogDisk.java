package org.openpowerwatch.sync;

import android.content.Context;

import java.io.File;
import java.io.FileWriter;
import java.io.PrintWriter;

/** Журнал на диске (№455): каждая запись LogStore дублируется в файл
 *  pw_log.txt во внутренней памяти приложения. Файл переживает свайп
 *  приложения и перезагрузку телефона, поэтому журнал больше не теряется.
 *
 *  Правила:
 *  - запись идёт в отдельном потоке-одиночке — UI не блокируется;
 *  - при достижении 512 КБ файл переезжает в pw_log.old.txt,
 *    а новый начинается с чистого листа — место не разрастается;
 *  - любые ошибки записи глотаются: журнал на диске не может уронить приложение;
 *  - метод path() отдаёт полный путь — пригодится для ревизора. */
public final class LogDisk {
    private static final long ROTATE_BYTES = 512 * 1024L;

    private LogDisk() {}

    private static final java.util.concurrent.ExecutorService WORKER =
            java.util.concurrent.Executors.newSingleThreadExecutor();

    private static File file(Context c) {
        return new File(c.getFilesDir(), "pw_log.txt");
    }

    private static File oldFile(Context c) {
        return new File(c.getFilesDir(), "pw_log.old.txt");
    }

    /** Полный путь к текущему файлу журнала — для ревизора и отладки. */
    public static String path(Context c) {
        try {
            return file(c).getAbsolutePath();
        } catch (Throwable t) {
            return "";
        }
    }

    /** Дописывает запись в конец файла. Вызов безопасен из любого потока. */
    public static void append(Context c, String message) {
        if (message == null) message = "";
        // Выпрямляем многострочные записи, как это делает LogStore.last24h:
        // журнал на диске остаётся построчным.
        final String line = message.replace("\r", "").replace("\n", " | ");
        final Context app = c.getApplicationContext();
        WORKER.execute(() -> {
            try {
                File f = file(app);
                // Ротация: доросли до 512 КБ — текущий файл становится .old,
                // начинаем заново.
                if (f.exists() && f.length() >= ROTATE_BYTES) {
                    File o = oldFile(app);
                    if (o.exists()) o.delete(); // старого "старика" перезаписываем
                    if (!f.renameTo(o)) f.delete();
                }
                PrintWriter pw = new PrintWriter(new FileWriter(file(app), true));
                String stamp = new java.text.SimpleDateFormat("dd.MM HH:mm:ss",
                        java.util.Locale.US).format(new java.util.Date());
                pw.println(stamp + "  " + line);
                pw.close();
            } catch (Throwable ignored) {}
        });
    }
}
