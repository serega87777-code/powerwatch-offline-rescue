package org.openpowerwatch.sync;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothDevice;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

public class MainActivity extends Activity {

    private EditText macInput;
    private TextView statusView, autoStatus, logView, devicesView;
    private CheckBox autoBox, vibroBox;
    private Button scanButton, syncButton, syncAllButton, testButton, clearButton;
    private SyncEngine engine;
    private String currentMac;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private boolean ticking = false;

    private static final String DEFAULT_MAC = "0C:F3:EE:00:F0:56";
    private static final int REQ_PERM = 1001;
    private static final int REQ_BACKUP = 2001;
    private static final int REQ_RESTORE = 2002;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        engine = new SyncEngine(this, engineListener);
        buildUi();
        requestNeededPermissions();
        macInput.setText(getPrefs().getString("last_mac", DEFAULT_MAC));
        refreshAutoStatus();
        AutoSyncScheduler.schedule(this, getPrefs().getBoolean("autosync", false));
        AutoSyncScheduler.watchdog(this);
        startTicker();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        ticking = false;
        if (engine != null) engine.shutdown();
    }

    private final SyncEngine.Listener engineListener = new SyncEngine.Listener() {
        @Override public void onStatus(String s) {
            if (s != null && s.startsWith("Connecting to")) {
                String mac = s.substring("Connecting to".length()).trim();
                int sp = mac.indexOf(' ');
                if (sp > 0) mac = mac.substring(0, sp);
                currentMac = mac;
                refreshDevices();
            }
            setStatus(s);
        }
        @Override public void onSyncResult(boolean anyOk) {
            currentMac = null;
            refreshDevices();
            log("Результат: " + (anyOk ? "ОК" : "ОШИБКА"));
        }
        @Override public void onLog(String s) { log(s); }
        @Override public void onScanFinished(Map<String, BluetoothDevice> found) { showDeviceChooser(found); }
    };

    // ---------- Экран ----------

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        root.setPadding(pad, dp(8), pad, dp(12));
        scroll.addView(root);
        setContentView(scroll);

        macInput = new EditText(this);
        macInput.setHint("MAC-адрес часов");
        macInput.setTextSize(18);
        macInput.setSingleLine(true);
        macInput.setTypeface(android.graphics.Typeface.MONOSPACE);
        macInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS);
        root.addView(macInput);

        scanButton = mkButton("СКАНИРОВАТЬ / ВЫБРАТЬ ЧАСЫ");
        scanButton.setOnClickListener(v -> {
            if (!hasPermissions()) { requestNeededPermissions(); return; }
            engine.scan();
        });
        root.addView(scanButton);

        syncButton = mkButton("СИНХРОНИЗИРОВАТЬ ВРЕМЯ");
        syncButton.setOnClickListener(v -> syncNow());
        root.addView(syncButton);

        syncAllButton = mkButton("СИНХРОНИЗИРОВАТЬ ВСЕ ЧАСЫ");
        syncAllButton.setOnClickListener(v -> syncAll());
        root.addView(syncAllButton);

        testButton = mkButton("ТЕСТ АВТОСИНКА СЕЙЧАС");
        testButton.setOnClickListener(v -> {
            log("Запуск разовой задачи автосинка...");
            AutoSyncTask.runNow(this, engine);
        });
        root.addView(testButton);

        clearButton = mkButton("ОЧИСТИТЬ СПИСОК ЧАСОВ");
        clearButton.setOnClickListener(v -> new AlertDialog.Builder(this)
                .setTitle("Очистить список часов?")
                .setMessage("Автосинк после этого не будет находить часы, пока вы их заново не выберете.")
                .setPositiveButton("Очистить", (d, w) -> {
                    SyncEngine.clearSavedMacs(this);
                    currentMac = null;
                    refreshDevices();
                    log("Список часов очищен");
                })
                .setNegativeButton("Отмена", null)
                .show());
        root.addView(clearButton);

        devicesView = new TextView(this);
        devicesView.setTextSize(15);
        devicesView.setTextColor(0xFF8A8A8A);
        root.addView(devicesView);

        autoBox = new CheckBox(this);
        autoBox.setText("Автосинк каждые 12 часов");
        autoBox.setTextSize(16);
        autoBox.setOnCheckedChangeListener((b, on) -> {
            getPrefs().edit().putBoolean("autosync", on).apply();
            AutoSyncScheduler.schedule(this, on);
            log("Автосинк " + (on ? "включен" : "выключен"));
        });
        root.addView(autoBox);

        vibroBox = new CheckBox(this);
        vibroBox.setText("Вибрация при автосинке (телефон)");
        vibroBox.setTextSize(16);
        vibroBox.setOnCheckedChangeListener((b, on) -> {
            getPrefs().edit().putBoolean("vibrate_on_sync", on).apply();
            log("Вибрация при автосинке: " + (on ? "вкл" : "выкл"));
        });
        root.addView(vibroBox);

        statusView = new TextView(this);
        statusView.setTextSize(18);
        statusView.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        statusView.setPadding(0, dp(12), 0, 0);
        statusView.setOnLongClickListener(v -> {
            saveBackup();
            return true;
        });
        root.addView(statusView);

        autoStatus = new TextView(this);
        autoStatus.setTextSize(16);
        autoStatus.setOnLongClickListener(v -> {
            restoreBackup();
            return true;
        });
        root.addView(autoStatus);

        logView = new TextView(this);
        logView.setTextSize(13);
        logView.setTextColor(0xFF606060);
        logView.setTypeface(android.graphics.Typeface.MONOSPACE);
        logView.setPadding(0, dp(10), 0, dp(20));
        root.addView(logView);

        SharedPreferences p = getPrefs();
        autoBox.setChecked(p.getBoolean("autosync", false));
        vibroBox.setChecked(p.getBoolean("vibrate_on_sync", true));
        refreshDevices();
    }

    private void startTicker() {
        if (ticking) return;
        ticking = true;
        ui.postDelayed(new Runnable() {
            @Override public void run() {
                if (!ticking) return;
                refreshAutoStatus();
                ui.postDelayed(this, 1000);
            }
        }, 1000);
    }

    private void refreshAutoStatus() {
        if (autoStatus == null) return;
        refreshDevices();
        long t = getPrefs().getLong("last_sync_time", 0L);
        if (t == 0L) {
            autoStatus.setText("Автосинк: ещё не запускался");
            autoStatus.setTextColor(0xFF8A8A8A);
            return;
        }
        String when = new SimpleDateFormat("dd.MM HH:mm", Locale.US).format(new Date(t));
        int ok = getPrefs().getInt("last_sync_ok", -1);
        if (ok == 1) {
            autoStatus.setText("Автосинк: " + when + " — успех");
            autoStatus.setTextColor(0xFF1B7A2F);
        } else if (ok == 2) {
            autoStatus.setText("Автосинк: " + when + " — частично (не все часы найдены)");
            autoStatus.setTextColor(0xFFB26A00);
        } else {
            autoStatus.setText("Автосинк: " + when + " — ошибка");
            autoStatus.setTextColor(0xFFB00020);
        }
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
            if (busy && m.equals(currentMac)) sb.append("  ← подключено сейчас");
        }
        devicesView.setText(sb.toString());
    }

    // ---------- Действия ----------

    private void syncNow() {
        String mac = macInput.getText().toString().trim();
        if (mac.length() != 17) { fail("Сначала выберите часы"); return; }
        getPrefs().edit().putString("last_mac", mac).apply();
        engine.clearQueue();
        engine.queueMac(mac);
        engine.startQueue(false);
    }

    private void syncAll() {
        Set<String> macs = SyncEngine.savedMacs(this);
        if (macs.isEmpty()) { fail("Нет сохранённых часов"); return; }
        engine.clearQueue();
        for (String m : macs) engine.queueMac(m);
        log("Синхронизация " + macs.size() + " час(ов)...");
        engine.startQueue(true);
    }

    private void saveBackup() {
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("application/json");
        i.putExtra(Intent.EXTRA_TITLE, "powerwatch_backup.json");
        try {
            startActivityForResult(Intent.createChooser(i, "Сохранить бэкап"), REQ_BACKUP);
        } catch (Exception e) {
            fail("Не удалось открыть выбор файла: " + e.getMessage());
        }
    }

    private void restoreBackup() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        try {
            startActivityForResult(Intent.createChooser(i, "Открыть бэкап"), REQ_RESTORE);
        } catch (Exception e) {
            fail("Не удалось открыть выбор файла: " + e.getMessage());
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) return;
        if (requestCode == REQ_BACKUP) writeBackup(data.getData());
        else if (requestCode == REQ_RESTORE) readBackup(data.getData());
    }

    private void writeBackup(android.net.Uri uri) {
        try {
            JSONArray macs = new JSONArray();
            for (String m : SyncEngine.savedMacs(this)) macs.put(m);

            JSONObject prefs = new JSONObject();
            prefs.put("autosync", getPrefs().getBoolean("autosync", false));
            prefs.put("vibrate_on_sync", getPrefs().getBoolean("vibrate_on_sync", true));
            String lastMac = getPrefs().getString("last_mac", "");
            if (!lastMac.isEmpty()) prefs.put("last_mac", lastMac);

            JSONObject root = new JSONObject();
            root.put("prefs", prefs);
            root.put("macs", macs);

            OutputStream out = getContentResolver().openOutputStream(uri);
            if (out == null) { fail("Не удалось открыть файл для записи"); return; }
            out.write(root.toString(2).getBytes(StandardCharsets.UTF_8));
            out.close();
            log("Бэкап сохранен: " + macs.length() + " час(ов), автосинк=" + getPrefs().getBoolean("autosync", false));
            setStatus("Бэкап сохранён");
        } catch (Exception e) {
            fail("Ошибка записи бэкапа: " + e.getMessage());
        }
    }

    private void readBackup(android.net.Uri uri) {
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
                if (prefs.has("last_mac")) ed.putString("last_mac", prefs.optString("last_mac", ""));
                ed.apply();
            }

            macInput.setText(getPrefs().getString("last_mac", ""));
            vibroBox.setChecked(getPrefs().getBoolean("vibrate_on_sync", true));
            autoBox.setChecked(getPrefs().getBoolean("autosync", false));
            refreshDevices();
            AutoSyncScheduler.schedule(this, getPrefs().getBoolean("autosync", false));

            log("Настройки восстановлены: " + count + " час(ов), автосинк=" + getPrefs().getBoolean("autosync", false));
            setStatus("Восстановлено");
        } catch (Exception e) {
            fail("Ошибка чтения бэкапа: " + e.getMessage());
        }
    }

    private void showDeviceChooser(Map<String, BluetoothDevice> found) {
        if (found.isEmpty()) { fail("BLE-устройства не найдены. Попробуйте ввести MAC вручную."); return; }
        List<String> keys = new ArrayList<>(found.keySet());
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, keys);
        new AlertDialog.Builder(this)
                .setTitle("Выберите часы (сохранится для автосинка)")
                .setSingleChoiceItems(adapter, -1, (d, which) -> {
                    d.dismiss();
                    String name = keys.get(which);
                    String addr = found.get(name).getAddress();
                    macInput.setText(addr);
                    getPrefs().edit().putString("last_mac", addr).apply();
                    SyncEngine.addSavedMac(this, addr);
                    refreshDevices();
                    log("Выбрано и сохранено: " + name + " (" + addr + ")");
                    setStatus("Выбрано");
                })
                .setNegativeButton("Отмена", null)
                .show();
    }

    // ---------- Общая логика ----------

    private SharedPreferences getPrefs() { return getSharedPreferences("settings", MODE_PRIVATE); }

    private void setStatus(String s) { runOnUiThread(() -> statusView.setText("Статус: " + s)); }

    private void log(String s) {
        String line = String.format(Locale.US, "%1$tT  %s\n", new Date(), s);
        runOnUiThread(() -> logView.append(line));
    }

    private void fail(String msg) {
        setStatus("ОШИБКА");
        log("ОШИБКА: " + msg);
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
    }

    private boolean hasPermissions() {
        if (Build.VERSION.SDK_INT >= 31) {
            return checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == 0
                    && checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == 0;
        }
        return Build.VERSION.SDK_INT < 23 || checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == 0;
    }

    private void requestNeededPermissions() {
        if (Build.VERSION.SDK_INT >= 31) {
            requestPermissions(new String[] { Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN }, REQ_PERM);
        } else if (Build.VERSION.SDK_INT >= 23) {
            requestPermissions(new String[] { Manifest.permission.ACCESS_FINE_LOCATION }, REQ_PERM);
        }
    }

    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density); }

    private Button mkButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(8);
        b.setLayoutParams(lp);
        return b;
    }
}
