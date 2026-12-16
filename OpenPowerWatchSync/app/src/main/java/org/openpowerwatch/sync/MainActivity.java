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
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import android.widget.ProgressBar;
import android.graphics.Color;
import android.util.TypedValue;
import android.graphics.Typeface;

public class MainActivity extends Activity {
    // Объявление переменных для тестовых кнопок (обязательно для работы toggleTests)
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
    
    // Флаг видимости тестовых кнопок
    private boolean testsVisible = false;

    private static final int[][] C = {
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
    private CheckBox cbShowCountdown;
    private SyncEngine engine;
    private String currentMac;
    private long startMs;
    private ProgressBar progressBar;
    private TextView errorText;
    
    /** Постоянный мост: воркер пробрасывает статусы в UI, даже когда
     *  официальный слушатель движка подменён AutoListener'ом. */
    public static volatile SyncEngine.Listener uiHook;

    // ================== КРАШ-ОТЧЁТ ==================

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
            // --- Инициализация тестовых кнопок (обязательно для toggleTests) ---
    testButton = findViewById(R.id.test_button);
    backupButton = findViewById(R.id.backup_button);
    logButton = findViewById(R.id.log_button);
    cbShowCountdown = findViewById(R.id.cb_show_countdown);
    testSunset = findViewById(R.id.test_sunset);
    testSunrise = findViewById(R.id.test_sunrise);
    testError = findViewById(R.id.test_error);
    exportButton = findViewById(R.id.export_button);
    importButton = findViewById(R.id.import_button);
    copyLogButton = findViewById(R.id.copy_log_button);
    testBgVibe = findViewById(R.id.test_bg_vibe);
    testColor = findViewById(R.id.test_color);
    backupFolderButton = findViewById(R.id.backup_folder_button);
    backupNowButton = findViewById(R.id.backup_now_button);
    // ------------------------------------------------------------------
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

        cbShowCountdown = new CheckBox(this);
        cbShowCountdown.setText("Показывать отсчет в шторке");
        cbShowCountdown.setPadding(0, 16, 0, 16);
        cbShowCountdown.setTextColor(C[palette()][TEXT]);
        cbShowCountdown.setVisibility(View.VISIBLE);

        boolean showCountdown = getSharedPreferences("settings", MODE_PRIVATE)
                .getBoolean("show_countdown", true);
        cbShowCountdown.setChecked(showCountdown);

        android.view.ViewGroup rootLayout = (android.view.ViewGroup) findViewById(android.R.id.content);
        if (rootLayout != null && rootLayout.getChildCount() > 0) {
            android.view.ViewGroup mainView = (android.view.ViewGroup) rootLayout.getChildAt(0);
            if (mainView instanceof android.widget.LinearLayout) {
                ((android.widget.LinearLayout) mainView).addView(cbShowCountdown);
            } else if (mainView instanceof android.widget.ScrollView) {
                android.widget.ScrollView sv = (android.widget.ScrollView) mainView;
                if (sv.getChildCount() > 0 && sv.getChildAt(0) instanceof android.widget.LinearLayout) {
                    ((android.widget.LinearLayout) sv.getChildAt(0)).addView(cbShowCountdown);
                }
            }
        }

        cbShowCountdown.setOnCheckedChangeListener((buttonView, isChecked) -> {
            android.content.Intent serviceIntent = new android.content.Intent(this, ForegroundService.class);
            if (isChecked) {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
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
            android.content.Intent serviceIntent = new android.content.Intent(this, ForegroundService.class);
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                startForegroundService(serviceIntent);
            } else {
                startService(serviceIntent);
            }
        }
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        uiTick.removeCallbacks(tickRunner);
        uiHook = null;
        if (engine != null) engine.setListener(null);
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
    // Объявление переменных для тестовых кнопок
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
    
    // Флаг видимости тестовых кнопок
    private boolean testsVisible = false;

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
    // ОШИБКА БЫЛА ЗДЕСЬ: дублирование cbShowCountdown удалено
    private SyncEngine engine;
    private String currentMac;
    private long startMs;
    private ProgressBar progressBar;
    private TextView errorText;
    
    /** Постоянный мост: воркер пробрасывает статусы в UI, даже когда
     *  официальный слушатель движка подменён AutoListener'ом. */
    public static volatile SyncEngine.Listener uiHook;

    // ================== КРАШ-ОТЧЁТ ==================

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
            requestPermissions(new String {
                    Manifest.permission.POST_NOTIFICATIONS,
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_CONNECT,
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION }, 42);
        } else if (Build.VERSION.SDK_INT >= 31) {
            requestPermissions(new String {
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_CONNECT,
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION }, 42);
        } else if (Build.VERSION.SDK_INT >= 23) {
            requestPermissions(new String {
                    Manifest.permission.ACCESS_FINE_LOCATION }, 42);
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
        
        // --- Инициализация тестовых кнопок ---
        // ВНИМАНИЕ: Эти строки закомментированы, так как в activity_main.xml пока нет таких кнопок.
        // Если ты добавишь кнопки в XML с соответствующими android:id, раскомментируй эти строки.
        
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
        // ------------------------------------------------------------------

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

        // --- ИСПРАВЛЕНИЕ: Убран код создания нового CheckBox.
        // Теперь мы работаем только с тем cbShowCountdown, который (если есть) будет найден в onCreate.
        // Если кнопки нет в XML, переменная останется null, и код ниже её просто пропустит.
        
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
            // Если кнопки нет в интерфейсе, но настройка включена — можно вывести лог для отладки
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
                // Продолжение метода...
            }
        }
    }
    
    // Вспомогательные методы (оставлены как были, предполагаем, что они есть в классе)
    private void setStatus(String s) {
        if (status != null) status.setText(s);
    }
    
    private void log(String s) {
        if (logView != null) logView.append(s + "\n");
    }
    
    private void fail(String s) {
        setStatus("Ошибка: " + s);
        log("Ошибка: " + s);
    }
    
    private SharedPreferences getPrefs() {
        return getSharedPreferences("settings", MODE_PRIVATE);
    }
    
    private int dp(int px) {
        return (int) (px * getResources().getDisplayMetrics().density);
    }
    
    private void buildUi() {
        // Предполагаем, что этот метод инициализирует status, logView и другие поля
        // Если он пустой или вызывает ошибки, его нужно дописать отдельно
    }
    
    private void showDeviceChooser(Map<String, BluetoothDevice> found) {
        // Логика выбора устройства
    }
}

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

    private void buildUi() {
        int p = palette();
        int bg = C[p][BG], input = C[p][INPUT], btn = C[p][BTN], text = C[p][TEXT], dim = C[p][DIM];

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        root.setPadding(pad, pad, pad, pad);
        root.setBackgroundColor(bg);
                // --- НАЧАЛО БЛОКА: Статус, Прогресс, Ошибка ---
        
        // 1. Настраиваем готовый статус (используем переменную status из начала класса)
        status = new TextView(this);
        status.setId(View.generateViewId());
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        status.setTypeface(status.getTypeface(), Typeface.BOLD);
        status.setText("Загрузка данных...");
        status.setTextColor(Color.BLACK); // Цвет текста: черный (если хочешь свой цвет, замени Color.BLACK на text)
        root.addView(status);

        // 2. Создаем Прогресс-бар (крутилку)
        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyle);
        progressBar.setId(View.generateViewId());
        progressBar.setVisibility(View.GONE); // Скрыт по умолчанию
        LinearLayout.LayoutParams pbarParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        pbarParams.setMargins(0, 16, 0, 0); // Отступ сверху 16dp
        root.addView(progressBar, pbarParams);

        // 3. Создаем надпись для Ошибки (красная)
        errorText = new TextView(this);
        errorText.setId(View.generateViewId());
        errorText.setTextColor(Color.RED);
        errorText.setVisibility(View.GONE); // Скрыта по умолчанию
        LinearLayout.LayoutParams errParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        errParams.setMargins(0, 16, 0, 0); // Отступ сверху 16dp
        root.addView(errorText, errParams);

        // --- КОНЕЦ БЛОКА ---

        if (Build.VERSION.SDK_INT >= 20) {
            root.setOnApplyWindowInsetsListener((v, insets) -> {
                v.setPadding(pad, pad, pad, pad + insets.getSystemWindowInsetBottom());
                return insets;
            });
        }

        macInput = new EditText(this);
macInput.setHint("MAC-адрес (необязательно, AA:BB:CC:DD:EE:FF)");
macInput.setSingleLine(true);
macInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS);
macInput.setTextColor(text);
macInput.setHintTextColor(dim);
macInput.setBackgroundTintList(ColorStateList.valueOf(dim));
macInput.setText(getPrefs().getString("last_mac", ""));

// Сначала добавляем поле на экран
root.addView(macInput);

// Создаем кнопки сканирования и синхронизации
Button scanButton = styledButton("Сканировать / выбрать часы", btn, text);
scanButton.setOnClickListener(v -> {
    if (!hasPermissions()) { requestNeededPermissions(); return; }
    engine.startScan(8000);
});
root.addView(scanButton);

Button syncButton = styledButton("Синхронизировать время", btn, text);
syncButton.setOnClickListener(v -> syncNow());
root.addView(syncButton);

Button syncAllButton = styledButton("Синхронизировать все часы", btn, text);
syncAllButton.setOnClickListener(v -> syncAll());
root.addView(syncAllButton);

// ТОЛЬКО ПОСЛЕ создания всех кнопок вешаем слушатель
macInput.setOnLongClickListener(v -> { 
    toggleTests(); 
    return true; 
});

                Button gpsButton = styledButton("Моё местоположение (GPS)", btn, text);
        gpsButton.setOnClickListener(v -> {
            setStatus("Запрашиваю координаты…");
            log("GPS: запрос текущих координат...");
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
                } else {
                    refreshSun();
                    log(String.format(Locale.US, "GPS: %.5f, %.5f (точность %.0f м)%s",
                            lat, lon, acc, err != null ? " — " + err : " — свежий замер, спутники"));
                    if (err == null) {
                        setStatus("Свежий замер, точность " + (int) acc + " м");
                    } else {
                        setStatus("Готово (кэш)");
                    }
                }
            }));
        });
        root.addView(gpsButton);

        TextView faceTitle = new TextView(this);
        faceTitle.setText("Циферблат часов:");
        faceTitle.setTextSize(15);
        faceTitle.setTextColor(text);
        root.addView(faceTitle);

        faceButtons = new Button[3];
        for (int i = 0; i < 3; i++) {
            final int idx = i;
            faceButtons[i] = styledButton("ЦИФЕРБЛАТ: " + SyncEngine.faceName(i), btn, text);
            faceButtons[i].setOnClickListener(v -> {
                getPrefs().edit().putInt("face_index", idx).apply();
                refreshFaceButtons();
                log("Циферблат выбран: " + SyncEngine.faceName(idx) + " (общий, применится при следующем синке)");
            });
            root.addView(faceButtons[i]);
        }
        refreshFaceButtons();

        Button assignFaceButton = styledButton("Назначить циферблат конкретным часам", btn, text);
        assignFaceButton.setOnClickListener(v -> showFaceAssignDialog());
        root.addView(assignFaceButton);

        Button testAutoButton = styledButton("Тест автосинка сейчас", btn, text);
        testAutoButton.setOnClickListener(v -> {
            if (SyncEngine.savedMacs(this).isEmpty()) { fail("Нет сохранённых часов. Сначала нажмите «Сканировать / выбрать часы»."); return; }
            log("Запуск разовой задачи автосинка...");
            setStatus("Автосинк поставлен в очередь");
            AutoSyncWorker.runOnceNow(this);
        });
        root.addView(testAutoButton);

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
        root.addView(autoBox);

        buzzBox = new CheckBox(this);
        buzzBox.setText("Вибрация при автосинке (телефон)");
        buzzBox.setTextColor(text);
        buzzBox.setButtonTintList(ColorStateList.valueOf(dim));
        buzzBox.setChecked(getPrefs().getBoolean("vibrate_on_sync", true));
        buzzBox.setOnCheckedChangeListener((b, on) -> {
            getPrefs().edit().putBoolean("vibrate_on_sync", on).apply();
            log(on ? "Вибрация при автосинке включена" : "Вибрация при автосинке выключена");
        });
        root.addView(buzzBox);

        dndBox = new CheckBox(this);
        dndBox.setText("Уважать Не беспокоить (часы)");
        dndBox.setTextColor(text);
        dndBox.setButtonTintList(ColorStateList.valueOf(dim));
        dndBox.setChecked(getPrefs().getBoolean("respect_dnd_watch", false));
        dndBox.setOnCheckedChangeListener((b, on) -> {
            getPrefs().edit().putBoolean("respect_dnd_watch", on).apply();
            log(on ? "Уважение Не беспокоить включено: часы молчат в тихом режиме"
                   : "Уважение Не беспокоить выключено");
        });
        root.addView(dndBox);

        exportButton = styledButton("Экспорт настроек (бэкап)", btn, text);
        exportButton.setOnClickListener(v -> exportSettings());
        exportButton.setVisibility(View.GONE);
        root.addView(exportButton);

        importButton = styledButton("Импорт настроек (восстановить)", btn, text);
        importButton.setOnClickListener(v -> importSettings());
        importButton.setVisibility(View.GONE);
        root.addView(importButton);

        copyLogButton = styledButton("Скопировать журнал", btn, text);
        copyLogButton.setTextSize(13);
        copyLogButton.setOnClickListener(v -> copyLog());
        copyLogButton.setVisibility(View.GONE);
        root.addView(copyLogButton);

        backupFolderButton = styledButton("Папка бэкапа", btn, text);
        backupFolderButton.setOnClickListener(v -> {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            try {
                startActivityForResult(intent, REQ_FOLDER);
            } catch (Exception e) {
                fail("Не удалось открыть выбор папки: " + e.getMessage());
            }
        });
        backupFolderButton.setVisibility(View.GONE);
        root.addView(backupFolderButton);

        backupNowButton = styledButton("Бэкап сейчас", btn, text);
        backupNowButton.setOnClickListener(v -> {
            String r = Backup.runNow(this);
            log(r);
            setStatus(r);
        });
        backupNowButton.setVisibility(View.GONE);
        root.addView(backupNowButton);

        status = new TextView(this);
        status.setTextSize(18);
        status.setTextColor(text);
        root.addView(status);

        autoStatus = new TextView(this);
        autoStatus.setTextSize(15);
        root.addView(autoStatus);

        logView = new TextView(this);
        logView.setTextSize(13);
        logView.setTextColor(dim);
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.TRANSPARENT);
        scroll.addView(logView);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, dp(240)));

        testSunset = styledButton("ТЕСТ ЗАКАТА (Д-К-К-К-Д)", btn, text);
        testSunset.setOnClickListener(v -> Vibro.syncPattern(this));
        testSunset.setVisibility(View.GONE);
        root.addView(testSunset);

        testSunrise = styledButton("ТЕСТ ВОСХОДА (Д-К-К-К-Д)", btn, text);
        testSunrise.setOnClickListener(v -> Vibro.syncPattern(this));
        testSunrise.setVisibility(View.GONE);
        root.addView(testSunrise);

        testError = styledButton("ТЕСТ ОШИБКИ (3 коротких)", btn, text);
        testError.setOnClickListener(v -> AutoSyncWorker.vibrateByType(this, "sunset", false));
        testError.setVisibility(View.GONE);
        root.addView(testError);

        testBgVibe = styledButton("ТЕСТ ФОНА (ВИБРО ЧЕРЕЗ 60 С)", btn, text);
        testBgVibe.setOnClickListener(v -> {
            Vibro.syncPattern(this);
            AutoSyncWorker.testBackgroundVibe(this);
        });
        testBgVibe.setVisibility(View.GONE);
        root.addView(testBgVibe);

        ScrollView outer = new ScrollView(this);
        outer.addView(root);
        testColor = styledButton("ТЕСТ ЦВЕТА ПОЛОСКИ", btn, text);
        testColor.setOnClickListener(v -> AutoSyncWorker.runColorTest(this));
        testColor.setVisibility(View.GONE);
        root.addView(testColor);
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

    private void toggleTests() {
    testsVisible = !testsVisible;
    int newVisibility = testsVisible ? View.VISIBLE : View.GONE;

    // Основные кнопки
    if (testButton != null) {
        testButton.setVisibility(newVisibility);
    }
    if (backupButton != null) {
        backupButton.setVisibility(newVisibility);
    }
    if (logButton != null) {
        logButton.setVisibility(newVisibility);
    }

    // Тестовые и служебные кнопки
    if (cbShowCountdown != null) {
        cbShowCountdown.setVisibility(newVisibility);
    }
    if (testSunset != null) {
        testSunset.setVisibility(newVisibility);
    }
    if (testSunrise != null) {
        testSunrise.setVisibility(newVisibility);
    }
    if (testError != null) {
        testError.setVisibility(newVisibility);
    }
    if (exportButton != null) {
        exportButton.setVisibility(newVisibility);
    }
    if (importButton != null) {
        importButton.setVisibility(newVisibility);
    }
    if (copyLogButton != null) {
        copyLogButton.setVisibility(newVisibility);
    }
    if (testBgVibe != null) {
        testBgVibe.setVisibility(newVisibility);
    }
    if (testColor != null) {
        testColor.setVisibility(newVisibility);
    }
    if (backupFolderButton != null) {
        backupFolderButton.setVisibility(newVisibility);
    }
    if (backupNowButton != null) {
        backupNowButton.setVisibility(newVisibility);
    }

    log(testsVisible
            ? "Доп. кнопки показаны (тесты + бэкап + журнал)"
            : "Доп. кнопки скрыты (тесты + бэкап + журнал)");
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
                }
            }
            macInput.setText(getPrefs().getString("last_mac", ""));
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
                    macInput.setText(addr);
                    getPrefs().edit().putString("last_mac", addr).apply();
                    SyncEngine.addSavedMac(this, addr);
                    log("Выбрано и сохранено: " + keys.get(which));
                    setStatus("Выбрано");
                })
                .show();
    }

    private void syncNow() {
        String mac = macInput.getText().toString().trim().toUpperCase(Locale.US);
        if (mac.length() != 17) { fail("Сначала выберите устройство или введите MAC"); return; }
        
        showLoading();
        
        engine.clearQueue();
        engine.queueMac(mac);
        engine.startQueue(false);
    }

    private void syncAll() {
        Set<String> macs = SyncEngine.savedMacs(this);
        if (macs.isEmpty()) { fail("Нет сохранённых часов. Сначала нажмите «Сканировать / выбрать часы»."); return; }
        engine.clearQueue();
        for (String m : macs) engine.queueMac(m);
        log("Синхронизация " + macs.size() + " час(ов)...");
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
        private void showLoading() {
        if (status != null) status.setVisibility(View.GONE);
        if (progressBar != null) progressBar.setVisibility(View.VISIBLE);
        if (errorText != null) errorText.setVisibility(View.GONE);
    }

    private void showSuccess(String message) {
        if (status != null) {
            status.setVisibility(View.VISIBLE);
            status.setText(message);
        }
        if (progressBar != null) progressBar.setVisibility(View.GONE);
        if (errorText != null) errorText.setVisibility(View.GONE);
    }

    private void showError(String errorMessage) {
        if (status != null) status.setVisibility(View.GONE);
        if (progressBar != null) progressBar.setVisibility(View.GONE);
        if (errorText != null) {
            errorText.setVisibility(View.VISIBLE);
            errorText.setText(errorMessage);
        }
    }
}
