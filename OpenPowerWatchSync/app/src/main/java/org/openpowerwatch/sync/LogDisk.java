package org.openpowerwatch.sync;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileWriter;
import java.io.OutputStream;
import java.io.PrintWriter;

/** Журнал на диске (№455 + №455b): каждая запись LogStore дублируется в файл
 *  pw_log.txt во внутренней памяти приложения, а раз в 15 минут полный журнал
 *  зеркалируется в SAF-папку на флеш-карте ("Папка бэкапа").
 *
 *  Правила:
 *  - запись идёт в отдельном потоке-одиночке — UI не блокируется;
 *  - при достижении 512 КБ файл переезжает в pw_log.old.txt,
 *    а новый начинается с чистого листа — место не разрастается;
 *  - зеркало: ОДИН файл pw_log.txt в SAF-папке, ПЕРЕзапись (старик + текущий),
 *    не чаще одного раза в 15 минут; первая выкладка — сразу при старте;
 *  - любые ошибки глотаются: журнал не может уронить приложение;
 *  - метод path() отдаёт полный путь — пригодится для ревизора. */
public final class LogDisk {
    private static final long ROTATE_BYTES = 512 * 1024L;
    private static final long MIRROR_INTERVAL_MS = 15 * 60 * 1000L;
    private static final String MIRROR_NAME = "pw_log.txt";
    // Реконструкция: если ключи не совпадут с реальными, зеркало молча не
    // будет писать (внутренний журнал продолжит жить). Сверить с файлом настроек!
    private static final String PREFS_FILE = "pw_prefs";
    private static final String KEY_SAF_FOLDER = "saf_folder";

    private static volatile long lastMirror = 0L;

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
                mirrorIfNeeded(app);
            } catch (Throwable ignored) {}
        });
    }

    /** Зеркало №455b: полный журнал (старик + текущий) в SAF-папку.
     *  Не чаще раза в 15 минут; первая выкладка — при первой же записи. */
    private static void mirrorIfNeeded(Context app) {
        try {
            long now = System.currentTimeMillis();
            if (lastMirror != 0L && now - lastMirror < MIRROR_INTERVAL_MS) return;
            lastMirror = now;

            SharedPreferences prefs = app.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE);
            String saved = prefs.getString(KEY_SAF_FOLDER, null);
            if (saved == null || saved.isEmpty()) return;

            Uri treeUri = Uri.parse(saved);
            String treeDocId = DocumentsContract.getTreeDocumentId(treeUri);
            Uri folder = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocId);

            // Ищем уже существующее зеркало среди детей папки.
            Uri existing = null;
            Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(folder, treeDocId);
            Cursor cur = app.getContentResolver().query(children, null, null, null, null);
            if (cur != null) {
                while (cur.moveToNext()) {
                    int ci = cur.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME);
                    int di = cur.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID);
                    if (ci < 0 || di < 0) continue;
                    if (MIRROR_NAME.equals(cur.getString(ci))) {
                        existing = DocumentsContract.buildDocumentUriUsingTree(treeUri, cur.getString(di));
                        break;
                    }
                }
                cur.close();
            }

            OutputStream out;
            if (existing != null) {
                // ПЕРЕзапись существующего файла ("wt" = write truncate)
                out = app.getContentResolver().openOutputStream(existing, "wt");
            } else {
                // MIME текстового файла — строка "text/plain"
                // (константы MIME_TYPE_TEXT_PLAIN в SDK нет — урок №455b).
                Uri created = DocumentsContract.createDocument(
                        app.getContentResolver(), folder, "text/plain", MIRROR_NAME);
                if (created == null) return;
                out = app.getContentResolver().openOutputStream(created, "wt");
            }
            if (out == null) return;

            // Содержимое зеркала: шапка + старик (если есть) + текущий файл.
            out.write("--- Зеркало журнала Open PW Sync ---\n".getBytes("UTF-8"));
            File o = oldFile(app);
            if (o.exists()) out.write(readAll(o));
            File f = file(app);
            if (f.exists()) out.write(readAll(f));
            out.flush();
            out.close();
        } catch (Throwable ignored) {}
    }

    private static byte[] readAll(File f) throws Exception {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        FileInputStream in = new FileInputStream(f);
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        in.close();
        return bos.toByteArray();
    }
}
