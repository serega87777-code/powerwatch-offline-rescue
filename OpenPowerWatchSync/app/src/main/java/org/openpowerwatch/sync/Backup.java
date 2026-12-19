package org.openpowerwatch.sync;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;

public final class Backup {

    private static final String PREFS = "backup";
    private static final String KEY_LAST = "last_backup_ms";
    private static final String KEY_FOLDER = "saf_folder";
    private static final String KEY_MISSED = "missed_count";

    private static final long MIN_INTERVAL_MS = 20L * 60 * 60 * 1000;
    private static final long MAX_INLINE_FILE = 1024L * 1024;

    private Backup() {}

    public static String dailyCheck(Context ctx) {
        SharedPreferences p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        long now = System.currentTimeMillis();
        if (now - p.getLong(KEY_LAST, 0) < MIN_INTERVAL_MS) return null;
        return run(ctx);
    }

    public static String runNow(Context ctx) { return run(ctx); }

    public static void saveFolder(Context ctx, Uri folder) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_FOLDER, folder.toString()).apply();
    }

    public static String getFolderName(Context ctx) {
        String s = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_FOLDER, null);
        if (s == null) return null;
        Uri u = Uri.parse(s);
        String last = u.getLastPathSegment();
        return last != null ? last : s;
    }

    public static long missedCount(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_MISSED, 0);
    }

    private static String run(Context ctx) {
        try {
            JSONObject root = new JSONObject();
            root.put("app", "Open PW Sync");
            root.put("created", new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date()));
            root.put("version", 1);

            JSONArray prefsArr = new JSONArray();
            File prefsDir = new File(ctx.getFilesDir().getParentFile(), "shared_prefs");
            File[] pf = prefsDir.listFiles();
            if (pf != null) {
                for (File f : pf) {
                    if (!f.getName().endsWith(".xml")) continue;
                    JSONObject o = new JSONObject();
                    o.put("name", f.getName().replace(".xml", ""));
                    o.put("content", readFile(f));
                    prefsArr.put(o);
                }
            }
            root.put("preferences", prefsArr);

            JSONArray filesArr = new JSONArray();
            File[] files = ctx.getFilesDir().listFiles();
            if (files != null) {
                for (File f : files) {
                    JSONObject o = new JSONObject();
                    o.put("name", f.getName());
                    o.put("size", f.length());
                    if (f.isFile() && f.length() <= MAX_INLINE_FILE
                            && f.getName().toLowerCase(Locale.US).contains("log")) {
                        o.put("content", readFile(f));
                    }
                    filesArr.put(o);
                }
            }
            root.put("files", filesArr);

            String stamp = new SimpleDateFormat("yyyy-MM-dd_HHmm", Locale.US).format(new Date());
            String fileName = "openpw_backup_" + stamp + ".json";
            byte[] data = root.toString(2).getBytes(StandardCharsets.UTF_8);
            String kb = String.format(Locale.US, "%.0f КБ", data.length / 1024.0);

            String logReport;
            try {
                List<String> lines = LogStore.last24h(ctx);
                StringBuilder sb = new StringBuilder();
                for (String l : lines) sb.append(l).append("\n");
                byte[] logsData = sb.toString().getBytes(StandardCharsets.UTF_8);
                String logsFileName = "openpw_logs_" + stamp + ".txt";
                String logsKb = String.format(Locale.US, "%.0f КБ", logsData.length / 1024.0);
                logReport = saveSnapshot(ctx, logsFileName, logsData, logsKb);
            } catch (Exception e) {
                logReport = "логи: не удалось сохранить";
            }

            boolean toSaf = false;
            String folder = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getString(KEY_FOLDER, null);
            if (folder != null) {
                try {
                    Uri dir = Uri.parse(folder);
                    Uri docUri = android.provider.DocumentsContract.buildDocumentUriUsingTree(
                            dir, android.provider.DocumentsContract.getTreeDocumentId(dir));
                    Uri newDoc = android.provider.DocumentsContract.createDocument(
                            ctx.getContentResolver(), docUri, "application/json", fileName);
                    if (newDoc != null) {
                        OutputStream os = ctx.getContentResolver().openOutputStream(newDoc);
                        if (os != null) {
                            os.write(data);
                            os.close();
                            toSaf = true;
                        }
                    }
                } catch (Exception ignored) {
                    toSaf = false;
                }
            }

            if (toSaf) {
                long missed = missedCount(ctx);
                if (missed > 0) flushPending(ctx);
                markDone(ctx, 0);
                pruneOld(ctx, 3);
                return "Бэкап: " + fileName + " (" + kb + ") — записан в папку"
                        + (missed > 0 ? ", дослано пропущенных: " + missed : "")
                        + " | " + logReport;
            } else {
                File local = new File(localDir(ctx), fileName);
                FileOutputStream fos = new FileOutputStream(local);
                fos.write(data);
                fos.close();
                boolean pub = savePublicCopy(ctx, fileName, data, "application/json");
                long missed = missedCount(ctx) + 1;
                markDone(ctx, missed);
                pruneOld(ctx, 3);
                return "Бэкап: " + fileName + " (" + kb + ") — не слилось ("
                        + missed + " подряд), сохранено на телефоне"
                        + (pub ? ", копия в Download" : "")
                        + " | " + logReport;
            }
        } catch (Exception e) {
            return "Бэкап: ошибка — " + e.getClass().getSimpleName();
        }
    }

    private static String saveSnapshot(Context ctx, String fileName, byte[] data, String kb) {
        if (data.length <= 1) return "логи пусты — снимок не нужен";
        String folder = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_FOLDER, null);
        if (folder != null) {
            try {
                Uri dir = Uri.parse(folder);
                Uri docUri = android.provider.DocumentsContract.buildDocumentUriUsingTree(
                        dir, android.provider.DocumentsContract.getTreeDocumentId(dir));
                Uri newDoc = android.provider.DocumentsContract.createDocument(
                        ctx.getContentResolver(), docUri, "text/plain", fileName);
                if (newDoc != null) {
                    OutputStream os = ctx.getContentResolver().openOutputStream(newDoc);
                    if (os != null) {
                        os.write(data);
                        os.close();
                        return "логи: " + fileName + " (" + kb + ") — записаны в папку";
                    }
                }
            } catch (Exception ignored) {
            }
        }
        try {
            File local = new File(localDir(ctx), fileName);
            FileOutputStream fos = new FileOutputStream(local);
            fos.write(data);
            fos.close();
            boolean pub = savePublicCopy(ctx, fileName, data, "text/plain");
            return "логи: " + fileName + " (" + kb + ") — не слились, сохранены на телефон"
                    + (pub ? ", копия в Download" : "");
        } catch (Exception e) {
            return "логи: не удалось сохранить";
        }
    }

    private static boolean savePublicCopy(Context ctx, String fileName, byte[] data, String mime) {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                android.content.ContentValues cv = new android.content.ContentValues();
                cv.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, fileName);
                cv.put(android.provider.MediaStore.MediaColumns.MIME_TYPE, mime);
                Uri uri = ctx.getContentResolver().insert(
                        android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                if (uri == null) return false;
                OutputStream os = ctx.getContentResolver().openOutputStream(uri);
                if (os == null) return false;
                os.write(data);
                os.close();
                return true;
            } else {
                File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                if (!dir.exists()) dir.mkdirs();
                File f = new File(dir, fileName);
                FileOutputStream fos = new FileOutputStream(f);
                fos.write(data);
                fos.close();
                return true;
            }
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void deletePublicCopy(Context ctx, String fileName) {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                android.database.Cursor c = ctx.getContentResolver().query(
                        android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        new String[]{ android.provider.MediaStore.MediaColumns._ID },
                        android.provider.MediaStore.MediaColumns.DISPLAY_NAME + "=?",
                        new String[]{ fileName }, null);
                if (c != null) {
                    while (c.moveToNext()) {
                        Uri u = android.content.ContentUris.withAppendedId(
                                android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, c.getLong(0));
                        ctx.getContentResolver().delete(u, null, null);
                    }
                    c.close();
                }
            } else {
                File f = new File(Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS), fileName);
                f.delete();
            }
        } catch (Throwable ignored) {
        }
    }

    private static void flushPending(Context ctx) {
        try {
            File[] pending = localDir(ctx).listFiles();
            String folder = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getString(KEY_FOLDER, null);
            if (pending == null || folder == null) return;
            Uri dir = Uri.parse(folder);
            Uri docUri = android.provider.DocumentsContract.buildDocumentUriUsingTree(
                    dir, android.provider.DocumentsContract.getTreeDocumentId(dir));
            for (File f : pending) {
                try {
                    Uri newDoc = android.provider.DocumentsContract.createDocument(
                            ctx.getContentResolver(), docUri, f.getName().endsWith(".txt")
                                    ? "text/plain" : "application/json", f.getName());
                    if (newDoc == null) continue;
                    OutputStream os = ctx.getContentResolver().openOutputStream(newDoc);
                    InputStream in = new FileInputStream(f);
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
                    in.close();
                    os.close();
                    f.delete();
                    deletePublicCopy(ctx, f.getName());
                } catch (Exception ignored) {
                }
            }
        } catch (Exception ignored) {
        }
    }

    private static File localDir(Context ctx) {
        File d = new File(ctx.getFilesDir(), "backups_local");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    private static void markDone(Context ctx, long missed) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putLong(KEY_LAST, System.currentTimeMillis())
                .putLong(KEY_MISSED, missed)
                .apply();
    }

    private static String readFile(File f) {
        try {
            FileInputStream in = new FileInputStream(f);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            in.close();
            return out.toString("UTF-8");
        } catch (Exception e) {
            return "";
        }
    }

    private static void pruneOld(Context ctx, int keep) {
        try {
            String folder = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getString(KEY_FOLDER, null);
            if (folder == null) {
                LogStore.add(ctx, "pruneOld: папка не выбрана");
                return;
            }
            Uri dir = Uri.parse(folder);
            Uri docUri = android.provider.DocumentsContract.buildDocumentUriUsingTree(
                    dir, android.provider.DocumentsContract.getTreeDocumentId(dir));
            android.database.Cursor c = ctx.getContentResolver().query(
                    android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(
                            docUri, android.provider.DocumentsContract.getTreeDocumentId(dir)),
                    new String[] {
                            android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                            android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME
                    }, null, null, null);
            if (c == null) {
                LogStore.add(ctx, "pruneOld: курсор null");
                return;
            }
            List<String[]> backups = new ArrayList<>();
            List<String[]> logs = new ArrayList<>();
            while (c.moveToNext()) {
                String id = c.getString(0);
                String name = c.getString(1);
                if (name == null) continue;
                if (name.startsWith("openpw_backup_") && name.endsWith(".json")) {
                    backups.add(new String[]{id, name});
                } else if (name.startsWith("openpw_logs_") && name.endsWith(".txt")) {
                    logs.add(new String[]{id, name});
                }
            }
            c.close();
            LogStore.add(ctx, "pruneOld: backups=" + backups.size() + ", logs=" + logs.size() + ", keep=" + keep);
            int removed = pruneList(ctx, backups, keep) + pruneList(ctx, logs, keep);
            LogStore.add(ctx, "pruneOld: удалено " + removed);
        } catch (Exception e) {
            LogStore.add(ctx, "pruneOld: ошибка — " + e.getClass().getSimpleName());
        }
    }

    private static int pruneList(Context ctx, List<String[]> list, int keep) {
        if (list.size() <= keep) return 0;
        Collections.sort(list, (a, b) -> b[1].compareTo(a[1]));
        int removed = 0;
        for (int i = keep; i < list.size(); i++) {
            try {
                Uri folder = Uri.parse(ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                        .getString(KEY_FOLDER, null));
                Uri doc = android.provider.DocumentsContract.buildDocumentUriUsingTree(
                        folder, list.get(i)[0]);
                android.provider.DocumentsContract.deleteDocument(ctx.getContentResolver(), doc);
                removed++;
            } catch (Exception e) {
                LogStore.add(ctx, "pruneOld delete error: " + e.getClass().getSimpleName());
            }
        }
        return removed;
    }
}
