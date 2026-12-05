package com.hiawui.hisugarlink.ble;

import android.Manifest;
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
import android.bluetooth.BluetoothStatusCodes;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.provider.Settings;

import com.hiawui.hisugarlink.data.Reading;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/** Foreground collector for one user-selected Bluetooth LE glucose meter. */
@SuppressLint("MissingPermission") // The Activity requests permissions. Each operation also checks for revocation.
public final class MeterSync implements AutoCloseable {
    /** All callbacks run on the main looper. A failed sync may have delivered individual readings. */
    public interface Listener {
        void onDevice(String address, String name, int rssi);
        void onScanFinished();
        void onStatus(String message);
        void onReading(String address, Reading reading);
        /** Anchor is sequence + raw base time (9 bytes), or null to clear progress. */
        void onComplete(int count, int skipped, byte[] nextAnchor, boolean incremental);
        void onError(String message);
    }

    private enum Stage { IDLE, SCANNING, CONNECTING, BONDING, DISCOVERING, SUBSCRIBING, REPORTING }

    private static UUID uuid(String shortId) {
        return UUID.fromString("0000" + shortId + "-0000-1000-8000-00805f9b34fb");
    }

    private static final ParcelUuid GLUCOSE = new ParcelUuid(uuid("1808"));
    private static final UUID MEASUREMENT = uuid("2a18");
    private static final UUID CONTEXT = uuid("2a34");
    private static final UUID RACP = uuid("2a52");
    private static final UUID CCCD = uuid("2902");
    private static final long SCAN_MS = 15_000;
    private static final long CONNECT_MS = 25_000;
    private static final long BOND_MS = 90_000;
    private static final long ATT_MS = 30_000;

    private final Context app;
    private final BluetoothAdapter adapter;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<String, BluetoothDevice> candidates = new HashMap<>();
    private Listener listener;
    private Stage stage = Stage.IDLE;
    private BluetoothLeScanner scanner;
    private ScanCallback scanCallback;
    private BluetoothDevice device;
    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic measurement, contextData, racp;
    private BluetoothGattDescriptor pendingDescriptor;
    private HistoryReport report;
    private boolean sawBonding;
    private final Runnable timeout = this::onTimeout;
    private final Runnable bondCheck = () -> guarded(this::checkBond);

    public MeterSync(Context context, Listener listener) {
        app = context.getApplicationContext();
        BluetoothManager manager = app.getSystemService(BluetoothManager.class);
        adapter = manager == null ? null : manager.getAdapter();
        this.listener = listener;
    }

    public void startScan() {
        run(() -> {
            reset();
            if (!ready(true)) return;
            candidates.clear();
            scanner = adapter.getBluetoothLeScanner();
            if (scanner == null) {
                fail("低功耗蓝牙扫描不可用，请检查蓝牙开关");
                return;
            }
            stage = Stage.SCANNING;
            scanCallback = new MeterScan();
            ScanSettings settings = new ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
            scanner.startScan(null, settings, scanCallback);
            arm(SCAN_MS);
            boolean locationOff = Build.VERSION.SDK_INT < 31 && Settings.Secure.getInt(app.getContentResolver(),
                    Settings.Secure.LOCATION_MODE, Settings.Secure.LOCATION_MODE_OFF) == Settings.Secure.LOCATION_MODE_OFF;
            listener.onStatus(locationOff ? "系统定位已关闭；要发现新仪器，请先开启系统定位"
                    : "正在寻找血糖仪，请让仪器保持在配对或传输模式");
            for (BluetoothDevice bonded : adapter.getBondedDevices()) {
                if (stage != Stage.SCANNING) break;
                ParcelUuid[] services = bonded.getUuids();
                String name = bonded.getName();
                if (rocheName(name) || (services != null && Arrays.asList(services).contains(GLUCOSE))) {
                    found(bonded, name, Integer.MIN_VALUE);
                }
            }
        });
    }

    private final class MeterScan extends ScanCallback {
        @Override public void onScanResult(int type, ScanResult result) {
            run(() -> { if (this == scanCallback) inspect(result); });
        }

        @Override public void onBatchScanResults(List<ScanResult> results) {
            run(() -> {
                for (ScanResult result : results) {
                    if (this != scanCallback) break;
                    inspect(result);
                }
            });
        }

        @Override public void onScanFailed(int error) {
            run(() -> { if (this == scanCallback) fail("蓝牙扫描失败（" + error + "），请稍后重试"); });
        }
    }

    private void inspect(ScanResult result) {
        if (!result.isConnectable()) return;
        BluetoothDevice peer = result.getDevice();
        ScanRecord ad = result.getScanRecord();
        String name = ad == null ? null : ad.getDeviceName();
        boolean glucose = ad != null && ((ad.getServiceUuids() != null && ad.getServiceUuids().contains(GLUCOSE))
                || ad.getServiceData(GLUCOSE) != null);
        if (name == null || name.isEmpty()) name = peer.getName();
        if (glucose || rocheName(name) || candidates.containsKey(peer.getAddress())) {
            found(peer, name, result.getRssi());
        }
    }

    private static boolean rocheName(String name) {
        if (name == null) return false;
        String normalized = name.trim().toLowerCase(Locale.ROOT).replace("-", "").replace(" ", "");
        return normalized.contains("accuchek") || normalized.startsWith("meter+") || normalized.startsWith("roche");
    }

    private void found(BluetoothDevice peer, String name, int rssi) {
        String address = peer.getAddress();
        candidates.put(address, peer); // Retain the scanned LE device, including its address type.
        listener.onDevice(address, name == null || name.isEmpty() ? "蓝牙血糖仪" : name, rssi);
    }

    public void stopScan() {
        run(this::finishScan);
    }

    private void finishScan() {
        if (stage != Stage.SCANNING) return;
        reset();
        listener.onScanFinished();
    }

    public void connect(String address, byte[] anchor) {
        byte[] saved = anchor != null && anchor.length == 9 ? anchor.clone() : null;
        run(() -> {
            reset();
            if (!ready(false)) return;
            String key = address == null ? "" : address.toUpperCase(Locale.ROOT);
            if (!BluetoothAdapter.checkBluetoothAddress(key)) {
                fail("血糖仪蓝牙地址无效，请重新扫描");
                return;
            }
            device = candidates.get(key);
            if (device == null) device = adapter.getRemoteDevice(key);
            report = new HistoryReport(key, saved);
            openGatt();
        });
    }

    private void openGatt() {
        stage = Stage.CONNECTING;
        arm(CONNECT_MS);
        gatt = device.connectGatt(app, false, callbacks, BluetoothDevice.TRANSPORT_LE,
                BluetoothDevice.PHY_LE_1M_MASK, main);
        if (gatt == null) fail("无法建立蓝牙连接，请重新唤醒血糖仪");
        else listener.onStatus("正在连接血糖仪");
    }

    private boolean ready(boolean scan) {
        if (adapter == null) {
            fail("此设备没有蓝牙适配器");
            return false;
        }
        if (Build.VERSION.SDK_INT >= 31) {
            if (!granted(Manifest.permission.BLUETOOTH_CONNECT) || (scan && !granted(Manifest.permission.BLUETOOTH_SCAN))) {
                fail("请允许附近设备权限后重试");
                return false;
            }
        } else if (scan && !granted(Manifest.permission.ACCESS_FINE_LOCATION)) {
            fail("请允许定位权限并开启系统定位后再扫描");
            return false;
        }
        if (!adapter.isEnabled()) {
            fail("蓝牙已关闭，请开启后重试");
            return false;
        }
        return true;
    }

    private boolean granted(String permission) {
        return app.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    private final BluetoothGattCallback callbacks = new BluetoothGattCallback() {
        @Override public void onConnectionStateChange(BluetoothGatt source, int status, int state) {
            event(source, () -> connectionState(status, state));
        }

        @Override public void onServicesDiscovered(BluetoothGatt source, int status) {
            event(source, () -> {
                if (stage == Stage.DISCOVERING && success(status, "发现服务")) servicesReady();
            });
        }

        @Override public void onDescriptorWrite(BluetoothGatt source, BluetoothGattDescriptor descriptor, int status) {
            event(source, () -> {
                if (stage != Stage.SUBSCRIBING || descriptor != pendingDescriptor) return;
                if (!success(status, "订阅血糖仪数据")) return;
                pendingDescriptor = null;
                BluetoothGattCharacteristic owner = descriptor.getCharacteristic();
                if (owner == measurement && contextData != null) subscribe(contextData);
                else if (owner != racp) subscribe(racp);
                else requestHistory(false);
            });
        }

        @Override public void onCharacteristicWrite(BluetoothGatt source, BluetoothGattCharacteristic c, int status) {
            event(source, () -> {
                if (stage != Stage.REPORTING || c != racp) return;
                if (status == BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED) advance(report.writeNotSupported());
                else if (success(status, "请求历史记录")) advance(report.writeAccepted());
            });
        }

        @Override @SuppressWarnings("deprecation")
        public void onCharacteristicChanged(BluetoothGatt source, BluetoothGattCharacteristic c) {
            // Snapshot the legacy mutable value before yielding to the looper.
            byte[] value = c.getValue();
            changed(source, c, value == null ? null : value.clone());
        }

        @Override public void onCharacteristicChanged(BluetoothGatt source, BluetoothGattCharacteristic c, byte[] value) {
            changed(source, c, value);
        }

        @Override public void onServiceChanged(BluetoothGatt source) {
            event(source, () -> {
                if (stage == Stage.SUBSCRIBING || stage == Stage.REPORTING) {
                    fail("仪器的蓝牙服务已变更，请重新同步");
                }
            });
        }
    };

    private void event(BluetoothGatt source, Runnable operation) {
        // connectGatt delivers callbacks through our handler in wire order. Drop callbacks
        // for closed connections even if the same physical device is already reconnecting.
        run(() -> { if (source == gatt) operation.run(); });
    }

    private void connectionState(int status, int state) {
        if (stage == Stage.BONDING && (state == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS)) {
            // Some meters disconnect while Android stores the bond. Resume on a fresh link.
            releaseGatt();
            return;
        }
        if (!success(status, "蓝牙连接")) return;
        if (state == BluetoothProfile.STATE_DISCONNECTED) {
            fail("血糖仪连接已断开，请靠近并唤醒仪器后重新同步");
        } else if (state == BluetoothProfile.STATE_CONNECTED && stage == Stage.CONNECTING) {
            int bond = device.getBondState();
            if (bond == BluetoothDevice.BOND_BONDED) discover();
            else {
                stage = Stage.BONDING;
                sawBonding = bond == BluetoothDevice.BOND_BONDING;
                if (!sawBonding && !device.createBond() && device.getBondState() == BluetoothDevice.BOND_NONE) {
                    fail("无法开始配对，请在血糖仪上打开配对模式");
                    return;
                }
                arm(BOND_MS);
                main.postDelayed(bondCheck, 400);
                listener.onStatus("请在系统配对窗口确认，按提示输入仪器提供的配对码");
            }
        }
    }

    private void checkBond() {
        if (stage != Stage.BONDING) return;
        int state = device.getBondState();
        if (state == BluetoothDevice.BOND_BONDED) {
            if (gatt == null) openGatt();
            else discover();
        } else if (state == BluetoothDevice.BOND_NONE && sawBonding) {
            fail("配对未完成，请核对仪器的配对码后重试");
        } else {
            sawBonding |= state == BluetoothDevice.BOND_BONDING;
            main.postDelayed(bondCheck, 400);
        }
    }

    private void discover() {
        stage = Stage.DISCOVERING;
        arm(ATT_MS);
        if (!gatt.discoverServices()) fail("无法开始发现血糖服务，请重新连接");
        else listener.onStatus("正在检查仪器的血糖服务");
    }

    private void servicesReady() {
        BluetoothGattService service = gatt.getService(GLUCOSE.getUuid());
        if (service != null) {
            measurement = service.getCharacteristic(MEASUREMENT);
            contextData = service.getCharacteristic(CONTEXT);
            racp = service.getCharacteristic(RACP);
        }
        if (!supports(measurement, BluetoothGattCharacteristic.PROPERTY_NOTIFY)
                || !supports(racp, BluetoothGattCharacteristic.PROPERTY_INDICATE | BluetoothGattCharacteristic.PROPERTY_WRITE)) {
            fail("此机型没有提供可读取历史记录的标准蓝牙血糖服务（0x1808）");
            return;
        }
        stage = Stage.SUBSCRIBING;
        listener.onStatus("正在订阅血糖仪的历史数据");
        if (stage == Stage.SUBSCRIBING) subscribe(measurement);
    }

    private static boolean supports(BluetoothGattCharacteristic c, int properties) {
        return c != null && (c.getProperties() & properties) == properties;
    }

    @SuppressWarnings("deprecation")
    private void subscribe(BluetoothGattCharacteristic c) {
        pendingDescriptor = c.getDescriptor(CCCD);
        if (pendingDescriptor == null || !gatt.setCharacteristicNotification(c, true)) {
            fail("血糖仪未提供可用的数据订阅通道");
            return;
        }
        byte[] value = c == racp ? BluetoothGattDescriptor.ENABLE_INDICATION_VALUE : BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE;
        boolean queued;
        if (Build.VERSION.SDK_INT >= 33) {
            queued = gatt.writeDescriptor(pendingDescriptor, value) == BluetoothStatusCodes.SUCCESS;
        } else {
            queued = pendingDescriptor.setValue(value) && gatt.writeDescriptor(pendingDescriptor);
        }
        if (queued) arm(ATT_MS);
        else fail("无法写入蓝牙订阅设置，请重新连接");
    }

    @SuppressWarnings("deprecation")
    private void requestHistory(boolean fallback) {
        byte[] request = report.request();
        stage = Stage.REPORTING;
        boolean queued;
        if (Build.VERSION.SDK_INT >= 33) {
            queued = gatt.writeCharacteristic(racp, request, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS;
        } else {
            racp.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
            queued = racp.setValue(request) && gatt.writeCharacteristic(racp);
        }
        if (!queued) {
            fail("无法请求历史记录，请重新连接");
            return;
        }
        arm(ATT_MS);
        listener.onStatus(fallback ? "无法确认增量记录，正在重新读取全部历史记录"
                : report.incremental() ? "正在核对上次同步位置并读取新增记录" : "正在读取仪器中的全部历史记录");
    }

    private void changed(BluetoothGatt source, BluetoothGattCharacteristic c, byte[] packet) {
        event(source, () -> {
            if (stage != Stage.REPORTING) return;
            if (c == measurement) {
                arm(ATT_MS);
                Reading reading = report.measurement(packet);
                if (reading != null) listener.onReading(device.getAddress(), reading);
            } else if (c == contextData) {
                arm(ATT_MS); // Context belongs to a measurement and never counts as a second reading.
            } else if (c == racp) {
                advance(report.indication(packet));
            }
        });
    }

    private void advance(HistoryReport.Action action) {
        switch (action) {
            case WAIT:
                arm(ATT_MS);
                break;
            case RETRY_ALL:
                // Only the filtered report can return RETRY_ALL; never retry full on failure.
                report = new HistoryReport(device.getAddress(), null);
                requestHistory(true);
                break;
            case FAIL:
                fail(report.error());
                break;
            case COMPLETE:
                HistoryReport done = report;
                String address = device.getAddress();
                for (Reading reading : done.pendingReadings()) {
                    listener.onReading(address, reading);
                    if (report != done) return; // A callback may cancel/close the session.
                }
                reset();
                listener.onComplete(done.count(), done.skipped(), done.nextAnchor(), done.incremental());
                break;
        }
    }

    private boolean success(int status, String action) {
        if (status == BluetoothGatt.GATT_SUCCESS) return true;
        String hint = status == BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION || status == BluetoothGatt.GATT_INSUFFICIENT_ENCRYPTION
                ? "，请检查系统配对状态" : "，请唤醒仪器后重新连接";
        fail(action + "失败（" + status + "）" + hint);
        return false;
    }

    private void arm(long duration) {
        main.removeCallbacks(timeout);
        main.postDelayed(timeout, duration);
    }

    private void onTimeout() {
        switch (stage) {
            case IDLE: break;
            case SCANNING: finishScan(); break;
            case BONDING: fail("等待配对超时，请在仪器上打开配对模式并确认配对码"); break;
            case REPORTING: fail("等待历史记录超时，请让仪器靠近手机后重新同步"); break;
            default: fail("血糖仪连接或配置超时，请唤醒仪器并重新连接");
        }
    }

    public void cancel() {
        run(() -> {
            if (stage == Stage.IDLE) return;
            reset();
            listener.onStatus("已取消");
        });
    }

    @Override public void close() {
        run(() -> {
            reset();
            candidates.clear();
            listener = null;
        });
    }

    private void run(Runnable operation) {
        if (Looper.myLooper() != main.getLooper()) main.post(() -> run(operation));
        else if (listener != null) guarded(operation);
    }

    private void guarded(Runnable operation) {
        try {
            operation.run();
        } catch (SecurityException e) {
            fail("蓝牙权限不可用，请检查应用权限后重试");
        } catch (IllegalStateException e) {
            fail("蓝牙服务当前不可用，请检查蓝牙开关后重试");
        }
    }

    private void fail(String message) {
        reset();
        if (listener != null) listener.onError(message);
    }

    private void reset() {
        stage = Stage.IDLE;
        main.removeCallbacks(timeout);
        main.removeCallbacks(bondCheck);
        if (scanner != null && scanCallback != null) {
            try { scanner.stopScan(scanCallback); } catch (SecurityException | IllegalStateException ignored) {}
        }
        scanner = null;
        scanCallback = null;
        releaseGatt();
        device = null;
        measurement = contextData = racp = null;
        pendingDescriptor = null;
        report = null;
    }

    private void releaseGatt() {
        BluetoothGatt previous = gatt;
        gatt = null;
        if (previous != null) {
            try { previous.disconnect(); } catch (SecurityException | IllegalStateException ignored) {}
            try { previous.close(); } catch (SecurityException | IllegalStateException ignored) {}
        }
    }
}
