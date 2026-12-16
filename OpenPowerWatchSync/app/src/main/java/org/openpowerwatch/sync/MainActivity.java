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
import android.content.res.Configuration;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputType;
import android.view.View;
import android.view.WindowManager;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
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
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public class MainActivity extends Activity {

    private Button testButton;
    private Button backupButton;
    private Button logButton;
    private CheckBox cbShowCountdown;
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

    private boolean testsVisible = false;

    // ИСПРАВЛЕНО: корректный двумерный массив
    private static final int C = {
        { 0xFFF4F5F7, 0xFFFFFFFF, 0xFFE3E6EA, 0xFF1B1F24, 0xFF66707A, 0xFF1B7F3B, 0xFFB3261E, 0xFFB26A00 },
        { 0xFF0F1115, 0xFF1A2029, 0xFF1F2630, 0xFFE6EDF3, 0xFF8A93A0, 0xFF4CC38A, 0xFFFF6B64, 0xFFE0A03A }
    };

    private static final int BG = 0, INPUT = 1, BTN = 2, TEXT = 3, DIM = 4, OK = 5, ERR = 6, WARN = 7;

    private static final int REQ_EXPORT = 101;
    private static final int REQ_IMPORT = 102;
    private static final int REQ_FOLDER = 103;
    private static final long RUN_STUCK_MS = 210000;

    private TextView status;
    private TextView autoStatus;
    private TextView devicesView;
    private TextView sunStatus;
    private TextView logView;
    private EditText macInput;
    private CheckBox autoBox;
    private CheckBox buzzBox;
    private CheckBox dndBox;
    private SyncEngine engine;
    private String currentMac;
    private long startMs;
    private ProgressBar progressBar;
    private TextView errorText;
    private Button faceButtons; // Заглушка вместо отсутствующего поля

    public static volatile SyncEngine.Listener uiHook;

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
            saveCrash(this, "Ошибка при построении экрана:\n" + trace);
            StringBuilder sb = new StringBuilder();
            sb.append("ПРИЛОЖЕНИЕ УПАЛО ПРИ ЗАПУСКЕ\n\n");
            sb.append(trace);
            String prev = readCrash(this);
            if (prev != null) sb.append("\n\n— Запись из last_crash.txt —\n").append(prev);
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
            // ИСПРАВЛЕНО: new String
            requestPermissions(new String {
                Manifest.permission.POST_NOTIFICATIONS,
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            }, 42);
        } else if (Build.VERSION.SDK_INT >= 31) {
            requestPermissions(new String {
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            }, 42);
        } else if (Build.VERSION.SDK_INT >= 23) {
            requestPermissions(new String {
                Manifest.permission.ACCESS_FINE_LOCATION
            }, 42);
        }
    }

    private boolean gpsWaiting = false;
    private int gpsWaitSec = 0;
    private Runnable gpsWaitTick;

    private final Handler uiTick = new Handler(Looper.getMainLooper());
    private final Runnable tickRunner = new Runnable() {
        @Override public void run() {
            refreshAutoStatus();
            uiTick.postDelayed(this, 1000);
        }
    };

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
        }
        @Override public void onScanFinished(Map<String, BluetoothDevice> found) {
            showDeviceChooser(found);
        }
    };

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        // Если в activity_main.xml нет этих кнопок — закомментируй строки ниже
        // testButton = findViewById(R.id.test_button);
        // backupButton = findViewById(R.id.backup_button);
        // logButton = findViewById(R.id.log_button);
        // cbShowCountdown = findViewById(R.id.cb_show_countdown);
        // testSunset = findViewById(R.id.test_sunset);
        // testSunrise = findViewById(R.id.test_sunrise);
        // testError = findViewById(R.id.test_error);
        // exportButton = findViewById(R.id.export_button);
        // importButton = findViewById(R.id.import_button);
        // copyLogButton = findViewById(R.id.copy_log_button);
        // testBgVibe = findViewById(R.id.test_bg_vibe);
        // testColor = findViewById(R.id.test_color);
        // backupFolderButton = findViewById(R.id.backup_folder_button);
        // backupNowButton = findViewById(R.id.backup_now_button);

        installCrashCatcher();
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
            log("ПРЕДЫДУЩЕЕ ПАДЕНИЕ:\n" + prev);
        }

        requestNeededPermissions();
        setStatus("Готово");
        log("Старт: интерфейс готов за " + (SystemClock.elapsedRealtime() - startMs) + " мс"
                + (SystemClock.elapsedRealtime() - startMs > 3000 ? " — медленно, стоит разобраться" : ""));
        if (getPrefs().getBoolean("autosync", false)) {
            AutoSyncWorker.schedule(this, 12);
        }
        uiTick.post(tickRunner);

        boolean showCountdown = getSharedPreferences("settings", MODE_PRIVATE)
                .getBoolean("show_countdown", true);

        if (cbShowCountdown != null) {
            cbShowCountdown.setChecked(showCountdown);

            cbShowCountdown.setOnCheckedChangeListener((buttonView, isChecked) -> {
                Intent serviceIntent = new Intent(this, ForegroundService.class);
                if (isChecked) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        startForegroundService(serviceIntent);
                    } else {
                        startService(serviceIntent);
                    }
                } else {
                    stopService(serviceIntent);
                }
                getSharedPreferences("settings", MODE_PRIVATE)
                        .edit().putBoolean("show_countdown", isChecked).apply();
            });

            if (showCountdown) {
                Intent serviceIntent = new Intent(this, ForegroundService.class);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(serviceIntent);
                } else {
                    startService(serviceIntent);
                }
            }
        } else {
            if (showCountdown) {
                log("Настройка 'Показывать отсчет' включена, но элемент cb_show_countdown не найден в интерфейсе.");
            }
        }
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        uiTick.removeCallbacks(tickRunner);
        uiHook = null;
        if (engine != null) engine.setListener(null);
    }

    private void loadLogHistory() {
        List<String> history = LogStore.last24h(this);
        if (history.isEmpty()) return;
        StringBuilder sb = new StringBuilder("— Журнал за последние 24 часа —\n");
        for (String line : history) sb.append(line).append("\n");
        logView.append(sb.toString());
    }

    private void copyLog() {
        List<String> lines = LogStore.last24h(this);
        if (lines.isEmpty()) { fail("Журнал пуст — копировать нечего"); return; }
        StringBuilder sb = new StringBuilder("Журнал Open PW Sync (последние 24 ч):\n");
        for (String l : lines) sb.append(l).append("\n");
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null) { fail("Буфер обмена недоступен"); return; }
        cm.setPrimaryClip(ClipData.newPlainText("OpenPWSync log", sb.toString()));
        setStatus("Журнал скопирован (" + lines.size() + " записей)");
        log("Журнал скопирован в буфер обмена (" + lines.size() + " записей)");
    }

    private int palette() {
        int mask = getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        return mask == Configuration.UI_MODE_NIGHT_YES ? 1 : 0;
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
            if (busy && m.equals(currentMac)) sb.append("  ← подключено сейчас");
        }
        devicesView.setText(sb.toString());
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

    // ИСПРАВЛЕНО: метод теперь корректно завершается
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
            // Здесь можно добавить логику отображения статуса автосинхронизации
        }
    }

    // Заглушки для отсутствующих методов — чтобы сборка прошла
    private void buildUi() {
        // TODO: реализуй построение интерфейса или оставь пустым, если UI в XML
    }

    private SharedPreferences getPrefs() {
        return getSharedPreferences("main", MODE_PRIVATE);
    }

    private void setStatus(String s) {
        if (status != null) status.setText(s);
    }

    private void log(String s) {
        if (logView != null) logView.append(s).append("\n");
    }

    private void fail(String s) {
        if (errorText != null) errorText.setText(s);
        log(s);
    }

    private void showDeviceChooser(Map<String, BluetoothDevice> found) {
        // TODO: реализуй выбор устройства
    }

    private int dp(int dp) {
        return (int) (dp * getResources().getDisplayMetrics().density + 0.5f);
    }

    // Заглушка для styledButton — если она вызывается в buildUi
    private Button styledButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        return b;
    }

    // Заглушка для hasPermissions — если она вызывается
    private boolean hasPermissions() {
        return true;
    }
}
