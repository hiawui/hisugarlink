package com.hiawui.hisugarlink;

import static com.hiawui.hisugarlink.Views.*;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import com.hiawui.hisugarlink.ble.MeterSync;
import com.hiawui.hisugarlink.data.Person;
import com.hiawui.hisugarlink.data.Reading;
import com.hiawui.hisugarlink.data.RecordStore;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

final class MeterPage implements MeterSync.Listener {
    private static final int PERMISSION = 201, ENABLE = 202;
    private final MainActivity activity;
    private final Views ui;
    private final MeterSync sync;
    private final Map<String, String> devices = new LinkedHashMap<>();
    private final ScrollView page;
    private final LinearLayout body;
    private TextView statusText;
    private String status = "唤醒仪表后，可在此读取历史血糖记录。";
    private String pendingAddress, activeAddress;
    private boolean pending, scanning, writing;
    // Mutations run on the serial database executor, in notification order.
    static final class Batch {
        int added, existing, failed;

        void save(RecordStore store, Reading reading) {
            try {
                if (store.saveMeter(reading)) added++;
                else existing++;
            } catch (RuntimeException error) { failed++; }
        }

        boolean commitProgress(RecordStore store, String address, boolean complete, byte[] nextAnchor) {
            if (!complete || failed != 0) return false;
            try {
                store.setMeterAnchor(address, nextAnchor);
                return true;
            } catch (RuntimeException error) { return false; }
        }
    }
    private Batch batch;

    MeterPage(MainActivity activity) {
        this.activity = activity;
        ui = activity.ui;
        sync = new MeterSync(activity, this);
        page = new ScrollView(activity);
        body = ui.column();
        ui.pad(body, 18, 4);
        page.addView(body);
    }

    View view() { render(); return page; }

    private void render() {
        body.removeAllViews();
        body.addView(ui.text("我的血糖仪", 30, INK, true));
        ui.gap(body, 14);
        LinearLayout card = ui.column();
        ui.pad(card, 20, 18);
        card.setBackground(ui.shape(GREEN, 22));
        card.addView(ui.text("蓝牙同步", 19, LIME, true));
        ui.gap(card, 8);
        statusText = ui.text(status, 16, WHITE, false);
        statusText.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        card.addView(statusText);
        for (Person p : activity.people()) if (p.isDefault) {
            ui.gap(card, 8);
            card.addView(ui.text("新记录默认归给「" + p.name + "」。共用仪表时，可在记录详情中更改用户。", 14, WHITE, false));
            break;
        }
        ui.gap(card, 12);
        String action = writing ? "正在保存…" : activeAddress != null ? "取消同步" : scanning ? "停止搜索" : "搜索血糖仪";
        Button search = ui.button(action, LIME, INK, v -> {
            if (activeAddress != null) { sync.cancel(); finishBatch("已取消同步", false); }
            else if (scanning) sync.stopScan();
            else prepare(null);
        });
        search.setEnabled(!writing && !pending);
        card.addView(search);
        body.addView(card);
        String last = activity.prefs.getString("meterAddress", null);
        if (last != null) {
            section("上次同步");
            String name = activity.prefs.getString("meterName", "血糖仪");
            deviceButton(last, name, activity.prefs.getString("meterTime", ""));
        }
        if (!devices.isEmpty()) {
            section("可选设备");
            for (Map.Entry<String, String> d : devices.entrySet()) deviceButton(d.getKey(), d.getValue(), "");
        }
        section("首次连接");
        TextView help = ui.text("在罗氏血糖仪上开启配对模式，并将仪表靠近手机。搜索后核对设备名称，按系统提示输入仪表显示或机身标注的配对码。\n\n支持提供标准蓝牙血糖服务（0x1808）的指尖血糖仪。", 15, MUTED, false);
        ui.pad(help, 16, 16);
        help.setBackground(ui.shape(WHITE, 14));
        body.addView(help);
        ui.gap(body, 12);
    }

    private void section(String title) {
        ui.gap(body, 18);
        body.addView(ui.text(title, 18, INK, true));
        ui.gap(body, 7);
    }

    private void deviceButton(String address, String name, String time) {
        String label = name + "\n" + address + (time.isEmpty() ? "" : "\n" + time);
        LinearLayout row = ui.row();
        ui.pad(row, 12, 8);
        row.setBackground(ui.shape(WHITE, 14));
        ui.stretch(row, ui.text(label, 14, INK, true));
        Button connect = ui.button("同步", MINT, GREEN, v -> prepare(address));
        connect.setContentDescription("同步 " + name + " " + address);
        connect.setEnabled(activeAddress == null && !writing && !pending);
        row.addView(connect);
        body.addView(row);
        ui.gap(body, 4);
    }

    private String[] permissions() {
        return Build.VERSION.SDK_INT >= 31 ? new String[]{Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT}
            : new String[]{Manifest.permission.ACCESS_FINE_LOCATION};
    }

    private void prepare(String address) {
        if (scanning) sync.stopScan();
        pendingAddress = address;
        pending = true;
        for (String permission : permissions()) {
            if (activity.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
                activity.requestPermissions(permissions(), PERMISSION);
                return;
            }
        }
        checkBluetooth();
    }

    void permissionResult(int code) {
        if (code != PERMISSION || !pending) return;
        for (String permission : permissions()) {
            if (activity.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
                pending = false;
                status = Build.VERSION.SDK_INT >= 31 ? "同步需要附近设备权限" : "此 Android 版本需要定位权限才能搜索蓝牙设备";
                render();
                if (!activity.shouldShowRequestPermissionRationale(permission)) {
                    new AlertDialog.Builder(activity).setTitle("蓝牙权限").setMessage(status + "，可在系统应用设置中开启。")
                        .setNegativeButton("关闭", null).setPositiveButton("应用设置", (d,w) -> activity.startActivity(
                            new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + activity.getPackageName())))).show();
                }
                return;
            }
        }
        checkBluetooth();
    }

    @SuppressLint("MissingPermission")
    private void checkBluetooth() {
        BluetoothManager manager = activity.getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        if (adapter == null) { onError("此手机没有可用的蓝牙适配器"); return; }
        try {
            if (!adapter.isEnabled()) {
                activity.startActivityForResult(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), ENABLE);
                return;
            }
            startPending();
        } catch (SecurityException | android.content.ActivityNotFoundException ex) {
            onError("无法开启蓝牙，请检查手机的蓝牙开关和应用权限");
        }
    }

    void activityResult(int request, int result) {
        if (request != ENABLE || !pending) return;
        if (result == Activity.RESULT_OK) startPending();
        else onError("请开启手机蓝牙后重试");
    }

    private void startPending() {
        pending = false;
        if (pendingAddress == null) {
            devices.clear();
            scanning = true;
            render();
            sync.startScan();
        } else {
            activeAddress = pendingAddress;
            String address = activeAddress;
            Batch current = batch = new Batch();
            status = "正在读取这台仪表的同步进度…";
            render();
            activity.database.execute(() -> {
                try {
                    byte[] anchor = activity.store.getMeterAnchor(address);
                    activity.runOnUiThread(() -> {
                        if (!activity.isDestroyed() && batch == current) sync.connect(address, anchor);
                    });
                } catch (RuntimeException error) {
                    activity.runOnUiThread(() -> {
                        if (!activity.isDestroyed() && batch == current) onError("无法读取本地同步进度，请检查存储后重试");
                    });
                }
            });
        }
    }

    @Override public void onDevice(String address, String name, int rssi) {
        if (!name.equals(devices.put(address, name))) render();
    }

    @Override public void onScanFinished() {
        scanning = false;
        status = devices.isEmpty() ? "未发现血糖仪。请确认仪表处于配对模式并靠近手机。" : "请选择要同步的血糖仪";
        if (devices.isEmpty() && Build.VERSION.SDK_INT < 31) status += "请同时开启手机的定位开关。";
        render();
    }

    @Override public void onStatus(String message) {
        status = message;
        if (statusText != null) statusText.setText(message);
    }

    @Override public void onReading(String address, Reading reading) {
        Batch current = batch;
        if (current == null || !address.equals(activeAddress)) return;
        activity.database.execute(() -> current.save(activity.store, reading));
    }

    @Override public void onComplete(int count, int skipped, byte[] nextAnchor, boolean incremental) {
        String result = incremental ? "增量同步完成" : "全量同步完成";
        if (incremental && count == 0 && skipped == 0) result += "，仪表没有新记录";
        if (skipped > 0) result += "，跳过 " + skipped + " 条控制液或无有效数值的测量，请在仪表上查看原始结果";
        finishBatch(result, true, nextAnchor, count);
    }

    @Override public void onError(String message) {
        pending = scanning = false;
        if (activeAddress != null) finishBatch(message, false);
        else { status = message; render(); }
    }

    private void finishBatch(String outcome, boolean complete) {
        finishBatch(outcome, complete, null, 0);
    }

    private void finishBatch(String outcome, boolean complete, byte[] nextAnchor, int expectedCount) {
        Batch current = batch;
        if (current == null) return;
        String address = activeAddress;
        String name = devices.get(address);
        String deviceName = name == null ? activity.prefs.getString("meterName", "血糖仪") : name;
        batch = null;
        activeAddress = null;
        writing = true;
        status = "正在整理本地记录…";
        render();
        // This runs after every onReading write on the same serial executor. Partial batches
        // may have saved useful rows, but must never mark those rows as a completed transfer.
        activity.database.execute(() -> {
            boolean missing = complete && expectedCount != current.added + current.existing + current.failed;
            boolean committed = current.commitProgress(activity.store, address, complete && !missing, nextAnchor);
            activity.runOnUiThread(() -> {
                if (activity.isDestroyed()) return;
                writing = false;
                if (missing) {
                    status = "本地接收记录数与仪表报告不符，未更新同步进度，请重新同步。";
                } else if (current.failed > 0) {
                    status = "本地保存未完成，已新增 " + current.added + " 条，保存失败 " + current.failed + " 条。请检查可用空间后重新同步。";
                } else {
                    status = outcome;
                    if (current.added + current.existing > 0) status += "。新增 " + current.added + " 条，已有 " + current.existing + " 条。";
                    else if (complete) status += "。新增 0 条。";
                    if (complete && !committed) status = "血糖记录已保存，但同步进度未更新，请重试。新增 " + current.added + " 条，已有 " + current.existing + " 条。";
                    if (committed) activity.prefs.edit().putString("meterAddress", address).putString("meterName", deviceName)
                        .putString("meterTime", Journal.DATE_TIME.format(LocalDateTime.now())).apply();
                }
                render();
                activity.reload();
            });
        });
    }

    void close() { sync.close(); }
}
