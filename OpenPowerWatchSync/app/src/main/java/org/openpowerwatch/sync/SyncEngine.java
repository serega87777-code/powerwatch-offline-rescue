package org.openpowerwatch.sync;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Deque;
import java.util.List;
import java.util.UUID;

/**
 * Движок синхронизации: очередь часов, подключение, запись кадров,
 * вибро-отметки (макрос 84 40) с повторами.
 */
public class SyncEngine {

    private static final UUID SVC  = UUID.fromString("00002760-08c2-11e1-9073-0e8ac72e0010");
    private static final UUID WRITE_CHAR = UUID.fromString("00002760-08c2-11e1-9073-0e8ac72e0013");
    private static final UUID NOTIFY_CHAR = UUID.fromString("00002760-08c2-11e1-9073-0e8ac72e0012");
    private static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    private static final byte FRAME_MARK = (byte) 0xA9;

    // --- singletone ---
    private static volatile SyncEngine instance;
    public static SyncEngine get(Context ctx) {
        if (instance == null) {
            synchronized (SyncEngine.class) {
                if (instance == null) instance = new SyncEngine(ctx.getApplicationContext());
            }
        }
        return instance;
    }

    private final Context app;
    private final Handler handler = new Handler(Looper.getMainLooper());

    // очередь часов
    private final Deque<String> queue = new ArrayDeque<>();
    private final List<String> doneOk = new ArrayList<>();
    private final List<String> doneFail = new ArrayList<>();
    private volatile boolean busy = false;

    // вибро-очередь: payload + сколько раз его повторить на каждом часе
    private volatile byte[] queuedVibePayload = null;
    private volatile int vibeRepeat = 1;

    // текущее соединение
    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic writeChar;
    private final Deque<byte[]> pendingWrites = new ArrayDeque<>();
    private boolean notifyEnabled = false;

    private SyncEngine(Context ctx) {
        this.app = ctx;
    }

    // ---------- публичный API ----------

    /** Поставить часы в очередь на синк. */
    public synchronized void enqueue(String mac) {
        if (mac == null || mac.isEmpty()) return;
        if (!queue.contains(mac)) queue.add(mac);
        pump();
    }

    /** Очистить очередь. */
    public synchronized void clearQueue() {
        queue.clear();
    }

    /** Занять вибро-отметкой: макрос уйдёт на КАЖДЫЙ час очереди. */
    public synchronized void queueVibe(byte[] payload) {
        queueVibe(payload, 1);
    }

    /** То же с повтором: payload уйдёт `times` раз подряд на каждый час. */
    public synchronized void queueVibe(byte[] payload, int times) {
        queuedVibePayload = payload;
        vibeRepeat = Math.max(1, times);
    }

    /** Есть ли в очереди вибро-отметка. */
    public synchronized boolean hasQueuedVibe() {
        return queuedVibePayload != null;
    }

    /** Статус последнего прогона. */
    public synchronized boolean lastRunAllOk() {
        return busy ? false : doneFail.isEmpty();
    }

    public synchronized List<String> lastOk() {
        return new ArrayList<>(doneOk);
    }

    public synchronized List<String> lastFail() {
        return new ArrayList<>(doneFail);
    }

    // ---------- планирование ----------

    private synchronized void pump() {
        if (busy) return;
        String mac = queue.poll();
        if (mac == null) return;
        busy = true;
        doneOk.clear();
        doneFail.clear();
        connect(mac);
    }

    private synchronized void completeCurrent() {
        if (gatt != null) {
            try { gatt.close(); } catch (Exception ignored) {}
            gatt = null;
        }
        busy = false;
        finishQueue();
        pump();
    }

    private synchronized void failCurrent() {
        if (gatt != null) {
            try { gatt.close(); } catch (Exception ignored) {}
            gatt = null;
        }
        busy = false;
        finishQueue();
        // пауза 5 секунд перед следующими часами: даём BLE стеку выдохнуть,
        // иначе второй часы часто отбивают status=147
        handler.postDelayed(this::pump, 5000);
    }

    private synchronized void finishQueue() {
        if (queue.isEmpty()) {
            // сброс вибро-флага один раз, в конце прогона:
            // каждый час в очереди уже получил звонок
            queuedVibePayload = null;
            vibeRepeat = 1;
            emitLog("finished, ok=" + lastRunAllOk());
        }
    }

    // ---------- BLE ----------

    @SuppressLint("MissingPermission")
    private void connect(String mac) {
        emitLog("Connecting to " + mac + " ...");
        try {
            BluetoothManager bm = (BluetoothManager) app.getSystemService(Context.BLUETOOTH_SERVICE);
            BluetoothAdapter adapter = bm.getAdapter();
            BluetoothDevice device = adapter.getRemoteDevice(mac);
            gatt = device.connectGatt(app, false, new GattCb());
        } catch (Exception e) {
            emitLog("connect error: " + e.getMessage());
            failCurrent();
        }
    }

    private class GattCb extends BluetoothGattCallback {
        @Override
        public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                emitLog("Connected. Waiting before discovery...");
                handler.postDelayed(() -> {
                    if (gatt != null) gatt.discoverServices();
                }, 700);
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                emitLog("FAIL: Disconnected, status=" + status);
                failCurrent();
            }
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt g, int status) {
            if (status != 0) {
                emitLog("discover error: " + status);
                failCurrent();
                return;
            }
            writeChar = null;
            if (gatt.getService(SVC) != null) {
                writeChar = gatt.getService(SVC).getCharacteristic(WRITE_CHAR);
            }
            if (writeChar == null) {
                emitLog("write characteristic not found");
                failCurrent();
                return;
            }
            emitLog("Using write characteristic: " + WRITE_CHAR);
            enableNotify();
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) {
            emitLog("Notify descriptor write status=" + status);
            beginSyncWrites();
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
            writeNext();
        }
    }

    @SuppressLint("MissingPermission")
    private void enableNotify() {
        try {
            BluetoothGatt g = gatt;
            BluetoothGattCharacteristic nc = g.getService(SVC).getCharacteristic(NOTIFY_CHAR);
            if (nc != null) {
                g.setCharacteristicNotification(nc, true);
                BluetoothGattDescriptor d = nc.getDescriptor(CCCD);
                if (d != null) {
                    d.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                    g.writeDescriptor(d);
                    emitLog("Enable notify local: true");
                    return;
                }
            }
            emitLog("Enable notify local: false");
            beginSyncWrites();
        } catch (Exception e) {
            emitLog("notify error: " + e.getMessage());
            beginSyncWrites();
        }
    }

    // ---------- кадры ----------

    /** Кадр протокола: маркер A9 4C A7, канал 21, длина, base64-тело, 0A. */
    private static byte[] frame(byte[] bodyB64) {
        // bodyB64 уже закодирован base64 (ascii)
        int len = bodyB64.length;
        byte[] out = new byte[6 + len + 1];
        out[0] = FRAME_MARK; out[1] = 0x4C; out[2] = (byte) 0xA7; out[3] = 0x21;
        out[4] = 0x21;
        out[5] = (byte) len;
        System.arraycopy(bodyB64, 0, out, 6, len);
        out[6 + len] = 0x0A;
        return out;
    }

    private static byte[] frameFromCommand(String asciiCommandB64) {
        return frame(asciiCommandB64.getBytes());
    }

    /** Массивчик 14 00 ... — обёртка данных. */
    private static final byte[] DATA_WRAP = new byte[] {
            0x14, 0x00, 0x01, 0x00, 0x00, 0x64, 0x00, 0x00, 0x00,
            (byte) 0xCA, (byte) 0xC6, (byte) 0x88, (byte) 0x99,
            0x00, 0x00, 0x00,
            (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF
    };

    private void beginSyncWrites() {
        pendingWrites.clear();

        // 1) время + сохранение + SOFF — всегда
        pendingWrites.add(frame("hQ8FAGc=".getBytes()));
        pendingWrites.add(DATA_WRAP);
        emitLog("Queued time + save + SOFF");

        // 2) вибро-отметка: макрос 84 40 повторяется vibeRepeat раз
        byte[] vibe = queuedVibePayload;
        if (vibe != null) {
            for (int i = 0; i < vibeRepeat; i++) {
                pendingWrites.add(frame(vibe));
            }
            emitLog("Queued VIBE x" + vibeRepeat);
        }

        writeNext();
    }

    @SuppressLint("MissingPermission")
    private void writeNext() {
        byte[] chunk = pendingWrites.poll();
        if (chunk == null) {
            emitLog("SYNC OK: " + currentMac());
            doneOk.add(currentMac());
            completeCurrent();
            return;
        }
        StringBuilder sb = new StringBuilder("Write chunk:");
        for (byte b : chunk) sb.append(String.format(" %02X", b));
        emitLog(sb.toString());
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                gatt.writeCharacteristic(writeChar, chunk,
                        BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
            } else {
                //noinspection deprecation
                writeChar.setValue(chunk);
                //noinspection deprecation
                gatt.writeCharacteristic(writeChar);
            }
        } catch (Exception e) {
            emitLog("write error: " + e.getMessage());
            failCurrent();
        }
    }

    private String currentMac() {
        BluetoothGatt g = gatt;
        if (g == null || g.getDevice() == null) return "?";
        return g.getDevice().getAddress();
    }

    private void emitLog(String s) {
        try {
            LogStore.add(app, "[Auto] " + s);
        } catch (Exception ignored) {}
    }
}
