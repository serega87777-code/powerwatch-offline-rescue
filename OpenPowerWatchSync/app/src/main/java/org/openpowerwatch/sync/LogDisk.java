package org.openpowerwatch.sync;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileWriter;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintWriter;

/** Журнал на диске (№455, v2 — коммит №455b): каждая запись LogStore
 *  дублируется в файл pw_log.txt во внутренней памяти приложения,
 *  плюс периодически выкладывается ЗЕРКАЛО журнала в SAF-папку
 *  («Папка бэкапа» на флеш-карте).
 *
 *  Правила:
 *  - запись идёт в отдельном потоке-одиночке — UI не блокируется;
 *  - при достижении 512 КБ внутренний файл переезжает в pw_log.old.txt,
 *    а новый начинается с чистого листа — место не разрастается;
 *  - зеркало в SAF-папке — ОДИН файл pw_log.txt, перезаписывается раз
 *    в 15 минут (ничего не плодит), в него клеится старик + текущий,
 *    т.е. зеркало всегда содержит полный журнал;
 *  - первая выкладка зеркала происходит сразу после первого запуска —
 *    ждать 15 минут не надо;
 *  - любые ошибки записи глотаются: журнал на диске не может уронить
 *    приложение; нет SAF-папки — живёт только внутренний журнал;
 *  - метод path() отдаёт полный путь — пригодится для ревизора. */
public final class LogDisk {
    private static final long ROTATE_BYTES = 512 * 1024L;
    private static final long MIRROR_INTERVAL_MS = 15 * 60 * 1000L;

    // === НАСТРОЙКА SAF-ЗЕРКАЛА (проверить при встройке!) ===
    // Имя файла настроек и ключ, в котором хранится дерево SAF-папки
    // («Папка бэкапа»). В бэклоге фигурирует ключ "saf_folder" —
    // если в реальном коде файл настроек или ключ другие, поправить
    // эти две константы. Ошибка ключа не роняет приложение: зеркало
    // просто молча не пишется.
    private static final String PREFS_FILE = "pw_prefs";
    private static final String KEY_SAF_FOLDER = "saf_folder";
    private static final String MIRROR_NAME = "pw_log.txt";
    // ========================================================

    private LogDisk() {}

    private static final java.util.concurrent.ExecutorService WORKER =
            java.util.concurrent.Executors.newSingleThreadExecutor();

    private static volatile long lastMirror = 0L;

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
            // Зеркало в SAF-папку: не чаще раза в 15 минут, первая — сразу.
            scheduleMirror(app);
        });
    }

    // ===================== ЗЕРКАЛО В SAF-ПАПКУ =====================

    private static void scheduleMirror(Context app) {
        long now = System.currentTimeMillis();
        if (lastMirror != 0L && now - lastMirror < MIRROR_INTERVAL_MS) return;
        lastMirror = now;
        WORKER.execute(() -> mirror(app));
    }

    private static Uri treeUri(Context c) {
        try {
            android.content.SharedPreferences sp =
                    c.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE);
            String s = sp.getString(KEY_SAF_FOLDER, null);
            if (s == null || s.length() == 0) return null;
            return Uri.parse(s);
        } catch (Throwable t) {
            return null;
        }
    }

    /** Находит файл pw_log.txt в дереве SAF или создаёт его.
     *  Работает через DocumentsContract — без лишних зависимостей. */
    private static Uri findOrCreate(ContentResolver r, Uri tree, String name) {
        try {
            Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
                    tree, DocumentsContract.getTreeDocumentId(tree));
            Cursor cur = null;
            try {
                cur = r.query(childrenUri, new String[]{
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME},
                        null, null, null);
                while (cur != null && cur.moveToNext()) {
                    String dn = cur.getString(1);
                    if (name.equals(dn)) {
                        return DocumentsContract.buildDocumentUriUsingTree(
                                tree, cur.getString(0));
                    }
                }
            } finally {
                if (cur != null) try { cur.close(); } catch (Throwable ignored) {}
            }
            return DocumentsContract.createDocument(r, tree,
                    DocumentsContract.Document.MIME_TYPE_TEXT_PLAIN, name);
        } catch (Throwable t) {
            return null;
        }
    }

    private static String readAll(File f) {
        try {
            if (!f.exists()) return "";
            StringBuilder sb = new StringBuilder(4096);
            BufferedReader br = new BufferedReader(
                    new InputStreamReader(new FileInputStream(f), "UTF-8"));
            String s;
            while ((s = br.readLine()) != null) sb.append(s).append('\n');
            br.close();
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    /** Полная перезапись зеркала: старик + текущий журнал. */
    private static void mirror(Context app) {
        try {
            Uri tree = treeUri(app);
            if (tree == null) return;
            ContentResolver r = app.getContentResolver();
            Uri doc = findOrCreate(r, tree, MIRROR_NAME);
            if (doc == null) return;
            String combined = readAll(oldFile(app)) + readAll(file(app));
            OutputStream os = r.openOutputStream(doc, "wt");
            if (os == null) return;
            os.write(combined.getBytes("UTF-8"));
            os.flush();
            os.close();
        } catch (Throwable ignored) {}
    }
}
