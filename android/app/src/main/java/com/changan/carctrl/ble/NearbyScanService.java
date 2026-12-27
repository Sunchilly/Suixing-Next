package com.changan.carctrl.ble;

import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.os.Parcelable;

import com.changan.carctrl.SxLog;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 后台定向扫描：把「已知车机地址」注册成系统级 PendingIntent 扫描。
 * 广播回调由系统持有，App 进程被清理后系统仍会把本服务拉起来，
 * 因此不必常驻前台也能在车机一出现时就接手（这也是通用做法）。
 */
public class NearbyScanService extends Service {

    private static final String TAG = "NearbyScan";
    private static final String ACTION_REG = "com.changan.carctrl.nearby.REG";
    private static final String ACTION_UNREG = "com.changan.carctrl.nearby.UNREG";
    private static final String ACTION_RESULT = "com.changan.carctrl.nearby.RESULT";
    private static final String EXTRA_MAC = "mac";
    private static final int REQ = 0x4E42;

    private static String registeredMac;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    /** 注册（或换地址重注册）后台定向扫描。地址为空则注销。 */
    public static void register(Context ctx, String mac) {
        if (ctx == null) return;
        Intent i = new Intent(ctx, NearbyScanService.class);
        if (mac == null || mac.trim().isEmpty()) {
            i.setAction(ACTION_UNREG);
        } else {
            i.setAction(ACTION_REG).putExtra(EXTRA_MAC, mac.trim().toUpperCase(java.util.Locale.ROOT));
        }
        try {
            ctx.startService(i);
        } catch (Throwable t) {
            SxLog.w(TAG, "启动后台扫描服务失败", t);
        }
    }

    public static void unregister(Context ctx) {
        register(ctx, null);
    }

    public static String registeredMac() {
        return registeredMac;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || intent.getAction() == null) return START_STICKY;
        switch (intent.getAction()) {
            case ACTION_REG:
                doRegister(intent.getStringExtra(EXTRA_MAC));
                return START_STICKY;
            case ACTION_UNREG:
                doStop();
                return START_NOT_STICKY;
            case ACTION_RESULT:
                onHit(intent);
                return START_NOT_STICKY;
            default:
                return START_STICKY;
        }
    }

    private BluetoothLeScanner scanner() {
        try {
            BluetoothManager bm = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
            BluetoothAdapter ad = bm == null ? null : bm.getAdapter();
            if (ad == null || !ad.isEnabled()) return null;
            return ad.getBluetoothLeScanner();
        } catch (Throwable t) {
            SxLog.w(TAG, "取扫描器失败", t);
            return null;
        }
    }

    private PendingIntent resultIntent() {
        Intent i = new Intent(this, NearbyScanService.class).setAction(ACTION_RESULT);
        int fl = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 31) fl |= PendingIntent.FLAG_MUTABLE; // 系统要往这个 PendingIntent 里回填扫描结果
        return PendingIntent.getService(this, REQ, i, fl);
    }

    private void doStop() {
        try {
            BluetoothLeScanner sc = scanner();
            if (sc != null) sc.stopScan(resultIntent());
        } catch (Throwable t) {
            SxLog.w(TAG, "注销后台扫描异常", t);
        }
        registeredMac = null;
        SxLog.i(TAG, "后台定向扫描已注销");
    }

    private void doRegister(String mac) {
        if (mac == null || mac.isEmpty()) {
            SxLog.i(TAG, "地址为空，跳过注册");
            return;
        }
        if (mac.equals(registeredMac)) {
            SxLog.i(TAG, "地址未变，保持注册 " + mask(mac));
            return;
        }
        BluetoothLeScanner sc = scanner();
        if (sc == null) {
            SxLog.i(TAG, "蓝牙未就绪，后台扫描未注册");
            return;
        }
        try {
            sc.stopScan(resultIntent());
        } catch (Throwable ignored) { SxLog.quiet(TAG, ignored); }
        try {
            List<ScanFilter> filters = Collections.singletonList(
                    new ScanFilter.Builder().setDeviceAddress(mac).build());
            ScanSettings st = new ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
                    .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
                    .setNumOfMatches(ScanSettings.MATCH_NUM_MAX_ADVERTISEMENT)
                    .setReportDelay(0L)
                    .build();
            sc.startScan(filters, st, resultIntent());
            registeredMac = mac;
            SxLog.i(TAG, "后台定向扫描已注册 " + mask(mac));
        } catch (SecurityException se) {
            SxLog.w(TAG, "后台扫描缺权限，注册失败", se);
        } catch (Throwable t) {
            SxLog.w(TAG, "后台扫描注册异常", t);
        }
    }

    private void onHit(Intent it) {
        // 这三个 extra 键在框架里是稳定值但没有公开到 SDK，按字面量取
        int err = it.getIntExtra("android.bluetooth.le.extra.ERROR_CODE", Integer.MIN_VALUE);
        if (err != Integer.MIN_VALUE) {
            SxLog.w(TAG, "后台扫描回调错误 code=" + err, null);
            return;
        }
        List<ScanResult> rs = new ArrayList<>();
        Parcelable p = it.getParcelableExtra("android.bluetooth.le.extra.SCAN_RESULT");
        if (p instanceof ScanResult) rs.add((ScanResult) p);
        ArrayList<ScanResult> list = it.getParcelableArrayListExtra("android.bluetooth.le.extra.LIST_SCAN_RESULT");
        if (list != null) rs.addAll(list);
        for (ScanResult r : rs) {
            if (r == null || r.getDevice() == null) continue;
            String a = r.getDevice().getAddress();
            SxLog.i(TAG, "系统回调命中 " + mask(a) + " rssi=" + r.getRssi()
                    + (registeredMac != null && registeredMac.equalsIgnoreCase(a) ? " 与本车地址一致" : ""));
            // 命中后把近车服务拉起来接手连接评估（服务自身有冷却与去重）
            try {
                Intent svc = new Intent(this, NearUnlockService.class);
                if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc);
                else startService(svc);
            } catch (Throwable t) {
                SxLog.w(TAG, "拉起近车服务失败", t);
            }
        }
    }

    /** 日志里不落完整地址，只留前 6 位 */
    private static String mask(String mac) {
        if (mac == null) return "";
        return mac.length() > 8 ? mac.substring(0, 8) + ":**:**:??" : mac;
    }
}
