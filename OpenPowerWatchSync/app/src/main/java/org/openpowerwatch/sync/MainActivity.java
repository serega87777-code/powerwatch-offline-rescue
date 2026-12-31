package org.openpowerwatch.sync;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothDevice;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputType;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {

    private static final int[][] C = {
        { 0xFFF4F5F7, 0xFFFFFFFF, 0xFFE3E6EA, 0xFF1B1F24, 0xFF66707A, 0xFF1B7F3B, 0xFFB3261E, 0xFFB26A00 },
        { 0xFF0F1115, 0xFF1A2029, 0xFF1F2630, 0xFFE6EDF3, 0xFF8A93A0, 0xFF4CC38A, 0xFFFF6B64, 0xFFE0A03A }
    };
    private static final int BG = 0, INPUT = 1, BTN = 2, TEXT = 3, DIM = 4, OK = 5, ERR = 6, WARN = 7;

    private static final int REQ_EXPORT = 101;
    private static final int REQ_IMPORT = 102;
    private static final int REQ_FOLDER = 103;
    private static final long RUN_STUCK_MS = 210000;

    // Автосхлопывание секций: как секунды в системных часах — развёл и через
    // 5 минут само закрылось. У каждой секции свой таймер.
    private static final long AUTO_COLLAPSE_MS = 5 * 60 * 1000L;

    private TextView status;
    private TextView autoStatus;
    private TextView devicesView;
    private TextView sunStatus;
    private TextView logView;
    private TextView logTitle;
    private TextView copyNote;
    private ScrollView logScroll;
    private boolean logExpanded = false;
    private EditText macInput;
    private CheckBox autoBox;
    private CheckBox buzzBox;
    private CheckBox dndBox;
    private CheckBox cbShowCountdown;
    private SyncEngine engine;
    private String currentMac;
    private long startMs;

    /** Постоянный мост: воркер пробрасывает статусы в UI, даже когда
     *  официальный слушатель движка подменён AutoListener'ом. */
    public static volatile SyncEngine.Listener uiHook;

    // ================== КРАШ-ОТЧЁТ ==================

    private static final String PREF_CRASH_NOTE = "last_crash_note";
    private static final String PREF_CRASH_NOTE_SHOWN = "last_crash_note_shown";
    private static final int CRASH_REMINDERS = 3;

    /** Сжимает текст падения до одной строки: дата и цепочка исключений.
     *  Хватает 200-300 символов, чтобы опознать причину, — полный стектрейс
     *  журнал раздувать не должен. */
    private static String crashSummary(String full) {
        if (full == null) return "";
        StringBuilder sb = new StringBuilder();
        for (String l : full.split("\n")) {
            l = l.trim();
            if (l.isEmpty()) continue;
            if (sb.length() > 0) sb.append(" | ");
            sb.append(l);
            if (sb.length() >= 200) break;
        }
        if (sb.length() > 300) sb.setLength(300);
        return sb.toString();
    }

    private static File crashFile(Context ctx) {
        return new File(ctx.getFilesDir(), "last_crash.txt");
    }

    private static void saveCrash(Context ctx, String what) {
        try {
            PrintWriter pw = new PrintWriter(new FileWriter(crashFile(ctx), false));
            pw.println("Падение: " + new SimpleDateFormat("dd.MM HH:mm:ss", Locale.US).format(new Date()));
            pw.println(what);
            pw.close();
        } catch (Throwable ignored) {}
    }

    private static String readCrash(Context ctx) {
        try {
            File f = crashFile(ctx);
            if (!f.exists()) return null;
            StringBuilder sb = new StringBuilder();
            BufferedReader br = new BufferedReader(new FileReader(f));
            String line;
            while ((line = br.readLine()) != null) sb.append(line).append("\n");
            br.close();
            return sb.toString();
        } catch (Throwable e) {
            return null;
        }
    }

    /** Удаляет запись о падении — именно свой файл, а не чужой. */
    private void clearOwnCrash() {
        try { crashFile(this).delete(); } catch (Throwable ignored) {}
    }

    private void installCrashCatcher() {
        final Context ctx = this;
        Thread.setDefaultUncaughtExceptionHandler((thread, e) -> {
            saveCrash(ctx, android.util.Log.getStackTraceString(e));
            android.os.Process.killProcess(android.os.Process.myPid());
            System.exit(10);
        });
    }

    private void showFatalError(Throwable t) {
        try {
            String trace = android.util.Log.getStackTraceString(t);
            String prevCrash = readCrash(this);          // читаем ДО записи
            saveCrash(this, "Ошибка при построении экрана:\n" + trace);
            StringBuilder sb = new StringBuilder();
            sb.append("ПРИЛОЖЕНИЕ УПАЛО ПРИ ЗАПУСКЕ\n\n");
            sb.append(trace);
            if (prevCrash != null) sb.append("\n\n— Запись из last_crash.txt —\n").append(prevCrash);
            TextView tv = new TextView(this);
            tv.setText(sb.toString());
            tv.setTextSize(12);
            tv.setTextColor(0xFFFF6B64);
            tv.setTextIsSelectable(true);
            tv.setPadding(dp(12), dp(12), dp(12), dp(12));
            TextView hint = new TextView(this);
            hint.setText("\n\nСфотографируйте этот экран и отправьте ассистенту.");
            hint.setTextSize(14);
            hint.setTextColor(0xFFE6EDF3);
            hint.setPadding(dp(12), 0, dp(12), dp(12));
            LinearLayout box = new LinearLayout(this);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setBackgroundColor(0xFF0F1115);
            box.addView(tv);
            box.addView(hint);
            ScrollView sc = new ScrollView(this);
            sc.addView(box);
            setContentView(sc);
        } catch (Throwable ignored) {}
    }

    private void requestNeededPermissions() {
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(new String[] {
                    Manifest.permission.POST_NOTIFICATIONS,
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_CONNECT,
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION }, 42);
        } else if (Build.VERSION.SDK_INT >= 31) {
            requestPermissions(new String[] {
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_CONNECT,
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION }, 42);
        } else if (Build.VERSION.SDK_INT >= 23) {
            requestPermissions(new String[] {
                    Manifest.permission.ACCESS_FINE_LOCATION }, 42);
        }
    }

    private Button syncButton;
    private Button syncAllButton;
    private Button pendingBtn;
    private Button scanButton;

    private void tint(Button b, int color) {
        if (b == null) return;
        if (color == 0) color = C[palette()][BTN];
        b.setBackgroundTintList(ColorStateList.valueOf(color));
    }

    private Button testSunset;
    private Button testSunrise;
    private Button testError;
    private Button exportButton;
    private Button importButton;
    private Button copyLogButton;
    private Button testBgVibe;
    private Button testColor;
    private Button backupFolderButton;
    private Button backupNowButton;
    private Button[] faceButtons;
    private boolean testsVisible = false;

    private boolean gpsWaiting = false;
    private TextView gpsStatus;
    private android.location.GnssStatus.Callback gnssCb;
    private android.location.LocationManager gnssLm;
    private int gpsWaitSec = 0;
    private Runnable gpsWaitTick;

    private final Handler uiTick = new Handler(Looper.getMainLooper());
    private final Runnable tickRunner = new Runnable() {
        @Override public void run() {
            refreshAutoStatus();
            uiTick.postDelayed(this, 1000);
        }
    };

    // Таймеры автосхлопывания: ключ — содержимое секции (или "log" для журнала)
    private final Map<Object, Runnable> collapseTimers = new HashMap<>();

    private final SyncEngine.Listener engineListener = new SyncEngine.Listener() {
        @Override public void onStatus(String s) {
            if (s != null && s.startsWith("Connecting to")) {
                String mac = s.substring("Connecting to".length()).trim();
                int sp = mac.indexOf(' ');
                if (sp > 0) mac = mac.substring(0, sp);
                currentMac = mac;
            }
            setStatus(s);
        }
        @Override public void onLog(String s) { log(s); }
        @Override public void onSyncResult(boolean anyOk) {
            currentMac = null;
            log("Результат: " + (anyOk ? "ОК" : "ОШИБКА"));
            runOnUiThread(() -> {
                if (pendingBtn == null) return;
                Button b = pendingBtn;
                pendingBtn = null;
                tint(b, anyOk ? 0xFF3FB950 : 0xFFF85149);
                uiTick.postDelayed(() -> tint(b, 0), 5000);
            });
        }
        @Override public void onScanFinished(Map<String, BluetoothDevice> found) {
            showDeviceChooser(found);
            runOnUiThread(() -> {
                if (scanButton == null) return;
                tint(scanButton, (found == null || found.isEmpty()) ? 0xFFF85149 : 0xFF3FB950);
                uiTick.postDelayed(() -> tint(scanButton, 0), 5000);
            });
        }
    };

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        installCrashCatcher();
        startMs = SystemClock.elapsedRealtime();
        try {
            initApp();
        } catch (Throwable t) {
            showFatalError(t);
        }
    }

    private void initApp() {
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);

        AppLocation.init(this);
        engine = SyncEngine.get(this);
        AppLocation.autoRefresh(this);

        // Перенос старой галочки «за стеной»: она превращается в персональный
        // режим «только ночью» для CC:04, флаг-старушка удаляется.
        if (getPrefs().getBoolean("skip_walled", false)) {
            getPrefs().edit()
                    .putString("mode_0C:F3:EE:20:CC:04", "night")
                    .remove("skip_walled")
                    .apply();
            log("Перенос: галочка «за стеной» стала режимом «только ночью» для 0C:F3:EE:20:CC:04");
        }

        if (engine != null) {
            engine.setListener(engineListener);
            uiHook = engineListener;
        } else {
            log("SyncEngine не создан — запуск без движка (см. журнал)");
        }
        buildUi();
        loadLogHistory();

        String prev = readCrash(this);
        if (prev != null) {
            // Полный дамп уходит в журнал один раз, сжатым до одной строки.
            String summary = crashSummary(prev);
            log("ПРЕДЫДУЩЕЕ ПАДЕНИЕ: " + summary);
            // Запоминаем суть: следующие запуски увидят только короткое напоминание.
            getPrefs().edit()
                    .putString(PREF_CRASH_NOTE, summary)
                    .putInt(PREF_CRASH_NOTE_SHOWN, 0)
                    .apply();
            clearOwnCrash();
        } else {
            String note = getPrefs().getString(PREF_CRASH_NOTE, null);
            if (note != null) {
                log("Напоминание: ранее было падение — " + note);
                int shown = getPrefs().getInt(PREF_CRASH_NOTE_SHOWN, 0) + 1;
                if (shown >= CRASH_REMINDERS) {
                    getPrefs().edit()
                            .remove(PREF_CRASH_NOTE)
                            .remove(PREF_CRASH_NOTE_SHOWN)
                            .apply();
                } else {
                    getPrefs().edit().putInt(PREF_CRASH_NOTE_SHOWN, shown).apply();
                }
            }
        }

        requestNeededPermissions();
        setStatus("Готово");
        log("Старт: интерфейс готов за " + (SystemClock.elapsedRealtime() - startMs) + " мс");
        if (getPrefs().getBoolean("autosync", false)) {
            AutoSyncWorker.schedule(this, 12);
        }
        uiTick.post(tickRunner);

        cbShowCountdown.setOnCheckedChangeListener((buttonView, isChecked) -> {
            getSharedPreferences("settings", MODE_PRIVATE)
                    .edit().putBoolean("show_countdown", isChecked).apply();
            // Сервис больше не держим постоянно (иначе Android 14+ убивает приложение).
            // Сводку обновляет WorkManager (LIVE_TICK каждые 15 минут).
            android.content.Intent serviceIntent = new android.content.Intent(this, ForegroundService.class);
            stopService(serviceIntent);
            if (isChecked) {
                AutoSyncWorker.publishSunLive(this);
            }
        });
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        stopGnssStatus();
        uiTick.removeCallbacks(tickRunner);
        for (Runnable r : collapseTimers.values()) uiTick.removeCallbacks(r);
        collapseTimers.clear();
        uiHook = null;
        if (engine != null) engine.setListener(null);
    }

    // ================== АВТОСХЛОПЫВАНИЕ СЕКЦИЙ ==================

    /** Клик по заголовку: открыл — таймер на 5 минут, закрыл — таймер снят.
     *  Повторное открытие продлевает отсчёт: старый таймер снимается. */
    private void toggleSection(LinearLayout content) {
        boolean open = content.getVisibility() == View.VISIBLE;
        content.setVisibility(open ? View.GONE : View.VISIBLE);
        Runnable old = collapseTimers.remove(content);
        if (old != null) uiTick.removeCallbacks(old);
        if (!open) {
            Runnable r = () -> {
                content.setVisibility(View.GONE);
                collapseTimers.remove(content);
            };
            collapseTimers.put(content, r);
            uiTick.postDelayed(r, AUTO_COLLAPSE_MS);
        }
    }

    /** Журнал сворачивается правильно: высота возвращается к 240 dp,
     *  надпись заголовка — к развёрнутому состоянию. */
    private void collapseLog() {
        logExpanded = false;
        LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) logScroll.getLayoutParams();
        lp.height = dp(240);
        logScroll.setLayoutParams(lp);
        logTitle.setText("Журнал ▸ (нажмите — развернуть на весь экран)");
        collapseTimers.remove("log");
    }

    private void loadLogHistory() {
        List<String> history = LogStore.last24h(this);
        if (history.isEmpty()) return;
        // В экран показываем только последние 300 записей — полный журнал
        // по-прежнему доступен кнопкой «Скопировать журнал».
        List<String> shown = history.size() > 300
                ? history.subList(history.size() - 300, history.size()) : history;
        StringBuilder sb = new StringBuilder();
        if (history.size() > 300) {
            sb.append("— Показаны последние 300 из ").append(history.size())
              .append(" записей (полные — «Скопировать журнал») —\n");
        } else {
            sb.append("— Журнал за последние 24 часа —\n");
        }
        for (String line : shown) sb.append(line).append("\n");
        logView.append(sb.toString());
    }

    private void copyLog() {
        List<String> lines = LogStore.last24h(this);
        if (lines.isEmpty()) { fail("Журнал пуст — копировать нечего"); return; }
        StringBuilder sb = new StringBuilder("Журнал Open PW Sync (последние 24 ч):\n");
        for (String l : lines) sb.append(l).append("\n");
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null) { fail("Буфер обмена недоступен"); return; }
        // Содержимое помечено чувствительным: Android 13+ вместо огромной белой
        // портянки покажет короткую плашку «Содержимое скрыто».
        ClipData clip = ClipData.newPlainText("OpenPWSync log", sb.toString());
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                Intent ex = new Intent();
                ex.putExtra(Intent.EXTRA_IS_SENSITIVE, true);
                clip.getDescription().setExtras(ex.getExtras());
            } catch (Throwable ignored) {}
        }
        cm.setPrimaryClip(clip);
        showCopyNote(lines.size());
        setStatus("Журнал скопирован (" + lines.size() + " записей)");
        log("Журнал скопирован в буфер обмена (" + lines.size() + " записей)");
    }

    /** Зелёная строка о скопированном журнале: появилась — и через 5 минут
     *  сама ушла, тем же таймером, что сворачивает секции. */
    private void showCopyNote(int count) {
        runOnUiThread(() -> {
            if (copyNote == null) return;
            copyNote.setTextColor(C[palette()][OK]);
            copyNote.setText("Журнал скопирован: " + count + " записей — в буфере обмена. Строка исчезнет через 5 минут");
            copyNote.setVisibility(View.VISIBLE);
            Runnable old = collapseTimers.remove("copyNote");
            if (old != null) uiTick.removeCallbacks(old);
            Runnable hide = () -> {
                copyNote.setVisibility(View.GONE);
                collapseTimers.remove("copyNote");
            };
            collapseTimers.put("copyNote", hide);
            uiTick.postDelayed(hide, AUTO_COLLAPSE_MS);
        });
    }

    private int palette() {
        int mask = getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        return mask == Configuration.UI_MODE_NIGHT_YES ? 1 : 0;
    }

    // ================== РЕЖИМЫ ЧАСОВ ==================
    // У каждых часов — персональный режим:
    //   normal — синхронизируется во всех прогонах;
    //   night  — «за стеной»: достаётся только ночными страховками (01:00 и 06:00);
    //   pause  — пауза: не трогать ни вручную, ни автоматикой.

    private String watchMode(String mac) {
        return getPrefs().getString("mode_" + mac, "normal");
    }

    private String modeName(String mode) {
        if ("pause".equals(mode)) return "пауза (не трогать вообще)";
        if ("night".equals(mode)) return "только ночью (за стеной)";
        return "обычный (синк всегда)";
    }

    /** Возвращает true и пишет сообщение, если часы не должны синхронизироваться вручную. */
    private boolean modeBlocksSync(String mac) {
        String mode = watchMode(mac);
        if ("pause".equals(mode)) {
            fail("Часы " + mac + " на паузе — синк пропущен (смените режим в «Режимы часов»)");
            return true;
        }
        if ("night".equals(mode)) {
            log("ПРОПУСК: Часы " + mac + " за стеной (только ночью) — синк пропущен");
            return true;
        }
        return false;
    }

    private void showModeChooser() {
        Set<String> macs = SyncEngine.savedMacs(this);
        if (macs.isEmpty()) { fail("Нет сохранённых часов. Сначала нажмите «Сканировать / выбрать часы»."); return; }
        final List<String> list = new ArrayList<>(macs);
        List<String> labels = new ArrayList<>();
        for (String m : list) labels.add(m + " — " + modeName(watchMode(m)));
        ArrayAdapter<String> arr = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, labels);
        new AlertDialog.Builder(this)
                .setTitle("Режимы часов: коснитесь, чтобы изменить")
                .setAdapter(arr, (d, which) -> showModePickDialog(list.get(which)))
                .show();
    }

    private void showModePickDialog(final String mac) {
        String[] names = {
                "Обычный — синк всегда",
                "Только ночью — за стеной (01:00 и 06:00)",
                "Пауза — не трогать вообще" };
        String title = "Режим для " + mac + "\nСейчас: " + modeName(watchMode(mac));
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setItems(names, (d, which) -> {
                    String mode = which == 1 ? "night" : which == 2 ? "pause" : "normal";
                    getPrefs().edit().putString("mode_" + mac, mode).apply();
                    log("Режим " + mac + ": " + modeName(mode));
                    refreshDevices();
                })
                .show();
    }

    private void refreshDevices() {
        if (devicesView == null) return;
        Set<String> macs = SyncEngine.savedMacs(this);
        if (macs.isEmpty()) {
            devicesView.setText("Часы: список пуст");
            return;
        }
        StringBuilder sb = new StringBuilder("Часы (").append(macs.size()).append("):");
        boolean busy = engine != null && engine.isBusy();
        for (String m : macs) {
            sb.append("\n• ").append(m);
            if (SyncEngine.isTimeOnlyMac(this, m)) {
                sb.append("  → только время");
            } else {
                int f = SyncEngine.faceIndexFor(this, m);
                if (f >= 0) sb.append("  → ").append(SyncEngine.faceName(f)).append(" (персональный)");
            }
            String mode = watchMode(m);
            if ("pause".equals(mode)) sb.append("  → на паузе");
            else if ("night".equals(mode)) sb.append("  → за стеной (только ночью)");
            if (busy && m.equals(currentMac)) sb.append("  ← подключено сейчас");
        }
        devicesView.setText(sb.toString());
    }

    private void stopGnssStatus() {
        if (gnssLm != null && gnssCb != null) {
            try { gnssLm.unregisterGnssStatusCallback(gnssCb); } catch (Throwable ignored) {}
            gnssLm = null; gnssCb = null;
        }
    }

    private void startGnssStatus() {
        if (android.os.Build.VERSION.SDK_INT < 24) return;
        stopGnssStatus();
        try {
            if (checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                log("GPS: нет разрешения — запрашиваю у системы...");
                if (gpsStatus != null) gpsStatus.setText("GPS: запрашиваю разрешение...");
                requestPermissions(new String[]{android.Manifest.permission.ACCESS_FINE_LOCATION}, 777);
                return;
            }
            gnssLm = (android.location.LocationManager) getSystemService(Context.LOCATION_SERVICE);
            if (gnssLm == null) return;
            gnssCb = new android.location.GnssStatus.Callback() {
                @Override public void onStarted() {
                    log("GPS: идёт поиск спутников…");
                    if (gpsStatus != null) gpsStatus.setText("GPS: идёт поиск спутников…");
                }
                @Override public void onSatelliteStatusChanged(android.location.GnssStatus s) {
                    int total = 0, used = 0;
                    for (int i = 0; i < s.getSatelliteCount(); i++) {
                        if (s.usedInFix(i)) used++;
                        total++;
                    }
                    if (gpsStatus != null) gpsStatus.setText(
                            "Спутников видно: " + total + " · в фиксе: " + used);
                }
                @Override public void onFirstFix(int ttffMillis) {
                    log("GPS: первый фикс за " + (ttffMillis / 1000) + " с");
                }
            };
            gnssLm.registerGnssStatusCallback(gnssCb, null);
        } catch (Throwable t) {
            log("GPS: слушатель не запустился: " + t);
            stopGnssStatus();
        }
    }

    private void refreshSun() {
        if (sunStatus == null) return;
        int p = palette();
        long now = System.currentTimeMillis();
        long first = SunTimes.nextEvent(now);
        if (first == -1) {
            sunStatus.setTextColor(C[p][DIM]);
            sunStatus.setText("Солнце: не удалось рассчитать");
            return;
        }
        long second = SunTimes.nextEvent(first + 60000);
        sunStatus.setTextColor(C[p][WARN]);
        sunStatus.setText(sunLine(first, now, true)
                + (second == -1 ? "" : "\n" + sunLine(second, now, false)));
    }

    private String sunLine(long t, long now, boolean nearest) {
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(t);
        String name = c.get(Calendar.HOUR_OF_DAY) < 12 ? "Восход" : "Закат";
        Calendar nowC = Calendar.getInstance();
        nowC.setTimeInMillis(now);
        Calendar tom = (Calendar) nowC.clone();
        tom.add(Calendar.DAY_OF_YEAR, 1);
        String day;
        if (c.get(Calendar.YEAR) == nowC.get(Calendar.YEAR)
                && c.get(Calendar.DAY_OF_YEAR) == nowC.get(Calendar.DAY_OF_YEAR)) {
            day = "сегодня";
        } else if (c.get(Calendar.YEAR) == tom.get(Calendar.YEAR)
                && c.get(Calendar.DAY_OF_YEAR) == tom.get(Calendar.DAY_OF_YEAR)) {
            day = "завтра";
        } else {
            day = new SimpleDateFormat("dd.MM", Locale.getDefault()).format(new Date(t));
        }
        String time = new SimpleDateFormat("HH:mm", Locale.getDefault()).format(new Date(t));
        StringBuilder sb = new StringBuilder(name).append(": ").append(day).append(" в ").append(time);
        if (nearest) {
            long ms = t - now;
            if (ms > 0) {
                long h = ms / 3600000;
                long m = (ms % 3600000) / 60000;
                sb.append(" (через ");
                if (h > 0) sb.append(h).append(" ч ");
                sb.append(m).append(" мин)");
            }
        }
        return sb.toString();
    }

    private void refreshAutoStatus() {
        refreshSun();
        if (autoStatus == null) return;
        refreshDevices();
        int p = palette();
        SharedPreferences prefs = getPrefs();
        long now = System.currentTimeMillis();
        if (prefs.getBoolean("sync_running", false)) {
            long started = prefs.getLong("sync_start_time", now);
            long sec = (now - started) / 1000;
            if (now - started > RUN_STUCK_MS) {
                autoStatus.setTextColor(C[p][ERR]);
                autoStatus.setText("Автосинк: похоже, завис (" + sec + " с). Можно нажать «Тест автосинка сейчас» ещё раз.");
            } else {
                autoStatus.setTextColor(C[p][WARN]);
                autoStatus.setText("Автосинк: выполняется… " + sec + " с");
            }
        } else {
            long t = prefs.getLong("last_sync_time", 0);
            if (t == 0) {
                autoStatus.setTextColor(C[p][DIM]);
                autoStatus.setText("Автосинк: ещё не запускался");
            } else {
                String state = prefs.getString("last_sync_state", null);
                if (state == null) state = prefs.getBoolean("last_sync_ok", false) ? "ok" : "fail";
                String when = new SimpleDateFormat("dd.MM HH:mm", Locale.getDefault()).format(new Date(t));
                if ("ok".equals(state)) {
                    autoStatus.setTextColor(C[p][OK]);
                    autoStatus.setText("Автосинк: " + when + " — успех");
                } else if ("partial".equals(state)) {
                    autoStatus.setTextColor(C[p][WARN]);
                    autoStatus.setText("Автосинк: " + when + " — частично (не все часы найдены)");
                } else {
                    autoStatus.setTextColor(C[p][ERR]);
                    autoStatus.setText("Автосинк: " + when + " — ошибка");
                }
            }
        }
    }

    private LinearLayout.LayoutParams checkboxLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(8);
        return lp;
    }

    private void buildUi() {
        int p = palette();
        int bg = C[p][BG], input = C[p][INPUT], btn = C[p][BTN], text = C[p][TEXT], dim = C[p][DIM];

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(10);
        root.setPadding(pad, pad, pad, pad);
        root.setBackgroundColor(bg);

        if (Build.VERSION.SDK_INT >= 20) {
            root.setOnApplyWindowInsetsListener((v, insets) -> {
                v.setPadding(pad, pad, pad, pad + insets.getSystemWindowInsetBottom());
                return insets;
            });
        }

        // Строка MAC: пустая и неактивная. Адрес хранится и берётся из настроек
        // (last_mac), на экране поля нет — ни подсказки, ни текста.
        macInput = new EditText(this);
        macInput.setSingleLine(true);
        macInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS);
        macInput.setTextColor(text);
        macInput.setBackgroundTintList(ColorStateList.valueOf(dim));
        macInput.setText("");
        macInput.setEnabled(false);
        macInput.setFocusable(false);
        root.addView(macInput);

        scanButton = styledButton("Сканировать / выбрать часы", btn, text);
        scanButton.setOnClickListener(v -> {
            tint(scanButton, 0xFFD29922);
            if (!hasPermissions()) { requestNeededPermissions(); return; }
            engine.startScan(8000);
        });
        root.addView(scanButton);

        syncButton = styledButton("Синхронизировать время", btn, text);
        syncButton.setOnClickListener(v -> { tint(syncButton, 0xFFD29922); pendingBtn = syncButton; syncNow(); });
        root.addView(syncButton);

        syncAllButton = styledButton("Синк все", btn, text);
        syncAllButton.setOnClickListener(v -> { tint(syncAllButton, 0xFFD29922); pendingBtn = syncAllButton; syncAll(); });
        LinearLayout syncRow = new LinearLayout(this);
        syncRow.setOrientation(LinearLayout.HORIZONTAL);

        LinearLayout.LayoutParams third = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        third.setMargins(dp(2), dp(2), dp(2), dp(2));

        Button syncF056 = styledButton("Синк F0:56", btn, text);
        syncF056.setLayoutParams(third);
        syncF056.setOnClickListener(v -> {
            if (modeBlocksSync("0C:F3:EE:00:F0:56")) return;
            tint(syncF056, 0xFFD29922); pendingBtn = syncF056;
            engine.clearQueue();
            engine.queueMac("0C:F3:EE:00:F0:56");
            engine.startQueue(false);
        });
        syncRow.addView(syncF056);

        Button syncCC04 = styledButton("Синк CC:04", btn, text);
        syncCC04.setLayoutParams(third);
        syncCC04.setOnClickListener(v -> {
            if (modeBlocksSync("0C:F3:EE:20:CC:04")) return;
            tint(syncCC04, 0xFFD29922); pendingBtn = syncCC04;
            engine.clearQueue();
            engine.queueMac("0C:F3:EE:20:CC:04");
            engine.startQueue(false);
        });
        syncRow.addView(syncCC04);

        syncAllButton.setLayoutParams(third);
        syncRow.addView(syncAllButton);

        root.addView(syncRow);

        Button gpsButton = styledButton("Моё местоположение (GPS)", btn, text);
        gpsButton.setOnClickListener(v -> {
            tint(gpsButton, 0xFFD29922);
            setStatus("Запрашиваю координаты…");
            log("GPS: запрос текущих координат...");
            startGnssStatus();
            gpsWaiting = true;
            gpsWaitSec = 0;
            if (gpsWaitTick != null) uiTick.removeCallbacks(gpsWaitTick);
            gpsWaitTick = new Runnable() {
                @Override public void run() {
                    if (!gpsWaiting) return;
                    gpsWaitSec += 5;
                    setStatus("Слушаю спутники… " + gpsWaitSec + " с");
                    uiTick.postDelayed(this, 5000);
                }
            };
            uiTick.postDelayed(gpsWaitTick, 5000);
            AppLocation.requestCurrent(this, (lat, lon, acc, err) -> runOnUiThread(() -> {
                gpsWaiting = false;
                if (gpsWaitTick != null) uiTick.removeCallbacks(gpsWaitTick);
                if (err != null && lat == 0 && lon == 0) {
                    fail(err);
                    if (gpsStatus != null) gpsStatus.setText("GPS: ошибка — " + err);
                } else {
                    refreshSun();
                    log(String.format(Locale.US, "GPS: %.5f, %.5f (точность %.0f м)%s",
                            lat, lon, acc, err != null ? " — " + err : " — свежий замер, спутники"));
                    if (err == null) {
                        setStatus("Свежий замер, точность " + (int) acc + " м");
                        if (gpsStatus != null) gpsStatus.setText("GPS: точность " + (int) acc + " м");
                    } else {
                        setStatus("Готово (кэш)");
                        if (gpsStatus != null) gpsStatus.setText("GPS: кэш, спутники не запрашивались");
                    }
                    tint(gpsButton, (err != null && lat == 0 && lon == 0) ? 0xFFF85149 : 0xFF3FB950);
                    uiTick.postDelayed(() -> tint(gpsButton, 0), 5000);
                }
            }));
        });
        root.addView(gpsButton);
        gpsStatus = new TextView(this);
        gpsStatus.setText("GPS: статус появится после нажатия");
        root.addView(gpsStatus);

        TextView faceTitle = new TextView(this);
        faceTitle.setText("Циферблаты часов ▸");
        faceTitle.setTextSize(15);
        faceTitle.setTextColor(text);
        faceTitle.setPadding(0, dp(4), 0, dp(4));
        root.addView(faceTitle);

        LinearLayout faceContainer = new LinearLayout(this);
        faceContainer.setOrientation(LinearLayout.VERTICAL);
        faceContainer.setVisibility(View.GONE);
        root.addView(faceContainer);

        faceButtons = new Button[3];
        for (int i = 0; i < 3; i++) {
            final int idx = i;
            faceButtons[i] = styledButton("ЦИФЕРБЛАТ: " + SyncEngine.faceName(i), btn, text);
            faceButtons[i].setOnClickListener(v -> {
                getPrefs().edit().putInt("face_index", idx).apply();
                refreshFaceButtons();
                log("Циферблат выбран: " + SyncEngine.faceName(idx) + " (общий, применится при следующем синке)");
            });
            faceContainer.addView(faceButtons[i]);
        }
        refreshFaceButtons();

        Button assignFaceButton = styledButton("Назначить циферблат конкретным часам", btn, text);
        assignFaceButton.setOnClickListener(v -> showFaceAssignDialog());
        faceContainer.addView(assignFaceButton);

        Button modesButton = styledButton("Режимы часов (пауза / за стеной)", btn, text);
        modesButton.setOnClickListener(v -> showModeChooser());
        faceContainer.addView(modesButton);

        faceTitle.setOnClickListener(v -> toggleSection(faceContainer));

        Button testAutoButton = styledButton("Тест автосинка сейчас", btn, text);
        testAutoButton.setOnClickListener(v -> {
            tint(testAutoButton, 0xFFD29922);
            uiTick.postDelayed(() -> tint(testAutoButton, 0xFF3FB950), 3000);
            uiTick.postDelayed(() -> tint(testAutoButton, 0), 8000);
            if (SyncEngine.savedMacs(this).isEmpty()) { fail("Нет сохранённых часов. Сначала нажмите «Сканировать / выбрать часы»."); return; }
            log("Запуск разовой задачи автосинка...");
            setStatus("Автосинк поставлен в очередь");
            AutoSyncWorker.runOnceNow(this);
        });
        root.addView(testAutoButton);

        // Ревизор: read-only самопроверка состояния среды (BT, разрешения,
        // батарея, будильники, уведомления, фоновые задачи, сохранённые часы).
        Button selfCheckButton = styledButton("Ревизор (самопроверка)", btn, text);
        selfCheckButton.setOnClickListener(v -> {
            tint(selfCheckButton, 0xFFD29922);
            runSelfCheck();
        });
        root.addView(selfCheckButton);

        // Зелёная строка о скопированном журнале: живёт 5 минут и исчезает сама.
        copyNote = new TextView(this);
        copyNote.setTextSize(14);
        copyNote.setVisibility(View.GONE);
        root.addView(copyNote);

        Button clearButton = styledButton("Очистить список часов", btn, text);
        clearButton.setOnClickListener(v -> {
            SyncEngine.clearSavedMacs(this);
            log("Список сохранённых часов очищен");
        });
        root.addView(clearButton);

        Button clearNotifButton = styledButton("Очистить уведомления (подбор кадра)", btn, text);
        clearNotifButton.setOnClickListener(v -> {
            if (engine.isBusy()) { fail("Синк занят — подождите"); return; }
            Set<String> macs = SyncEngine.savedMacs(this);
            if (macs.isEmpty()) { fail("Нет сохранённых часов"); return; }
            log("CLEAR: запуск подбора по " + macs.size() + " часам");
            engine.clearNotifications(macs);
        });
        root.addView(clearNotifButton);

        sunStatus = new TextView(this);
        sunStatus.setTextSize(15);
        root.addView(sunStatus);

        devicesView = new TextView(this);
        devicesView.setTextSize(15);
        devicesView.setTextColor(dim);
        root.addView(devicesView);

        autoBox = new CheckBox(this);
        autoBox.setText("Автосинк каждые 12 часов");
        autoBox.setTextColor(text);
        autoBox.setButtonTintList(ColorStateList.valueOf(dim));
        autoBox.setMinHeight(0);
        autoBox.setMinimumHeight(0);
        autoBox.setChecked(getPrefs().getBoolean("autosync", false));
        autoBox.setOnCheckedChangeListener((b, on) -> {
            getPrefs().edit().putBoolean("autosync", on).apply();
            if (on) {
                AutoSyncWorker.schedule(this, 12);
                log("Автосинк включён: каждые 12 часов (переживает перезагрузку)");
            } else {
                AutoSyncWorker.cancel(this);
                log("Автосинк выключен");
            }
        });
        root.addView(autoBox, checkboxLp());

        buzzBox = new CheckBox(this);
        buzzBox.setText("Вибрация при автосинке (телефон)");
        buzzBox.setTextColor(text);
        buzzBox.setButtonTintList(ColorStateList.valueOf(dim));
        buzzBox.setMinHeight(0);
        buzzBox.setMinimumHeight(0);
        buzzBox.setChecked(getPrefs().getBoolean("vibrate_on_sync", true));
        buzzBox.setOnCheckedChangeListener((b, on) -> {
            getPrefs().edit().putBoolean("vibrate_on_sync", on).apply();
            log(on ? "Вибрация при автосинке включена" : "Вибрация при автосинке выключена");
        });
        root.addView(buzzBox, checkboxLp());

        dndBox = new CheckBox(this);
        dndBox.setText("Уважать Не беспокоить (часы)");
        dndBox.setTextColor(text);
        dndBox.setButtonTintList(ColorStateList.valueOf(dim));
        dndBox.setMinHeight(0);
        dndBox.setMinimumHeight(0);
        dndBox.setChecked(getPrefs().getBoolean("respect_dnd_watch", false));
        dndBox.setOnCheckedChangeListener((b, on) -> {
            getPrefs().edit().putBoolean("respect_dnd_watch", on).apply();
            log(on ? "Уважение Не беспокоить включено: часы молчат в тихом режиме"
                   : "Уважение Не беспокоить выключено");
        });
        root.addView(dndBox, checkboxLp());

        cbShowCountdown = new CheckBox(this);
        cbShowCountdown.setText("Показывать отсчет в шторке");
        cbShowCountdown.setTextColor(C[palette()][TEXT]);
        cbShowCountdown.setMinHeight(0);
        cbShowCountdown.setMinimumHeight(0);
        cbShowCountdown.setVisibility(View.VISIBLE);
        boolean showCountdown = getSharedPreferences("settings", MODE_PRIVATE)
                .getBoolean("show_countdown", true);
        cbShowCountdown.setChecked(showCountdown);
        root.addView(cbShowCountdown, checkboxLp());

        TextView testHeader = new TextView(this);
        testHeader.setText("Тесты вибро ▸");
        testHeader.setTextSize(15);
        testHeader.setTextColor(text);
        testHeader.setPadding(0, dp(4), 0, dp(4));
        root.addView(testHeader);

        LinearLayout testContainer = new LinearLayout(this);
        testContainer.setOrientation(LinearLayout.VERTICAL);
        testContainer.setVisibility(View.GONE);
        root.addView(testContainer);

        testSunset = styledButton("ТЕСТ ЗАКАТА (Д-К-К-К-Д)", btn, text);
        testSunset.setOnClickListener(v -> {
            tint(testSunset, 0xFFD29922);
            uiTick.postDelayed(() -> tint(testSunset, 0), 5000);
            Vibro.syncPattern(this);
        });
        testContainer.addView(testSunset);

        testSunrise = styledButton("ТЕСТ ВОСХОДА (Д-К-К-К-Д)", btn, text);
        testSunrise.setOnClickListener(v -> {
            tint(testSunrise, 0xFFD29922);
            uiTick.postDelayed(() -> tint(testSunrise, 0), 5000);
            Vibro.syncPattern(this);
        });
        testContainer.addView(testSunrise);

        testError = styledButton("ТЕСТ ОШИБКИ (3 коротких)", btn, text);
        testError.setOnClickListener(v -> {
            tint(testError, 0xFFD29922);
            uiTick.postDelayed(() -> tint(testError, 0), 5000);
            AutoSyncWorker.vibrateByType(this, "sunset", false);
        });
        testContainer.addView(testError);

        testBgVibe = styledButton("ТЕСТ ФОНА (ВИБРО ЧЕРЕЗ 60 С)", btn, text);
        testBgVibe.setOnClickListener(v -> {
            tint(testBgVibe, 0xFFD29922);
            uiTick.postDelayed(() -> tint(testBgVibe, 0), 8000);
            Vibro.syncPattern(this);
            AutoSyncWorker.testBackgroundVibe(this);
        });
        testContainer.addView(testBgVibe);

        testColor = styledButton("ТЕСТ ЦВЕТА ПОЛОСКИ", btn, text);
        testColor.setOnClickListener(v -> AutoSyncWorker.runColorTest(this));
        testContainer.addView(testColor);

        Button testAlarm = styledButton("ТЕСТ БУДИЛЬНИКА (вибрация через 1 мин)", btn, text);
        testAlarm.setOnClickListener(v -> {
            tint(testAlarm, 0xFFD29922);
            log("ALARM VIBE: отправлен запрос на 0C:F3:EE:00:F0:56");
            engine.sendAlarmVibe("0C:F3:EE:00:F0:56");
            // Будильник живёт ~60-70 с: зелёный — когда он уже должен был сработать
            uiTick.postDelayed(() -> tint(testAlarm, 0xFF3FB950), 70000);
            uiTick.postDelayed(() -> tint(testAlarm, 0), 75000);
        });
        testContainer.addView(testAlarm);

        testHeader.setOnClickListener(v -> toggleSection(testContainer));

        TextView backupHeader = new TextView(this);
        backupHeader.setText("Бэкап и журнал ▸");
        backupHeader.setTextSize(15);
        backupHeader.setTextColor(text);
        backupHeader.setPadding(0, dp(4), 0, dp(4));
        root.addView(backupHeader);

        LinearLayout backupContainer = new LinearLayout(this);
        backupContainer.setOrientation(LinearLayout.VERTICAL);
        backupContainer.setVisibility(View.GONE);
        root.addView(backupContainer);

        exportButton = styledButton("Экспорт настроек (бэкап)", btn, text);
        exportButton.setOnClickListener(v -> exportSettings());
        backupContainer.addView(exportButton);

        importButton = styledButton("Импорт настроек (восстановить)", btn, text);
        importButton.setOnClickListener(v -> importSettings());
        backupContainer.addView(importButton);

        copyLogButton = styledButton("Скопировать журнал", btn, text);
        copyLogButton.setTextSize(13);
        copyLogButton.setOnClickListener(v -> copyLog());
        backupContainer.addView(copyLogButton);

        backupFolderButton = styledButton("Папка бэкапа", btn, text);
        backupFolderButton.setOnClickListener(v -> {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            try {
                startActivityForResult(intent, REQ_FOLDER);
            } catch (Exception e) {
                fail("Не удалось открыть выбор папки: " + e.getMessage());
            }
        });
        backupContainer.addView(backupFolderButton);

        backupNowButton = styledButton("Бэкап сейчас", btn, text);
        backupNowButton.setOnClickListener(v -> {
            String r = Backup.runNow(this);
            log(r);
            setStatus(r);
        });
        backupContainer.addView(backupNowButton);

        backupHeader.setOnClickListener(v -> toggleSection(backupContainer));

        status = new TextView(this);
        status.setTextSize(18);
        status.setTextColor(text);
        root.addView(status);

        autoStatus = new TextView(this);
        autoStatus.setTextSize(15);
        root.addView(autoStatus);

        // Журнал: тот же шрифт и цвет, что были. По нажатию на заголовок окно
        // разворачивается почти на весь экран — текст поднимается к верхней
        // части экрана, удобно для скриншотов. Ещё нажатие — сворачивает.
        logTitle = new TextView(this);
        logTitle.setText("Журнал ▸ (нажмите — развернуть на весь экран)");
        logTitle.setTextSize(15);
        logTitle.setTextColor(text);
        logTitle.setPadding(0, dp(4), 0, dp(4));
        root.addView(logTitle);

        logView = new TextView(this);
        logView.setTextSize(13);
        logView.setTextColor(dim);

        logScroll = new ScrollView(this);
        logScroll.setBackgroundColor(Color.TRANSPARENT);
        logScroll.addView(logView);
        // Ловушка жеста: пока палец на окне журнала, внешняя прокрутка экрана
        // жест не перехватывает — иначе листается вся страница, а журнал нет.
        logScroll.setOnTouchListener((v, event) -> {
            int action = event.getActionMasked();
            if (action == android.view.MotionEvent.ACTION_DOWN) {
                v.getParent().requestDisallowInterceptTouchEvent(true);
            } else if (action == android.view.MotionEvent.ACTION_UP
                    || action == android.view.MotionEvent.ACTION_CANCEL) {
                v.getParent().requestDisallowInterceptTouchEvent(false);
            }
            return false;
        });
        root.addView(logScroll, new LinearLayout.LayoutParams(-1, dp(240)));

        logTitle.setOnClickListener(v -> {
            logExpanded = !logExpanded;
            LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) logScroll.getLayoutParams();
            lp.height = logExpanded
                    ? (int) (getResources().getDisplayMetrics().heightPixels * 0.82f)
                    : dp(240);
            logScroll.setLayoutParams(lp);
            logTitle.setText(logExpanded
                    ? "Журнал ▾ (нажмите — свернуть)"
                    : "Журнал ▸ (нажмите — развернуть на весь экран)");
            // Свой таймер на 5 минут: сняли старый, если был
            Runnable old = collapseTimers.remove("log");
            if (old != null) uiTick.removeCallbacks(old);
            if (logExpanded) {
                // При развороте сразу показываем свежие записи (низ журнала).
                logScroll.post(() -> logScroll.scrollTo(0, logScroll.getChildAt(0).getHeight()));
                Runnable r = this::collapseLog;
                collapseTimers.put("log", r);
                uiTick.postDelayed(r, AUTO_COLLAPSE_MS);
            }
        });

        ScrollView outer = new ScrollView(this);
        outer.addView(root);
        setContentView(outer);

        if (Build.VERSION.SDK_INT >= 21) {
            getWindow().setStatusBarColor(bg);
            getWindow().setNavigationBarColor(bg);
        }
        refreshAutoStatus();
    }

    private void refreshFaceButtons() {
        if (faceButtons == null) return;
        int active = getPrefs().getInt("face_index", 1);
        int p = palette();
        for (int i = 0; i < faceButtons.length; i++) {
            if (faceButtons[i] == null) continue;
            faceButtons[i].setBackgroundTintList(ColorStateList.valueOf(
                    i == active ? C[p][OK] : C[p][BTN]));
        }
    }

    private void showFaceAssignDialog() {
        Set<String> macs = SyncEngine.savedMacs(this);
        if (macs.isEmpty()) { fail("Нет сохранённых часов. Сначала нажмите «Сканировать / выбрать часы»."); return; }
        final List<String> list = new ArrayList<>(macs);
        ArrayAdapter<String> arr = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, list);
        new AlertDialog.Builder(this)
                .setTitle("Часы: назначить циферблат")
                .setAdapter(arr, (d, which) -> showFacePickDialog(list.get(which)))
                .show();
    }

    private void showFacePickDialog(final String mac) {
        String[] names = { "DEFAULT", "SPLIT", "STRIPPED", "Только время (циферблат не менять)", "Сбросить на общий" };
        int cur = SyncEngine.faceIndexFor(this, mac);
        String now = SyncEngine.isTimeOnlyMac(this, mac) ? "только время"
                : (cur >= 0 ? SyncEngine.faceName(cur) + " (персональный)" : "общий");
        String title = "Циферблат для " + mac + "\nСейчас: " + now;
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setItems(names, (d, which) -> {
                    if (which == 3) {
                        SyncEngine.setTimeOnly(this, mac, true);
                        log("Назначено " + mac + ": только время (циферблат и вибрации не отправляются)");
                    } else {
                        if (which < 3) {
                            SyncEngine.setFaceFor(this, mac, which);
                            log("Назначено " + mac + ": " + names[which] + " (персональный)");
                        } else {
                            SyncEngine.clearFaceFor(this, mac);
                            log("Сброшено " + mac + ": будет использоваться общий циферблат");
                        }
                        if (SyncEngine.isTimeOnlyMac(this, mac)) {
                            SyncEngine.setTimeOnly(this, mac, false);
                            log("Режим «только время» для " + mac + " снят");
                        }
                    }
                    refreshDevices();
                })
                .show();
    }

    private Button styledButton(String label, int bgColor, int textColor) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextColor(textColor);
        b.setBackgroundTintList(ColorStateList.valueOf(bgColor));
        b.setAllCaps(true);
        b.setMinHeight(0);
        b.setMinWidth(0);
        b.setMinimumHeight(0);
        b.setMinimumWidth(0);
        int vpad = dp(3), hpad = dp(8);
        b.setPadding(hpad, vpad, hpad, vpad);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(2);
        b.setLayoutParams(lp);
        return b;
    }

    private void exportSettings() {
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("application/json");
        intent.putExtra(Intent.EXTRA_TITLE, "pw-backup.json");
        try {
            startActivityForResult(intent, REQ_EXPORT);
        } catch (Exception e) {
            fail("Не удалось открыть диалог сохранения: " + e.getMessage());
        }
    }

    private void importSettings() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        try {
            startActivityForResult(intent, REQ_IMPORT);
        } catch (Exception e) {
            fail("Не удалось открыть диалог выбора файла: " + e.getMessage());
        }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        if (requestCode == REQ_EXPORT) {
            writeBackup(uri);
        } else if (requestCode == REQ_IMPORT) {
            readBackup(uri);
        } else if (requestCode == REQ_FOLDER) {
            Backup.saveFolder(this, uri);
            try {
                getContentResolver().takePersistableUriPermission(uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            } catch (Exception ignored) {
            }
            log("Папка бэкапа выбрана: " + Backup.getFolderName(this));
        }
    }

    private void writeBackup(Uri uri) {
        try {
            JSONObject root = new JSONObject();
            root.put("app", "OpenPWSync");
            root.put("version", 1);
            root.put("saved", new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(new Date()));

            JSONArray macs = new JSONArray();
            for (String m : SyncEngine.savedMacs(this)) macs.put(m);
            root.put("macs", macs);

            JSONObject prefs = new JSONObject();
            prefs.put("autosync", getPrefs().getBoolean("autosync", false));
            prefs.put("vibrate_on_sync", getPrefs().getBoolean("vibrate_on_sync", true));
            prefs.put("show_countdown", getPrefs().getBoolean("show_countdown", true));
            prefs.put("face_index", getPrefs().getInt("face_index", 1));
            for (String m : SyncEngine.savedMacs(this)) {
                int f = SyncEngine.faceIndexFor(this, m);
                if (f >= 0) prefs.put("face_" + m, f);
                prefs.put("mode_" + m, watchMode(m));
            }
            String lastMac = getPrefs().getString("last_mac", "");
            if (!lastMac.isEmpty()) prefs.put("last_mac", lastMac);
            root.put("prefs", prefs);

            OutputStream out = getContentResolver().openOutputStream(uri);
            if (out == null) { fail("Не удалось открыть файл для записи"); return; }
            out.write(root.toString(2).getBytes(StandardCharsets.UTF_8));
            out.close();
            log("Бэкап сохранён: " + macs.length() + " час(ов), автосинк=" + getPrefs().getBoolean("autosync", false));
            setStatus("Бэкап сохранён");
        } catch (Exception e) {
            fail("Ошибка записи бэкапа: " + e.getMessage());
        }
    }

    private void readBackup(Uri uri) {
        try {
            InputStream in = getContentResolver().openInputStream(uri);
            if (in == null) { fail("Не удалось открыть файл"); return; }
            byte[] buf = new byte[65536];
            StringBuilder sb = new StringBuilder();
            int n;
            while ((n = in.read(buf)) > 0) sb.append(new String(buf, 0, n, StandardCharsets.UTF_8));
            in.close();

            JSONObject root = new JSONObject(sb.toString());
            JSONArray macs = root.optJSONArray("macs");
            int count = 0;
            if (macs != null) {
                SyncEngine.clearSavedMacs(this);
                for (int i = 0; i < macs.length(); i++) {
                    String m = macs.optString(i, "");
                    if (m.length() == 17) { SyncEngine.addSavedMac(this, m); count++; }
                }
            }
            JSONObject prefs = root.optJSONObject("prefs");
            if (prefs != null) {
                SharedPreferences.Editor ed = getPrefs().edit();
                if (prefs.has("autosync")) ed.putBoolean("autosync", prefs.optBoolean("autosync", false));
                if (prefs.has("vibrate_on_sync")) ed.putBoolean("vibrate_on_sync", prefs.optBoolean("vibrate_on_sync", true));
                if (prefs.has("show_countdown")) ed.putBoolean("show_countdown", prefs.optBoolean("show_countdown", true));
                if (prefs.has("face_index")) ed.putInt("face_index", prefs.optInt("face_index", 1));
                if (prefs.has("last_mac")) ed.putString("last_mac", prefs.optString("last_mac", ""));
                ed.apply();
                for (String m : SyncEngine.savedMacs(this)) {
                    if (prefs.has("face_" + m)) SyncEngine.setFaceFor(this, m, prefs.optInt("face_" + m, 1));
                    if (prefs.has("mode_" + m)) getPrefs().edit()
                            .putString("mode_" + m, prefs.optString("mode_" + m, "normal")).apply();
                }
            }
            buzzBox.setChecked(getPrefs().getBoolean("vibrate_on_sync", true));
            autoBox.setChecked(getPrefs().getBoolean("autosync", false));
            refreshFaceButtons();
            refreshDevices();

            log("Настройки восстановлены: " + count + " час(ов), автосинк=" + getPrefs().getBoolean("autosync", false));
            setStatus("Восстановлено");
        } catch (Exception e) {
            fail("Ошибка чтения бэкапа: " + e.getMessage());
        }
    }

    // ================== РЕВИЗОР ==================

    /** Запуск read-only самопроверки в фоновом потоке: запросы к WorkManager
     *  блокирующие, из главного потока дали бы ANR. */
    private void runSelfCheck() {
        Executors.newSingleThreadExecutor().execute(() -> {
            final String report;
            try {
                report = SelfCheck.runChecksText(this);
            } catch (Throwable t) {
                runOnUiThread(() -> fail("Ревизор не смог собраться: " + t));
                return;
            }
            runOnUiThread(() -> {
                AlertDialog d = new AlertDialog.Builder(this)
                        .setTitle("Ревизор")
                        .setMessage(report)
                        .setPositiveButton("Скопировать", (dd, w) -> {
                            ClipboardManager cm =
                                    (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                            if (cm != null) {
                                ClipData clip = ClipData.newPlainText("SelfCheck", report);
                                if (Build.VERSION.SDK_INT >= 33) {
                                    try {
                                        Intent ex = new Intent();
                                        ex.putExtra(Intent.EXTRA_IS_SENSITIVE, true);
                                        clip.getDescription().setExtras(ex.getExtras());
                                    } catch (Throwable ignored) {}
                                }
                                cm.setPrimaryClip(clip);
                            }
                        })
                        .setNegativeButton("Закрыть", null)
                        .create();
                d.show();
            });
        });
    }

    private SharedPreferences getPrefs() { return getSharedPreferences("settings", MODE_PRIVATE); }

    private void setStatus(String s) { runOnUiThread(() -> status.setText("Статус: " + s)); }

    private void log(String s) {
        LogStore.add(this, s);
        String line = String.format(Locale.US, "%tT  %s\n", new Date(), s);
        runOnUiThread(() -> logView.append(line));
    }

    private void fail(String msg) {
        setStatus("ОШИБКА");
        log("ОШИБКА: " + msg);
    }

    private void showDeviceChooser(Map<String, BluetoothDevice> found) {
        if (found.isEmpty()) { fail("BLE-устройства не найдены. Попробуйте ввести MAC вручную."); return; }
        List<String> keys = new ArrayList<>(found.keySet());
        ArrayAdapter<String> arr = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, keys);
        new AlertDialog.Builder(this)
                .setTitle("Выберите часы (сохранятся для автосинка)")
                .setAdapter(arr, (d, which) -> {
                    BluetoothDevice dev = found.get(keys.get(which));
                    String addr = SyncEngine.safeAddress(dev);
                    // Поле на экране пустое и неактивное — адрес уходит только
                    // в настройки, откуда его берёт синк.
                    getPrefs().edit().putString("last_mac", addr).apply();
                    SyncEngine.addSavedMac(this, addr);
                    log("Выбрано и сохранено: " + keys.get(which));
                    setStatus("Выбрано");
                })
                .show();
    }

    private void syncNow() {
        // Поле MAC на экране неактивно: адрес берём из сохранённого last_mac.
        String mac = getPrefs().getString("last_mac", "");
        if (mac.length() != 17) {
            fail("Сначала выберите часы кнопкой «Сканировать / выбрать часы»");
            return;
        }
        if (modeBlocksSync(mac)) return;
        engine.clearQueue();
        engine.queueMac(mac);
        engine.startQueue(false);
    }

    private void syncAll() {
        Set<String> macs = SyncEngine.savedMacs(this);
        if (macs.isEmpty()) { fail("Нет сохранённых часов. Сначала нажмите «Сканировать / выбрать часы»."); return; }
        List<String> queue = new ArrayList<>();
        for (String m : macs) {
            String mode = watchMode(m);
            if ("pause".equals(mode)) log("Часы " + m + " на паузе — пропущены");
            else if ("night".equals(mode)) log("Часы " + m + " за стеной (только ночью) — пропущены");
            else queue.add(m);
        }
        if (queue.isEmpty()) { fail("Все часы вне очереди (пауза или «за стеной»)"); return; }
        engine.clearQueue();
        for (String m : queue) engine.queueMac(m);
        log("Синхронизация " + queue.size() + " час(ов)...");
        engine.startQueue(true);
    }

    private boolean hasPermissions() {
        if (Build.VERSION.SDK_INT >= 31) {
            return checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
                    && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
        }
        return Build.VERSION.SDK_INT < 23 || checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private int dp(int v) { return (int)(v * getResources().getDisplayMetrics().density + 0.5f); }
}
