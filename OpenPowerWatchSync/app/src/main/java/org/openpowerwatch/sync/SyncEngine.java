package org.openpowerwatch.sync;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.text.TextUtils;
import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.TimeZone;
import java.util.UUID;

public class SyncEngine {

    public interface Listener {
        void onStatus(String s);
        void onLog(String s);
        void onSyncResult(boolean allOk);
        void onScanFinished(Map<String, BluetoothDevice> found);
    }

    private static final UUID SERVICE_UUID = UUID.fromString("00002760-08c2-11e1-9073-0e8ac72e1011");
    private static final UUID NOTIFY_UUID = UUID.fromString("00002760-08c2-11e1-9073-0e8ac72e0012");
    private static final UUID PWX_WRITE_UUID = UUID.fromString("00002760-08c2-11e1-9073-0e8ac72e0013");
    private static final UUID CLASSIC_WRITE_UUID = UUID.fromString("00002760-08c2-11e1-9073-0e8ac72e0011");
    private static final UUID CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    // Стандартная служба батареи BLE (0x180F / 0x2A19). У PowerWatch её нет —
    // заряд ищем читаемыми характеристиками всех служб + протокольными запросами.
    private static final UUID BATT_SERVICE_UUID = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb");
    private static final UUID BATT_CHAR_UUID = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb");

    private static final byte[] HEADER = new byte[] {
            0x14, 0x00, 0x01, 0x00, 0x00, 0x64, 0x00, 0x00,
            0x00, (byte) 0xCA, (byte) 0xC6, (byte) 0x88, (byte) 0x99, 0x00, 0x00, 0x00,
            (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xA9, 0x4C, (byte) 0xA7, 0x21
    };

    // Циферблаты: 84 01 20 00 = DEFAULT, 84 01 20 01 = STRIPPED, 84 01 20 02 = SPLIT
    public static final String[] FACE_NAMES = { "DEFAULT", "SPLIT", "STRIPPED" };
    private static final byte[] FACE_BYTES = { 0x00, 0x02, 0x01 };

        // Кандидаты на "запрос статуса/заряда". Отправляются ТОЛЬКО при ручном синке.
    // 84 12 — запрос activity/goal-related values (цели, шаги) — главный для звёздочки.
    private static final byte[][] QUERY_PROBES = {
            {(byte)0x84, 0x12},
            {(byte)0x84, 0x10},
            {(byte)0x84, 0x11},
            {(byte)0x84, 0x13},
            {(byte)0x84, 0x02},
            {(byte)0x84, 0x03},
            {(byte)0x84, 0x04},
            {(byte)0x84, 0x05},
            {(byte)0x84, 0x1F},
            {(byte)0x84, 0x20},
            {(byte)0x81, 0x02},
            {(byte)0x81, 0x03},
            {(byte)0x81, 0x04},
    };

    private static final String KEY_MACS = "sync_macs";
    private static SyncEngine instance;

    // Настройки вибро-звонка: пауза между импульсами/запросами (мс)
    private static final long PAUSE_MS = 750;
    private static final byte[] PAUSE = new byte[0];

    public static synchronized SyncEngine get(Context context) {
        if (instance == null) instance = new SyncEngine(context.getApplicationContext());
        return instance;
    }

    private final Context context;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private volatile Listener listener;

    private final Queue<byte[]> pendingWrites = new ArrayDeque<>();
    private final List<byte[]> pendingChunks = new ArrayList<>();
    private final Queue<String> macQueue = new ArrayDeque<>();
    private final Map<String, BluetoothDevice> found = new LinkedHashMap<>();
    private final ArrayDeque<BluetoothGattCharacteristic> probeQueue = new ArrayDeque<>();

    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic writeChar;
    private boolean writeInProgress = false;
    private boolean busy = false;
    private boolean macDone = true;
    private boolean autoMode = false;
    private int okCount = 0;
    private int failCount = 0;
    private String currentMac = "";
    private Runnable watchdog = null;
    private boolean scanning = false;
    private int serviceRetries = 0;

    // Заряд батареи
    private BluetoothGattCharacteristic battChar = null;
    private boolean battReadDone = false;
    private boolean queriesSent = false;
    private int queryLeft = 0;

    private volatile byte[] queuedVibePayload = null;
    private volatile int vibeRepeat = 1;

    private SyncEngine(Context c) { this.context = c; }

    public synchronized void setListener(Listener l) { this.listener = l; }
    public synchronized Listener getListener() { return this.listener; }
    public synchronized boolean isBusy() { return busy; }
        // ---------- Crash Guard: сохранение причины падения ----------
    public static void installCrashGuard(Context c) {
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            try {
                java.io.StringWriter sw = new java.io.StringWriter();
                e.printStackTrace(new java.io.PrintWriter(sw));
                String trace = e.getClass().getName() + ": " + e.getMessage() + "\n\n" + sw;
                prefs(c).edit().putString("last_crash", trace).apply();
                try {
                    android.widget.Toast.makeText(c,
                            "Краш сохранён: " + e.getClass().getSimpleName(),
                            android.widget.Toast.LENGTH_LONG).show();
                } catch (Exception ignored) {}
            } catch (Exception ignored) {}
            if (prev != null) prev.uncaughtException(t, e);
        });
    }

    public static String lastCrash(Context c) {
        return prefs(c).getString("last_crash", null);
    }

    public static void clearLastCrash(Context c) { prefs(c).edit().remove("last_crash").apply(); }

    private static SharedPreferences prefs(Context c) { return c.getSharedPreferences("settings", Context.MODE_PRIVATE); }

    public static Set<String> savedMacs(Context c) {
        Set<String> out = new LinkedHashSet<>();
        for (String m : prefs(c).getString(KEY_MACS, "").split("\\|")) {
            if (m != null && m.trim().length() == 17) out.add(m.trim().toUpperCase(Locale.US));
        }
        return out;
    }

    public static void addSavedMac(Context c, String mac) {
        if (mac == null || mac.trim().length() != 17) return;
        Set<String> s = savedMacs(c);
        s.add(mac.trim().toUpperCase(Locale.US));
        prefs(c).edit().putString(KEY_MACS, TextUtils.join("|", s)).apply();
    }

    public static void clearSavedMacs(Context c) { prefs(c).edit().remove(KEY_MACS).apply(); }

    // ---- Циферблаты: общая настройка и персональная по MAC ----
    public static int globalFaceIndex(Context c) { return prefs(c).getInt("face_index", 1); }

    public static void setGlobalFace(Context c, int idx) {
        if (idx < 0 || idx >= FACE_NAMES.length) return;
        prefs(c).edit().putInt("face_index", idx).apply();
    }

    public static int faceIndexFor(Context c, String mac) {
        if (mac != null && mac.trim().length() == 17) {
            int v = prefs(c).getInt("face_" + mac.trim().toUpperCase(Locale.US), -1);
            if (v >= 0 && v < FACE_NAMES.length) return v;
        }
        return globalFaceIndex(c);
    }

    public static void setFaceFor(Context c, String mac, int idx) {
        if (mac == null || mac.trim().length() != 17) return;
        if (idx < 0 || idx >= FACE_NAMES.length) return;
        prefs(c).edit().putInt("face_" + mac.trim().toUpperCase(Locale.US), idx).apply();
    }

    public static void clearFaceFor(Context c, String mac) {
        if (mac == null || mac.trim().length() != 17) return;
        prefs(c).edit().remove("face_" + mac.trim().toUpperCase(Locale.US)).apply();
    }

    // ---- Режим «только время»: часы синхронизируются по времени,
    //      но циферблат, кадры настройки и вибрации на них не отправляются ----
    public static boolean isTimeOnlyMac(Context c, String mac) {
        if (mac == null || mac.trim().length() != 17) return false;
        return prefs(c).getBoolean("time_only_" + mac.trim().toUpperCase(Locale.US), false);
    }

    public static void setTimeOnly(Context c, String mac, boolean v) {
        if (mac == null || mac.trim().length() != 17) return;
        prefs(c).edit().putBoolean("time_only_" + mac.trim().toUpperCase(Locale.US), v).apply();
    }

    public static String faceName(int idx) {
        return (idx >= 0 && idx < FACE_NAMES.length) ? FACE_NAMES[idx] : FACE_NAMES[0];
    }

    // Хранение последнего прочитанного заряда (для интерфейса)
    public static int lastBattFor(Context c, String mac) {
        if (mac == null || mac.trim().length() != 17) return -1;
        return prefs(c).getInt("batt_" + mac.trim().toUpperCase(Locale.US), -1);
    }

    private void emitStatus(final String s) {
        handler.post(() -> { try { Listener l = listener; if (l != null) l.onStatus(s); } catch (Exception ignored) {} });
    }

    // Фон: если слушателя нет (приложение в фоне, приёмник будильника) —
    // строка всё равно попадает в журнал, а не умирает молча.
    private void emitLog(final String s) {
        handler.post(() -> {
            try {
                Listener l = listener;
                if (l != null) l.onLog(s);
                else LogStore.add(context, s);
            } catch (Exception ignored) {}
        });
    }

    @SuppressLint("MissingPermission")
    public void startScan(long ms) {
        BluetoothManager bm = (BluetoothManager) context.getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter adapter = bm == null ? null : bm.getAdapter();
        if (adapter == null || !adapter.isEnabled()) { emitStatus("ERROR: Bluetooth is off"); return; }
        if (scanning) return;
        found.clear();
        BluetoothLeScanner scanner = adapter.getBluetoothLeScanner();
        if (scanner == null) { emitStatus("ERROR: BLE scanner not available"); return; }
        final ScanCallback cb = new ScanCallback() {
            @Override public void onScanResult(int callbackType, ScanResult result) {
                BluetoothDevice d = result.getDevice();
                if (d == null) return;
                String key = safeAddress(d) + "  " + safeName(d);
                if (!found.containsKey(key)) {
                    found.put(key, d);
                    emitLog("Found: " + key);
                }
            }
        };
        scanning = true;
        emitStatus("Scanning...");
        emitLog("Scanning for " + (ms / 1000) + " seconds...");
        try { scanner.startScan(cb); } catch (Exception e) { scanning = false; emitStatus("ERROR: scan failed"); return; }
        handler.postDelayed(() -> {
            if (!scanning) return;
            scanning = false;
            try { scanner.stopScan(cb); } catch (Exception ignored) {}
            Listener l = listener;
            if (l != null) l.onScanFinished(new LinkedHashMap<>(found));
        }, ms);
    }

    public void clearQueue() { macQueue.clear(); }
    public void queueMac(String mac) {
        if (mac != null && mac.trim().length() == 17) macQueue.add(mac.trim().toUpperCase(Locale.US));
    }

    public synchronized void queueVibe(byte[] payload) {
        queueVibe(payload, 15);
    }

    public synchronized void queueVibe(byte[] payload, int times) {
        queuedVibePayload = payload;
        vibeRepeat = Math.max(1, times);
    }

    public void startQueue(boolean auto) {
        handler.post(() -> {
            if (busy) { emitLog("Busy — another sync is running"); return; }
            if (macQueue.isEmpty()) { emitStatus("Nothing to sync"); return; }
            busy = true;
            autoMode = auto;
            okCount = 0;
            failCount = 0;
            processNext();
        });
    }

    private void processNext() {
        String mac = macQueue.poll();
        if (mac == null) { finishQueue(); return; }
        startMac(mac);
    }

    @SuppressLint("MissingPermission")
    private void startMac(String mac) {
        macDone = false;
        currentMac = mac;
        serviceRetries = 0;
        battReadDone = false;
        battChar = null;
        queriesSent = false;
        queryLeft = 0;
        closeGatt();
        BluetoothManager bm = (BluetoothManager) context.getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter adapter = bm == null ? null : bm.getAdapter();
        if (adapter == null || !adapter.isEnabled()) { failCurrent("Bluetooth is off"); return; }
        BluetoothDevice device;
        try { device = adapter.getRemoteDevice(mac); } catch (IllegalArgumentException e) { failCurrent("Bad MAC " + mac); return; }
        pendingWrites.clear();
        pendingChunks.clear();
        probeQueue.clear();
        writeInProgress = false;
        emitStatus("Connecting " + mac + " ...");
        emitLog("Connecting to " + mac + " ...");
        watchdog = () -> { if (!macDone) failCurrent("Timeout: " + mac); };
        handler.postDelayed(watchdog, 20000);
        try { gatt = device.connectGatt(context, false, gattCb); } catch (Exception e) { failCurrent("connectGatt failed: " + e.getMessage()); }
    }

    @SuppressLint("MissingPermission")
    private void connectAgain() {
        BluetoothManager bm = (BluetoothManager) context.getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter adapter = bm == null ? null : bm.getAdapter();
        if (adapter == null || !adapter.isEnabled()) { failCurrent("Bluetooth is off"); return; }
        BluetoothDevice device;
        try { device = adapter.getRemoteDevice(currentMac); } catch (IllegalArgumentException e) { failCurrent("Bad MAC " + currentMac); return; }
        emitLog("Retrying connect " + currentMac + " ...");
        try { gatt = device.connectGatt(context, false, gattCb); } catch (Exception e) { failCurrent("connectGatt failed: " + e.getMessage()); }
    }

            private void failCurrent(String why) {
    handler.post(() -> {
        if (macDone) return;
        macDone = true;
        cancelWatchdog();
        vibrate(150, 2);
        closeGatt();

        // Повтор для CC:04: одна дополнительная попытка
        if (currentMac != null
                && currentMac.equalsIgnoreCase("0C:F3:EE:20:CC:04")
                && serviceRetries == 0) {
            serviceRetries = 1;
            emitLog("RETRY CC:04 через 2 сек...");
            handler.postDelayed(() -> { macDone = false; connectAgain(); }, 2000);
            return;
        }

        failCount++;
        emitStatus("ERROR: " + why);
        emitLog("FAIL " + currentMac + ": " + why);
        handler.postDelayed(this::processNext, 5000);
        });
    }

    private void completeCurrent() {
        handler.post(() -> {
            if (macDone) return;
            macDone = true;
            cancelWatchdog();
            okCount++;
            emitLog("SYNC OK: " + currentMac);
            emitStatus("Synced " + currentMac);
            vibrate(300, 0);
            closeGatt();
            handler.postDelayed(this::processNext, 1500);
        });
    }

    private void finishQueue() {
        handler.post(() -> {
            busy = false;
            queuedVibePayload = null;
            boolean allOk = okCount > 0 && failCount == 0;
            String status;
            if (okCount == 0) status = "ERROR: no watch synced (" + failCount + " fail)";
            else if (failCount > 0) status = "PARTIAL: " + okCount + " ok, " + failCount + " fail";
            else status = "Sync OK (" + okCount + " ok, 0 fail)";
            emitStatus(status);
            handler.post(() -> {
                try { Listener l = listener; if (l != null) l.onSyncResult(allOk); } catch (Exception ignored) {}
            });
        });
    }

    private void cancelWatchdog() {
        if (watchdog != null) { handler.removeCallbacks(watchdog); watchdog = null; }
    }
    private void pokeWatchdog() {
    cancelWatchdog();
    watchdog = () -> { if (!macDone) failCurrent("Timeout: " + currentMac); };
    handler.postDelayed(watchdog, 20000);
    }

    @SuppressLint("MissingPermission")
    private void closeGatt() {
        if (gatt != null) { try { gatt.close(); } catch (Exception ignored) {} gatt = null; }
        writeChar = null;
        battChar = null;
        probeQueue.clear();
    }

    public void shutdown() { closeGatt(); }

    private final BluetoothGattCallback gattCb = new BluetoothGattCallback() {
        @Override public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                emitLog("Connected. Waiting before discovery...");
                handler.postDelayed(() -> {
                    if (macDone) return;
                    try { g.discoverServices(); } catch (Exception e) { failCurrent("discoverServices failed"); }
                }, 800);
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                if (!macDone) failCurrent("Disconnected, status=" + status);
            }
        }

        @SuppressLint("MissingPermission")
        @Override public void onServicesDiscovered(BluetoothGatt g, int status) {
            if (status != BluetoothGatt.GATT_SUCCESS) { failCurrent("Service discovery failed: " + status); return; }
            BluetoothGattService svc = g.getService(SERVICE_UUID);
            if (svc == null) {
                if (serviceRetries < 1) {
                    serviceRetries++;
                    emitLog("PowerWatch service not found — retrying...");
                    closeGatt();
                    handler.postDelayed(() -> { if (!macDone) connectAgain(); }, 600);
                    return;
                }
                failCurrent("PowerWatch service not found");
                return;
            }
            BluetoothGattCharacteristic notify = svc.getCharacteristic(NOTIFY_UUID);
            writeChar = svc.getCharacteristic(PWX_WRITE_UUID);
            if (writeChar == null) writeChar = svc.getCharacteristic(CLASSIC_WRITE_UUID);
            if (writeChar == null) { failCurrent("Write characteristic not found"); return; }
            emitLog("Using write characteristic: " + writeChar.getUuid());

            // Диагностика: все службы устройства
            StringBuilder svcSb = new StringBuilder();
            for (BluetoothGattService s : g.getServices()) svcSb.append(uuidShort(s.getUuid())).append(' ');
            emitLog("Discovered services: " + svcSb.toString().trim());

            // Стандартная служба батареи (0x180F / 0x2A19)
            BluetoothGattService battSvc = g.getService(BATT_SERVICE_UUID);
            if (battSvc != null) {
                battChar = battSvc.getCharacteristic(BATT_CHAR_UUID);
                emitLog("Battery service found: " + (battChar != null ? "yes" : "char missing"));
            } else {
                battChar = null;
                emitLog("Battery service not found (заряд читаться не будет)");
            }

            // Probe: читаемые характеристики ВСЕХ служб, кроме используемых.
            // Дадим модель/прошивку из 180A и, если повезёт, заряд.
            probeQueue.clear();
            int probeCount = 0;
            StringBuilder pq = new StringBuilder();
            for (BluetoothGattService s : g.getServices()) {
                for (BluetoothGattCharacteristic c : s.getCharacteristics()) {
                    int p = c.getProperties();
                    if ((p & BluetoothGattCharacteristic.PROPERTY_READ) == 0) continue;
                    if (c.getUuid().equals(NOTIFY_UUID)
                            || c.getUuid().equals(PWX_WRITE_UUID)
                            || c.getUuid().equals(CLASSIC_WRITE_UUID)) continue;
                    probeQueue.add(c);
                    probeCount++;
                    pq.append(uuidShort(s.getUuid())).append('/').append(uuidShort(c.getUuid())).append(' ');
                }
            }
            if (probeCount == 0) {
                emitLog("Probe: читаемых характеристик нет");
            } else {
                emitLog("Probe: будет опрошено характеристик: " + probeCount + " (" + pq.toString().trim() + ")");
            }

            if (notify != null) {
                boolean ok = g.setCharacteristicNotification(notify, true);
                emitLog("Enable notify local: " + ok);
                BluetoothGattDescriptor desc = notify.getDescriptor(CCCD_UUID);
                if (desc != null) {
                    desc.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                    try { g.writeDescriptor(desc); return; } catch (Exception e) { emitLog("descriptor write failed, continuing"); }
                }
            }
            beginSyncWrites();
        }

        @Override public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) {
            emitLog("Notify descriptor write status=" + status);
            beginSyncWrites();
        }

        @Override
        public void onCharacteristicRead(BluetoothGatt g, BluetoothGattCharacteristic c,
                                         byte[] value, int status) {
            handleRead(c, value != null ? value : c.getValue(), status);
        }

        @SuppressWarnings("deprecation")
        @Override
        public void onCharacteristicRead(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
            handleRead(c, c.getValue(), status);
        }

        private void handleRead(BluetoothGattCharacteristic c, byte[] value, int status) {
            handler.post(() -> {
                String u = uuidShort(c.getUuid());
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    String txt = printable(value);
                    emitLog("Read " + u + ": " + hex(value) + (txt.isEmpty() ? "" : "  ascii=" + txt));
                    if (BATT_CHAR_UUID.equals(c.getUuid())) {
                        int pct = (value != null && value.length > 0) ? (value[0] & 0xff) : -1;
                        if (pct > 100) pct = 100;
                        if (pct >= 0) {
                            prefs(context).edit()
                                    .putInt("batt_" + currentMac, pct)
                                    .putLong("batt_time_" + currentMac, System.currentTimeMillis())
                                    .apply();
                            emitLog("Заряд " + currentMac + ": " + pct + "%");
                        } else {
                            emitLog("Заряд " + currentMac + ": пустой ответ");
                        }
                    }
                } else {
                    emitLog("Read " + u + ": не прочитана (status=" + status + ")");
                }
                drainNext();
            });
        }

        @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
            byte[] v = c.getValue();
            emitLog("Notify " + c.getUuid() + ": " + hex(v) + "  ascii=" + printable(v));
        }

        @Override public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
            handler.post(() -> {
                writeInProgress = false;
                if (status != BluetoothGatt.GATT_SUCCESS) { failCurrent("Write failed: " + status); return; }
                drainNext();
            });
        }
    };

    private void beginSyncWrites() {
        handler.post(() -> {
            if (macDone) return;
            boolean timeOnly = isTimeOnlyMac(context, currentMac);
            pendingWrites.clear();
            pendingWrites.add(frame(timePayload()));
            if (!timeOnly) {
                // Циферблат: персональная настройка этого MAC, иначе общая
                int fi = faceIndexFor(context, currentMac);
                byte fb = FACE_BYTES[Math.max(0, Math.min(FACE_BYTES.length - 1, fi))];
                pendingWrites.add(frame(new byte[] {(byte)0x84, 0x01, 0x20, fb}));
                byte[] vibe = queuedVibePayload;
                if (vibe != null) {
                    for (int i = 0; i < vibeRepeat; i++) {
                        if (i > 0) pendingWrites.add(PAUSE);
                        pendingWrites.add(frame(vibe));
                    }
                    emitLog("Queued VIBE x" + vibeRepeat + " (пауза " + PAUSE_MS + " мс)");
                }
                emitLog("Queued time + face " + faceName(fi) + " (" + currentMac + ") + save + SOFF");
            } else {
                emitLog("Queued time ONLY (" + currentMac + ") — циферблат и вибрации пропущены");
            }
            // Сохранение и закрытие сессии — всегда, даже в режиме «только время»
            pendingWrites.add(frame(new byte[] {(byte)0x84, 0x21}));
            pendingWrites.add(frame(new byte[] {(byte)0x81, 0x0F, 0x05, 0x00, (byte)0x82}));
            emitStatus("Syncing " + currentMac + " ...");
            drainNext();
        });
    }

    @SuppressLint("MissingPermission")
    private void drainNext() {
        if (writeInProgress || gatt == null || writeChar == null) return;
        if (pendingChunks.isEmpty()) {
            byte[] next = pendingWrites.poll();
            if (next == null) {
                // Все кадры отправлены. Дальше: чтение стандартной батареи (если есть),
                // затем опрос читаемых характеристик всех служб, затем (только вручную)
                // протокольные запросы заряда с прослушкой notify.
                if (battChar != null && !battReadDone) {
                    battReadDone = true;
                    try {
                        if (gatt.readCharacteristic(battChar)) return;
                        emitLog("Заряд " + currentMac + ": readCharacteristic вернул false");
                    } catch (Exception e) {
                        emitLog("Заряд " + currentMac + ": ошибка чтения");
                    }
                }
                BluetoothGattCharacteristic probe = probeQueue.poll();
                if (probe != null) {
                    emitStatus("Опрос характеристик: осталось " + (probeQueue.size() + 1));
                    try {
                        if (gatt.readCharacteristic(probe)) return;
                        emitLog("Probe " + uuidShort(probe.getUuid()) + ": readCharacteristic вернул false");
                    } catch (Exception e) {
                        emitLog("Probe " + uuidShort(probe.getUuid()) + ": ошибка чтения");
                    }
                }
                // Диагностические запросы (QUERY_PROBES / BATT PROBE) отключены: после них
                // часы остаются в режиме ответов и не возвращают управление коронке
                // и кнопкам до перезагрузки (заморозка интерфейса, журнал 12.12).
                completeCurrent();
                return;
            }
            if (next.length == 0) {
                if (queriesSent && queryLeft > 0) {
                    queryLeft--;
                    emitStatus("BATT PROBE: осталось " + queryLeft);
                }
               //emitLog(queriesSent && pendingWrites.isEmpty() ? "Query pause " + PAUSE_MS + " ms" : "Pause " + PAUSE_MS + " ms");
                pokeWatchdog();
                handler.postDelayed(this::drainNext, PAUSE_MS);
                return;
            }
            pendingChunks.addAll(chunk20(next));
        }
        byte[] chunk = pendingChunks.remove(0);
        writeChar.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
        writeChar.setValue(chunk);
        //emitLog("Write chunk: " + hex(chunk));
        emitStatus("Syncing " + currentMac + " — осталось кадров " + (pendingWrites.size() + pendingChunks.size()));
        pokeWatchdog();
        writeInProgress = true;
        boolean ok = gatt.writeCharacteristic(writeChar);
        if (!ok) failCurrent("writeCharacteristic returned false");
    }

    private static String uuidShort(UUID u) {
        String s = u.toString();
        return s.length() >= 8 ? s.substring(4, 8) : s;
    }

    private static byte[] timePayload() {
        long nowMs = System.currentTimeMillis();
        long adjustedMs = nowMs + 500;
        long utc = adjustedMs / 1000L;
        int offsetMin = TimeZone.getDefault().getOffset(nowMs) / 60000;
        return new byte[] {
                (byte)0x84, 0x01, 0x07,
                (byte)((utc >> 24) & 0xff), (byte)((utc >> 16) & 0xff), (byte)((utc >> 8) & 0xff), (byte)(utc & 0xff),
                (byte)((offsetMin >> 8) & 0xff), (byte)(offsetMin & 0xff)
        };
    }

    private static byte[] frame(byte[] rawPayload) {
        String b64 = Base64.encodeToString(rawPayload, Base64.NO_WRAP);
        byte[] text = ("!" + b64 + "\n").getBytes(StandardCharsets.US_ASCII);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(HEADER, 0, HEADER.length);
        out.write((byte) text.length);
        out.write(text, 0, text.length);
        return out.toByteArray();
    }

    private static List<byte[]> chunk20(byte[] msg) {
        List<byte[]> chunks = new ArrayList<>();
        for (int i = 0; i < msg.length; i += 20) {
            chunks.add(Arrays.copyOfRange(msg, i, Math.min(i + 20, msg.length)));
        }
        return chunks;
    }

    @SuppressWarnings("deprecation")
private void vibrate(long ms, int repeat) {
    try {
        // Уважаем системный «Не беспокоить» на телефоне (в т.ч. по расписанию).
        android.app.NotificationManager nm =
                (android.app.NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null
                && nm.getCurrentInterruptionFilter() != android.app.NotificationManager.INTERRUPTION_FILTER_ALL) {
            return;
        }
        Vibrator v = (Vibrator) context.getSystemService(Context.VIBRATOR_SERVICE);
        if (v == null || !v.hasVibrator()) return;
        if (repeat <= 0) {
            v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE));
            return;
        }
        long[] pattern = new long[1 + repeat * 2];
        for (int i = 0; i < repeat; i++) {
            pattern[1 + i * 2] = ms;
            pattern[2 + i * 2] = 150;
        }
        v.vibrate(VibrationEffect.createWaveform(pattern, -1));
    } catch (Throwable ignored) {}
}

    @SuppressLint("MissingPermission")
    public static String safeName(BluetoothDevice d) {
        try { String n = d.getName(); return n == null ? "(no name)" : n; } catch (SecurityException e) { return "(name hidden)"; }
    }

    @SuppressLint("MissingPermission")
    public static String safeAddress(BluetoothDevice d) {
        try { return d.getAddress(); } catch (SecurityException e) { return ""; }
    }

    private static String hex(byte[] b) {
        if (b == null) return "";
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format(Locale.US, "%02X ", x & 0xff));
        return sb.toString().trim();
    }

    private static String printable(byte[] b) {
        if (b == null) return "";
        StringBuilder sb = new StringBuilder();
        for (byte x : b) {
            int c = x & 0xff;
            sb.append(c >= 32 && c <= 126 ? (char)c : '.');
        }
        return sb.toString();
    }

    // ==========================================================
    // МЕТОД ДЛЯ ОТПРАВКИ ВИБРАЦИИ НА ЧАСЫ (ИЗОЛИРОВАННЫЙ)
    // ==========================================================
    @SuppressLint("MissingPermission")
    public void sendVibeCommand(String mac, byte[] rawPayload) {
        if (isTimeOnlyMac(context, mac)) {
            emitLog("Vibe: пропущено — " + mac + " в режиме «только время»");
            return;
        }
        BluetoothManager bm = (BluetoothManager) context.getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter adapter = bm == null ? null : bm.getAdapter();
        if (adapter == null || !adapter.isEnabled()) {
            emitLog("Vibe: Bluetooth is off");
            return;
        }
        BluetoothDevice device;
        try { device = adapter.getRemoteDevice(mac); } catch (IllegalArgumentException e) {
            emitLog("Vibe: Bad MAC " + mac);
            return;
        }

        emitLog("Vibe: Connecting to " + mac + " for command...");

        BluetoothGattCallback cb = new BluetoothGattCallback() {
            @Override
            public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    g.discoverServices();
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    emitLog("Vibe: Disconnected");
                    try { g.close(); } catch (Exception ignored) {}
                }
            }

            @Override
            public void onServicesDiscovered(BluetoothGatt g, int status) {
                BluetoothGattService svc = g.getService(SERVICE_UUID);
                if (svc == null) {
                    emitLog("Vibe: Service not found");
                    g.disconnect();
                    return;
                }
                BluetoothGattCharacteristic write = svc.getCharacteristic(PWX_WRITE_UUID);
                if (write == null) write = svc.getCharacteristic(CLASSIC_WRITE_UUID);
                if (write == null) {
                    emitLog("Vibe: Write characteristic not found");
                    g.disconnect();
                    return;
                }

                byte[] packet = frame(rawPayload);
                List<byte[]> chunks = chunk20(packet);

                emitLog("Vibe: Sending command...");
                for (byte[] chunk : chunks) {
                    write.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
                    write.setValue(chunk);
                    boolean ok = g.writeCharacteristic(write);
                    if (!ok) emitLog("Vibe: write failed");
                    try { Thread.sleep(100); } catch (InterruptedException ignored) {}
                }

                new Handler(Looper.getMainLooper()).postDelayed(() -> {
                    emitLog("Vibe: Command sent, disconnecting");
                    try { g.disconnect(); } catch (Exception ignored) {}
                }, 500);
            }
        };

        device.connectGatt(context, false, cb);
    }

    // ==========================================================
    // СИЛЬНАЯ ВИБРАЦИЯ: одноразовый будильник (AlertsCommunicator.sendAlarm)
    // Ритуал = проверенный макрос PW_Alarm_1430_noSave:
    //   1) frame({0x84, 0x10})  — это и есть Header + Init "!hBA=", режется на 20+11
    //   2) пауза 3000 мс
    //   3) СЫРОЙ кадр будильника 20 байт (без рамки frame!)
    // Маска 80 = разовый, слот очищается сам после срабатывания (проверено 28.12).
    // Вызов: SyncEngine.get(context).sendAlarmVibe("0C:F3:EE:00:F0:56");
    // ==========================================================
    public void sendAlarmVibe(String mac) {
        sendAlarmVibe(mac, 0);
    }

    @SuppressLint("MissingPermission")
    public void sendAlarmVibe(String mac, int attempt) {
        if (attempt > 0) emitLog("ALARM VIBE: попытка " + (attempt + 1) + " для " + mac);
        if (isTimeOnlyMac(context, mac)) {
            emitLog("ALARM VIBE: пропущено — " + mac + " в режиме «только время»");
            return;
        }
        BluetoothManager bm = (BluetoothManager) context.getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter adapter = bm == null ? null : bm.getAdapter();
        if (adapter == null || !adapter.isEnabled()) { emitLog("ALARM VIBE: Bluetooth is off"); return; }
        BluetoothDevice device;
        try { device = adapter.getRemoteDevice(mac); } catch (IllegalArgumentException e) {
            emitLog("ALARM VIBE: Bad MAC " + mac);
            return;
        }

        final byte[] alarm = buildAlarmPayloadOneShot();
        emitLog("ALARM VIBE: " + mac + ", будильник на " + (alarm[7] & 0xff) + ":"
                + String.format(Locale.US, "%02d", alarm[8] & 0xff) + " UTC");

        BluetoothGattCallback cb = new BluetoothGattCallback() {
            private BluetoothGattCharacteristic w = null;
            private List<byte[]> initChunks = null;
            private int initIdx = 0;
            private boolean alarmSent = false;
            private volatile boolean connectedFlag = false;
            private BluetoothGatt gHolder = null;

            @Override public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    connectedFlag = true;
                    gHolder = g;
                    g.discoverServices();
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    emitLog("ALARM VIBE: отключились");
                    try { g.close(); } catch (Exception ignored) {}
                }
            }

            @Override public void onServicesDiscovered(BluetoothGatt g, int status) {
                BluetoothGattService svc = g.getService(SERVICE_UUID);
                if (svc == null) { emitLog("ALARM VIBE: служба не найдена"); g.disconnect(); return; }
                w = svc.getCharacteristic(PWX_WRITE_UUID);
                if (w == null) w = svc.getCharacteristic(CLASSIC_WRITE_UUID);
                if (w == null) { emitLog("ALARM VIBE: нет write-характеристики"); g.disconnect(); return; }
                initChunks = chunk20(frame(new byte[] {(byte)0x84, 0x10})); // Header+Init одним кадром
                initIdx = 0;
                writeInit(g);
            }

            private void writeInit(BluetoothGatt g) {
                if (w == null || g == null) return;
                if (initIdx >= initChunks.size()) {
                    emitLog("ALARM VIBE: init отправлен, пауза 3000 мс");
                    new Handler(Looper.getMainLooper()).postDelayed(() -> {
                        if (w == null) return;
                        w.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
                        w.setValue(alarm);   // будильник — сырой, БЕЗ frame()
                        alarmSent = true;
                        boolean ok = g.writeCharacteristic(w);
                        if (!ok) emitLog("ALARM VIBE: writeCharacteristic вернул false");
                    }, 3000);
                    return;
                }
                w.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
                w.setValue(initChunks.get(initIdx));
                boolean ok = g.writeCharacteristic(w);
                if (!ok) emitLog("ALARM VIBE: init write failed");
            }

            @Override public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
                if (alarmSent) {
                    if (status != BluetoothGatt.GATT_SUCCESS) emitLog("ALARM VIBE: write status=" + status);
                    emitLog("ALARM VIBE: будильник отправлен, вибрация через ~1 мин, отключаюсь");
                    new Handler(Looper.getMainLooper()).postDelayed(() -> {
                        try { g.disconnect(); } catch (Exception ignored) {}
                    }, 500);
                    return;
                }
                initIdx++;
                new Handler(Looper.getMainLooper()).postDelayed(() -> writeInit(g), 60);
            }
        };

        device.connectGatt(context, false, cb);

        // Контроль подключения: если за 15 с не подключились — один ретрай,
        // потом честно фиксируем провал в журнале (раньше здесь была вечная тишина).
        handler.postDelayed(() -> {
            if (cb.connectedFlag) return;
            if (cb.gHolder != null) { try { cb.gHolder.close(); } catch (Exception ignored) {} }
            if (attempt == 0) {
                emitLog("ALARM VIBE: " + mac + " — не подключились за 15 с, ретрай через 5 с");
                handler.postDelayed(() -> sendAlarmVibe(mac, 1), 5000);
            } else {
                emitLog("ALARM VIBE: " + mac + " — так и не подключились, отметка пропущена");
            }
        }, 15000);
    }

    /** Будильник «сейчас + 1 минута», маска 80 (разовый). 20 байт, сырой кадр. */
    private static byte[] buildAlarmPayloadOneShot() {
        java.util.Calendar c = java.util.Calendar.getInstance();
        c.add(java.util.Calendar.MINUTE, 1);
        long nowMs = System.currentTimeMillis();
        int offsetMin = TimeZone.getDefault().getOffset(nowMs) / 60000;
        int total = c.get(java.util.Calendar.HOUR_OF_DAY) * 60 + c.get(java.util.Calendar.MINUTE) - offsetMin;
        int utcHour = Math.floorDiv(total, 60);
        int utcMin  = Math.floorMod(total, 60);
        return new byte[] {
                (byte)0xFF, 0x02, 0x01, 0x01,
                (byte)0xFF, (byte)0xFF, (byte)0xFF,
                (byte) utcHour, (byte) utcMin,
                (byte) 0x80,          // маска: разовый
                (byte) 0xFF,
                0, 0, 0, 0, 0, 0, 0, 0, 0
        };
    }

    // ==========================================================
    // ПОДБОР КАДРА «ОЧИСТИТЬ УВЕДОМЛЕНИЯ» (трубка / звёздочка)
    // В рамке (frame) и в raw не помогли: 28 00 40 10..., 92 C9 85 5C,
    // 84 02, 81 02, 01, 00, 28 00 40 00... FF FF FF FF перезагружает часы
    // (в списке НЕ держим). Кандидаты из документации протокола:
    // 84 20 01 / 84 20 00 — команда auto-disconnect observed in app flow.
    // Режим RAW_MODE: слать кандидатов СЫРЫМИ, без base64-рамки.
    // RAW_MODE=false — вернуть рамку.
    // НОВОЕ (29.12): часы могут оборвать соединение сразу после «сработавшего»
    // кадра (наблюдение: обрыв сразу после 84 20 01). Теперь подбор переживает
    // обрыв: переподключается и продолжает СО СЛЕДУЮЩЕГО кадра, если текущий
    // доставлен целиком, либо повторяет недоставленный (не больше
    // CLEAR_MAX_FRAME_RETRIES раз), после чего идёт к следующему кадру/MAC.
    // ==========================================================
    private static final byte[][] CLEAR_CANDIDATES = {
            {(byte)0x84, 0x20, 0x01},
            {(byte)0x84, 0x20, 0x00},
            {(byte)0x28, 0x00, 0x40, 0x10, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00},
            {(byte)0x92, (byte)0xC9, (byte)0x85, 0x5C}
    };
    private static final boolean RAW_MODE = true;
    private static final int CLEAR_MAX_FRAME_RETRIES = 2;

    private final ArrayDeque<String> clearQueue = new ArrayDeque<>();
    private BluetoothGatt clearGatt = null;

    // Состояние подбора — живёт между переподключениями
    private String clearMac = null;
    private int clearIdx = 0;              // индекс текущего кадра в CLEAR_CANDIDATES
    private int clearFrameRetries = 0;     // попыток доставить текущий кадр
    private BluetoothGattCharacteristic clearChar = null;
    private List<byte[]> clearChunks = null;
    private int clearChunkIdx = 0;
    private int clearWriteRetries = 0;
    private boolean clearAwaiting = false;
    private int clearWriteSeq = 0;
    private boolean clearAbandon = false;  // служба/характеристика не найдены — без переподключения

    public void clearNotifications(java.util.Collection<String> macs) {
        closeClear();
        clearQueue.clear();
        for (String m : macs) {
            if (isTimeOnlyMac(context, m)) {
                emitLog("CLEAR: пропущено — " + m + " в режиме «только время»");
            } else {
                clearQueue.add(m);
            }
        }
        clearNext();
    }

    private void clearNext() {
        closeClear();
        String mac = clearQueue.poll();
        if (mac == null) { clearMac = null; return; }
        clearMac = mac;
        clearIdx = 0;
        clearFrameRetries = 0;
        clearAbandon = false;
        connectClear();
    }

    private void closeClear() {
        if (clearGatt != null) { try { clearGatt.close(); } catch (Exception ignored) {} clearGatt = null; }
        clearChar = null;
        clearChunks = null;
        clearAwaiting = false;
    }

    @SuppressLint("MissingPermission")
    private void connectClear() {
        if (clearMac == null) return;
        BluetoothManager bm = (BluetoothManager) context.getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter adapter = bm == null ? null : bm.getAdapter();
        if (adapter == null || !adapter.isEnabled()) { emitLog("CLEAR: Bluetooth is off"); return; }
        BluetoothDevice device;
        try { device = adapter.getRemoteDevice(clearMac); } catch (IllegalArgumentException e) { clearNext(); return; }
        emitLog("CLEAR: подключаюсь к " + clearMac
                + (clearIdx > 0 ? " — продолжаю с кадра №" + (clearIdx + 1) : " ..."));
        try { clearGatt = device.connectGatt(context, false, clearCb); }
        catch (Exception e) { emitLog("CLEAR: connectGatt failed: " + e.getMessage()); }
    }

    private final BluetoothGattCallback clearCb = new BluetoothGattCallback() {

        @SuppressLint("MissingPermission")
        @Override public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                g.discoverServices();
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                emitLog("CLEAR: отключились");
                closeClear();
                if (clearAbandon || clearMac == null) {
                    // Служба/характеристика не найдены — к следующему MAC
                    clearAbandon = false;
                    handler.postDelayed(SyncEngine.this::clearNext, 1000);
                    return;
                }
                boolean frameDone = clearChunks != null && clearChunkIdx >= clearChunks.size();
                if (clearIdx < CLEAR_CANDIDATES.length) {
                    if (frameDone) {
                        // Кадр доставлен целиком — часы оборвали сессию сами, это норма
                        emitLog("CLEAR: кадр №" + clearIdx + " доставлен — продолжаю со следующего");
                        clearFrameRetries = 0;
                    } else if (clearFrameRetries < CLEAR_MAX_FRAME_RETRIES) {
                        clearFrameRetries++;
                        emitLog("CLEAR: оборвало посреди кадра №" + (clearIdx + 1)
                                + " — переподключаюсь, повтор кадра ("
                                + clearFrameRetries + "/" + CLEAR_MAX_FRAME_RETRIES + ")");
                    } else {
                        emitLog("CLEAR: кадр №" + (clearIdx + 1) + " не доставлен — иду дальше");
                        clearIdx++;
                        clearFrameRetries = 0;
                    }
                    handler.postDelayed(SyncEngine.this::connectClear, 1500);
                } else {
                    emitLog("CLEAR: подбор по " + clearMac + " завершён");
                    handler.postDelayed(SyncEngine.this::clearNext, 1000);
                }
            }
        }

        @SuppressLint("MissingPermission")
        @Override public void onServicesDiscovered(BluetoothGatt g, int status) {
            if (clearGatt == null) return; // соединение уже закрыли
            BluetoothGattService svc = g.getService(SERVICE_UUID);
            if (svc == null) { emitLog("CLEAR: служба не найдена"); clearAbandon = true; g.disconnect(); return; }
            clearChar = svc.getCharacteristic(PWX_WRITE_UUID);
            if (clearChar == null) clearChar = svc.getCharacteristic(CLASSIC_WRITE_UUID);
            BluetoothGattCharacteristic n = svc.getCharacteristic(NOTIFY_UUID);
            if (n != null) {
                g.setCharacteristicNotification(n, true);
                BluetoothGattDescriptor d = n.getDescriptor(CCCD_UUID);
                if (d != null) {
                    d.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                    g.writeDescriptor(d);
                }
            }
            if (clearChar == null) { emitLog("CLEAR: нет write-характеристики"); clearAbandon = true; g.disconnect(); return; }
            emitLog("CLEAR: слушаю notify, начинаю кадры (всего " + CLEAR_CANDIDATES.length
                    + ", " + (RAW_MODE ? "СЫРЫЙ режим" : "рамка frame") + "), старт с №" + (clearIdx + 1));
            handler.postDelayed(SyncEngine.this::sendNext, 600);
        }

        @Override public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
            if (!clearAwaiting) return;
            clearAwaiting = false;
            if (status != 0) emitLog("CLEAR: write status=" + status);
            clearChunkIdx++;
            clearWriteRetries = 0;
            if (clearChunks != null && clearChunkIdx >= clearChunks.size()) {
                // Весь кадр доставлен — двигаем указатель сразу,
                // чтобы обрыв соединения не «съел» прогресс
                clearIdx++;
                clearFrameRetries = 0;
            }
            handler.postDelayed(SyncEngine.this::writeChunk, 60);
        }

        @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
            emitLog("CLEAR notify: " + hex(c.getValue()) + "  ascii=" + printable(c.getValue()));
        }
    };

    @SuppressLint("MissingPermission")
    private void sendNext() {
        if (clearGatt == null || clearChar == null) return;
        if (clearIdx >= CLEAR_CANDIDATES.length) {
            emitLog("CLEAR: все кадры отправлены. Смотрим на трубку/звёздочку.");
            final BluetoothGatt gg = clearGatt;
            handler.postDelayed(() -> { try { gg.disconnect(); } catch (Exception ignored) {} }, 2500);
            return;
        }
        byte[] payload = CLEAR_CANDIDATES[clearIdx];
        emitLog("CLEAR кадр №" + (clearIdx + 1) + " (" + (RAW_MODE ? "raw" : "frame") + "): " + hex(payload));
        clearChunks = RAW_MODE ? chunk20(payload) : chunk20(frame(payload));
        clearChunkIdx = 0;
        clearWriteRetries = 0;
        handler.postDelayed(SyncEngine.this::writeChunk, 60);
    }

    @SuppressLint("MissingPermission")
    private void writeChunk() {
        if (clearGatt == null || clearChar == null) return;
        if (clearChunks == null || clearChunkIdx >= clearChunks.size()) {
            // Кадр доставлен целиком — следующий берёт sendNext
            sendNext();
            return;
        }
        clearChar.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
        clearChar.setValue(clearChunks.get(clearChunkIdx));
        clearAwaiting = true;
        final int cIdx = clearChunkIdx;
        final int stamp = ++clearWriteSeq;
        boolean ok;
        try { ok = clearGatt.writeCharacteristic(clearChar); } catch (Exception e) { ok = false; }
        if (!ok) {
            clearAwaiting = false;
            clearWriteRetries++;
            if (clearWriteRetries > 15) {
                emitLog("CLEAR: кадр №" + (clearIdx + 1) + " не прошёл, иду дальше");
                clearWriteRetries = 0;
                clearChunkIdx = clearChunks.size();
                clearIdx++;
                clearFrameRetries = 0;
                sendNext();
                return;
            }
            handler.postDelayed(SyncEngine.this::writeChunk, 150);
        } else {
            handler.postDelayed(() -> {
                if (clearAwaiting && clearChunkIdx == cIdx && clearWriteSeq == stamp) {
                    emitLog("CLEAR: колбэка не было, переписываю чанк");
                    writeChunk();
                }
            }, 2000);
        }
    }
}
