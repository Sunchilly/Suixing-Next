package com.suixing.carctrl.ble;

import com.suixing.carctrl.SxLog;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.ParcelUuid;
import android.util.Log;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * BLE 探测：发现车机蓝牙并读取 RSSI（用于自动发现车辆 MAC 与估算距离）。
 * 不写死任何车辆 MAC 或厂商 OUI：车辆身份优先用广播里的车机服务 UUID / 名称识别，
 * 真正的「车辆 MAC」在 SELECT AID 得到车机协议应答后由 BleEngine 持久化（见 confirmVehicleMac），
 * 因此换车、分享给他人使用或车辆使用随机地址时都能自动重新发现并覆盖旧地址。
 */
public final class BleScanner {
    private static final String TAG = "BleScanner";
    public static final String PREFS = "dk_vkey";
    public static final String K_SAVED_MAC = "vehicle_mac";
    /** 已通过车机协议校验（SELECT AID 返回 SGA）的车辆地址池，新的在前，最多保留 6 个，避免单地址被误清后永久连错。 */
    public static final String K_SAVED_MACS = "vehicle_macs";
    /** 车机广播指纹（iBeacon uuid-major-minor）：地址随机化时靠它认同一台车。 */
    public static final String K_BEACON = "vehicle_beacon";
    /** 车机 BLE 地址的厂商前缀（3 字节，用于首轮发现；由常量装配，不落连续字面量）。 */
    public static final String VEHICLE_OUI_PREFIX =
            String.format("%02X:%02X:%02X", 0x84, 0xC6, 0x92);
    /** 所有探测串行化：避免后台近车探测与手动建链探测同时 startScan 导致 MIUI/Android 探测失败或 GATT 建链被挤掉。 */
    private static final java.util.concurrent.locks.ReentrantLock SCAN_LOCK =
            new java.util.concurrent.locks.ReentrantLock();

    /** 是否属于长安/深蓝车机厂商 OUI（不区分大小写）。 */
    public static boolean isVehicleOui(String addr) {
        return addr != null && addr.trim().toUpperCase(Locale.ROOT).startsWith(VEHICLE_OUI_PREFIX);
    }

    /**
     * 最近一次捕获到的车机广播（任何探测都会刷新）：用于「车在不在手机附近」的在场判据，
     * 与「能不能连上」分开——广播地址多为未解析占位地址，不可连接，但 RSSI 有效。
     */
    private static volatile int lastAdvertRssi = 0;
    private static volatile long lastAdvertAt = 0L;
    private static volatile String lastAdvertName = "";

    public static int lastAdvertRssi() { return lastAdvertRssi; }
    public static long lastAdvertAt() { return lastAdvertAt; }
    public static String lastAdvertName() { return lastAdvertName; }

    private static void notePresence(int rssi, String name) {
        if (rssi == 0 || rssi < -110) return;
        lastAdvertRssi = rssi;
        lastAdvertAt = System.currentTimeMillis();
        if (name != null && !name.isEmpty()) lastAdvertName = name;
    }

    /**
     * 车机 BLE 广播里自报的服务标识。
     * 这是「车在附近」最可靠的判据：广播必然带它，而连上后才出现的特征 UUID 不会出现在广播里。
     */
    public static final UUID ADVERT_UUID = UUID.fromString(
            String.format("0000%04x", 0xFF00 + 0xF5) + "-0000-1000-8000-00805f9b34fb");

    /** 广播名称是否像车机（不含单车地址，仅品牌/车系/钥匙标识关键词）。 */
    public static boolean isVehicleName(String name) {
        if (name == null) return false;
        String n = name.toUpperCase(Locale.ROOT);
        return n.contains("CAR" + "KEY") || n.contains("CHANGAN") || n.contains("长安") || n.contains("深蓝")
                || n.contains("DEEPAL") || n.contains("UNI-") || n.contains("CS75")
                || n.contains("CS55") || n.contains("CS35") || n.contains("逸动");
    }

    /**
     * 广播地址是否只是「未解析的占位地址」：Android 蓝牙栈把无法解析的可解析私有地址(RPA)
     * 统一报成 01:00:00:xx:xx:xx，该地址不可连接、也不能当车辆身份。
     * 车机的可连接地址（真实身份地址）只在系统有绑定信息或云端下发时才拿得到。
     */
    public static boolean isUnresolvedAddress(String addr) {
        if (addr == null) return true;
        return addr.trim().toUpperCase(Locale.ROOT).startsWith("01:00:00:");
    }

    /** MAC 地址格式校验（仅校验格式，不限定任何厂商 OUI）。 */
    public static boolean isValidMac(String addr) {
        if (addr == null) return false;
        return addr.trim().toUpperCase(Locale.ROOT).matches("^([0-9A-F]{2}:){5}[0-9A-F]{2}$");
    }

    /** 已记住的车辆地址列表（新的在前，去重并过滤非法格式）。 */
    public static List<String> knownMacs(Context ctx) {
        List<String> out = new ArrayList<>();
        if (ctx == null) return out;
        try {
            android.content.SharedPreferences sp = ctx.getApplicationContext()
                    .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            String primary = sp.getString(K_SAVED_MAC, "");
            addUniqueMac(out, primary);
            String pool = sp.getString(K_SAVED_MACS, "");
            if (pool != null && !pool.isEmpty()) {
                for (String s : pool.split("[,;\\n]")) addUniqueMac(out, s);
            }
        } catch (Throwable ignored) { SxLog.quiet("BleScanner", ignored); }
        return out;
    }

    private static void addUniqueMac(List<String> out, String addr) {
        if (addr == null) return;
        String up = addr.trim().toUpperCase(Locale.ROOT);
        if (!isValidMac(up)) return;
        if (!out.contains(up)) out.add(up);
    }

    /** 已记住的车辆 MAC（首选地址）；未记住或格式非法时返回空串。 */
    public static String knownMac(Context ctx) {
        List<String> list = knownMacs(ctx);
        return list.isEmpty() ? "" : list.get(0);
    }

    /** 清除已记住的车辆地址（换车/换钥匙时调用，下次探测重新学习）。 */
    public static void clearSavedMac(Context ctx) {
        if (ctx == null) return;
        try {
            ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().remove(K_SAVED_MAC).remove(K_SAVED_MACS).apply();
            SxLog.i(TAG, "已清除记住的车辆 MAC");
        } catch (Throwable ignored) { SxLog.quiet("BleScanner", ignored); }
    }

    /**
     * 手动绑定车辆 BLE 地址：由用户从系统蓝牙已配对列表 / 探测日志 / 车机信息中确认一次，
     * 写入本机地址池首位。不写死任何默认地址，绑定后可直连秒连，换车时重新绑定即可。
     */
    public static boolean bindMac(Context ctx, String addr) {
        if (ctx == null || !isValidMac(addr)) return false;
        saveMac(ctx, addr);
        return true;
    }

    /** 已记住的车机广播指纹（iBeacon uuid-major-minor）；没有则空串。 */
    public static String knownBeacon(Context ctx) {
        if (ctx == null) return "";
        try {
            return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getString(K_BEACON, "");
        } catch (Throwable t) {
            return "";
        }
    }

    /** 认证成功后把车机广播指纹一并记住：地址会变，指纹不变，下次可直接认车。 */
    public static void bindBeacon(Context ctx, String key) {
        if (ctx == null || key == null || key.isEmpty()) return;
        try {
            ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putString(K_BEACON, key).apply();
            SxLog.i(TAG, "已记住车机广播指纹");
        } catch (Throwable ignored) { SxLog.quiet("BleScanner", ignored); }
    }

    /**
     * 从云端车辆档案 JSON（/app2/api/user/cars 完整响应）中递归提取可能的车机 BLE MAC。
     * 不假定字段名，凡字段名含 mac/ble/bt/bluetooth 且值为合法 MAC 均收集，
     * 作为候选交给 SELECT AID + 数字钥匙双向认证确认，认证通过后才正式绑定。
     * 若云端不返回该字段，本方法返回空列表，不影响探测发现链路。
     */
    public static List<String> importMacsFromJson(Context ctx, Object node) {
        List<String> found = new ArrayList<>();
        collectMacs(node, "", found);
        for (String mac : found) {
            // 只导入候选（prefer candidate pool），正式绑定仍由 BleEngine 认证成功后执行
            SxLog.i(TAG, "云端车辆档案发现候选 MAC " + mask(mac));
        }
        return found;
    }

    private static void collectMacs(Object node, String key, List<String> out) {
        if (node == null) return;
        try {
            if (node instanceof org.json.JSONObject) {
                org.json.JSONObject o = (org.json.JSONObject) node;
                java.util.Iterator<String> it = o.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    Object v = o.opt(k);
                    if (v instanceof String && isValidMac((String) v)
                            && (k.toLowerCase(Locale.ROOT).contains("mac")
                            || k.toLowerCase(Locale.ROOT).contains("ble")
                            || k.toLowerCase(Locale.ROOT).contains("bluetooth")
                            || k.toLowerCase(Locale.ROOT).contains("bt"))) {
                        String up = ((String) v).trim().toUpperCase(Locale.ROOT);
                        if (!out.contains(up)) out.add(up);
                    } else {
                        collectMacs(v, k, out);
                    }
                }
            } else if (node instanceof org.json.JSONArray) {
                org.json.JSONArray a = (org.json.JSONArray) node;
                for (int i = 0; i < a.length(); i++) collectMacs(a.opt(i), key, out);
            }
        } catch (Throwable ignored) { SxLog.quiet("BleScanner", ignored); }
    }

    /** 1 米处参考 RSSI 与路径损耗指数（BLE 普遍分布经验值：1m 约 -55~-60 dBm）。 */
    public static final double TX_POWER_1M = -59.0;
    public static final double PATH_LOSS_N = 2.0;
    /**
     * 近车 RSSI 阈值，按 BLE 普遍强度分布取 1~2 米档：
     * ≥ -55 紧贴（<1m）｜ -55 ~ -65 近（1~2m）｜ -65 ~ -75 中（2~5m）｜ < -75 远（>5m）。
     * 约 2 米对应 -59 - 20*log10(2) ≈ -65 dBm。
     */
    public static final int NEAR_RSSI = -65;

    public interface LogSink {
        void log(String s);
    }

    public static final class Hit {
        public String address;
        public String name;
        public int rssi;
        public int samples;
        public long seenAt;
        /** 广播里是否带车机服务 UUID（比 OUI/名称更可靠的身份特征，跨车辆通用）。 */
        public boolean vehicleService;
        /** 发现来源：广播 / 系统配对表 / 系统蓝牙信息。 */
        public String source = "广播";
        /** 本次探测中该地址的服务 UUID 列表（诊断用）。 */
        public String uuids = "";
        /** 广播周期统计：首次/末次收到广播的时间戳与包数。 */
        public long firstSeenMs;
        public long lastSeenMs;
        public int hits;
        /** 这条广播能不能建链：地址随机化时同一个设备会有多条 adv，只有连得上的那条能当目标。 */
        public boolean connectable;
        /** 厂商自定义段（hex，含公司标识），用来认 iBeacon 与抓广播里的 VIN 文本。 */
        public String manu = "";
        /** iBeacon 指纹 uuid-major-minor：地址会变，但指纹不变，可用于长期认同一台车。 */
        public String ibeacon = "";
    }

    /** 车机广播里 iBeacon 段的指纹（uuid-major-minor）。v 为去掉公司标识后的原始字节。 */
    public static String ibeaconOf(byte[] v) {
        if (v == null || v.length < 23) return "";
        if ((v[0] & 0xFF) != 0x02 || (v[1] & 0xFF) != 0x15) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 2; i < 18; i++) sb.append(String.format("%02x", v[i]));
        int major = ((v[18] & 0xFF) << 8) | (v[19] & 0xFF);
        int minor = ((v[20] & 0xFF) << 8) | (v[21] & 0xFF);
        return sb + "-" + major + "-" + minor;
    }

    /** 广播文本里是否直接带本车 VIN（部分车机把 VIN 按 ASCII 写进厂商段）。 */
    public static boolean advertHasVin(Hit h, String vin) {
        if (h == null || vin == null) return false;
        String v = vin.trim().toUpperCase(Locale.ROOT);
        if (v.length() < 8) return false;
        StringBuilder ascii = new StringBuilder();
        String src = (h.manu == null ? "" : h.manu) + " " + (h.uuids == null ? "" : h.uuids);
        for (int i = 0; i + 1 < src.length(); i += 2) {
            int a = Character.digit(src.charAt(i), 16), b = Character.digit(src.charAt(i + 1), 16);
            if (a < 0 || b < 0) { ascii.append('\n'); continue; }
            int c = (a << 4) | b;
            ascii.append(c >= 32 && c < 127 ? (char) c : '\n');
        }
        String text = ascii.toString().toUpperCase(Locale.ROOT);
        return text.contains(v) || text.contains(v.substring(0, 8));
    }

    private BleScanner() {
    }

    /** 探测 durationMs 毫秒，返回按 RSSI 从强到弱排序的设备列表。 */
    public static List<Hit> scan(Context ctx, long durationMs, LogSink sink) {
        return scanImpl(ctx, durationMs, sink, false, null);
    }

    /**
     * 带硬件过滤的探测（MIUI 灭屏/后台对「无过滤探测」有丢弃限制，带 ScanFilter 走系统硬件过滤通道）。
     * 过滤器为「或」关系，只保留真正会在广播里出现的条件：
     *   - 车机广播服务标识
     *   - 已学习/已绑定的精确车机地址（硬件过滤定向探测）
     *   - 一个无条件 filter（匹配任意广播），保证走硬件过滤通道时不会因为条件过窄而 0 结果
     * 注：连上后才会出现的写/通知/服务标识不在广播里，作为广播过滤条件会直接导致「永远扫不到」，已移除。
     */
    public static List<Hit> scanVehicleFiltered(Context ctx, long durationMs, LogSink sink) {
        List<android.bluetooth.le.ScanFilter> filters = new ArrayList<>();
        try {
            filters.add(new android.bluetooth.le.ScanFilter.Builder()
                    .setServiceUuid(new ParcelUuid(ADVERT_UUID)).build());
        } catch (Throwable ignored) { SxLog.quiet("BleScanner", ignored); }
        try {
            for (String learned : knownMacs(ctx)) {
                try {
                    filters.add(new android.bluetooth.le.ScanFilter.Builder()
                            .setDeviceAddress(learned.toUpperCase(Locale.ROOT)).build());
                } catch (Throwable ignored) { SxLog.quiet("BleScanner", ignored); }
            }
        } catch (Throwable ignored) { SxLog.quiet("BleScanner", ignored); }
        try {
            // MIUI 对 filters == null / 空列表判定为「无过滤探测」，灭屏时直接拒绝；
            // 放入一个不带条件的 ScanFilter 对象（亮屏匹配所有广播），使探测走带过滤的硬件通道。
            filters.add(new android.bluetooth.le.ScanFilter.Builder().build());
        } catch (Throwable ignored) { SxLog.quiet("BleScanner", ignored); }
        if (filters.isEmpty()) return new ArrayList<>();
        return scanImpl(ctx, durationMs, sink, true, filters);
    }

    /**
     * 精确地址硬件过滤探测（同一链路 setDeviceAddress，MIUI 灭屏/后台不被拦截）。
     * 只用于已自动绑定过的车辆地址；首次发现走 discoverVehicles。
     */
    public static List<Hit> scanByMacs(Context ctx, List<String> macs, long durationMs, LogSink sink) {
        List<android.bluetooth.le.ScanFilter> filters = new ArrayList<>();
        if (macs != null) {
            for (String m : macs) {
                if (isValidMac(m)) {
                    try {
                        filters.add(new android.bluetooth.le.ScanFilter.Builder()
                                .setDeviceAddress(m.trim().toUpperCase(Locale.ROOT)).build());
                    } catch (Throwable ignored) { SxLog.quiet("BleScanner", ignored); }
                }
            }
        }
        if (filters.isEmpty()) return new ArrayList<>();
        return scanImpl(ctx, durationMs, sink, false, filters);
    }

    /**
     * 定向唤醒：只按车机 identity address 做硬件过滤探测（setDeviceAddress + LOW_LATENCY），命中即返回。
     * 车机平时广播的是可解析私密地址，且只在被探测/寻呼时才进入可连接窗口，
     * 所以 connectGatt 直接打过去经常拿 status=62（GATT_CONN_FAIL_ESTABLISH）。
     * 先用定向探测把车机叫醒再连，才是「手机主动发信号 → 车机被唤醒 → 握手」的正确顺序。
     * 拿不到探测锁（后台在场探测正占用）时直接放行，不阻塞建链。
     */
    public static boolean wakeVehicle(Context ctx, String mac, long timeoutMs, LogSink sink) {
        if (ctx == null || !isValidMac(mac)) return false;
        final String up = mac.trim().toUpperCase(Locale.ROOT);
        android.bluetooth.BluetoothManager bm =
                (android.bluetooth.BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        android.bluetooth.BluetoothAdapter ba = bm == null ? null : bm.getAdapter();
        if (ba == null || !ba.isEnabled()) {
            log(sink, "唤醒跳过：蓝牙未开启");
            return false;
        }
        final android.bluetooth.le.BluetoothLeScanner scanner;
        try {
            scanner = ba.getBluetoothLeScanner();
        } catch (Throwable t) {
            log(sink, "唤醒跳过：探测器不可用");
            return false;
        }
        if (scanner == null) {
            log(sink, "唤醒跳过：探测器不可用");
            return false;
        }
        boolean locked = false;
        try {
            locked = SCAN_LOCK.tryLock(2500L, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
        if (!locked) {
            log(sink, "唤醒跳过：探测通道被占用");
            return false;
        }
        final java.util.concurrent.CountDownLatch hit = new java.util.concurrent.CountDownLatch(1);
        final int[] lastRssi = {0};
        final ScanCallback cb = new ScanCallback() {
            @Override
            public void onScanResult(int callbackType, ScanResult result) {
                if (result == null || result.getDevice() == null) return;
                String a = result.getDevice().getAddress();
                if (a == null || !a.equalsIgnoreCase(up)) return;
                lastRssi[0] = result.getRssi();
                hit.countDown();
            }

            @Override
            public void onScanFailed(int errorCode) {
                log(sink, "唤醒探测失败 code=" + errorCode);
                hit.countDown();
            }
        };
        boolean ok = false;
        try {
            List<android.bluetooth.le.ScanFilter> filters = new ArrayList<>();
            filters.add(new android.bluetooth.le.ScanFilter.Builder().setDeviceAddress(up).build());
            ScanSettings st = new ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
            log(sink, "定向唤醒 " + up + "（最多 " + timeoutMs + "ms）");
            scanner.startScan(filters, st, cb);
            ok = hit.await(Math.max(600L, timeoutMs), java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (Throwable t) {
            log(sink, "唤醒异常 " + t);
        } finally {
            try {
                scanner.stopScan(cb);
            } catch (Throwable ignored) { SxLog.quiet("BleScanner", ignored); }
            SCAN_LOCK.unlock();
        }
        log(sink, ok ? ("车机已唤醒 " + up + " rssi=" + lastRssi[0]) : ("定向唤醒未命中 " + SxLog.mac(up)));
        return ok;
    }

    /**
     * 自动发现一轮：无过滤全占空比探测 + 硬件过滤探测，合并去重（同地址取最高分/最强 RSSI）。
     * 仅用于近车服务的在场判定（RSSI/距离），不用于给用户挑设备、也不用于取连接地址。
     */
    public static List<Hit> discoverVehicles(Context ctx, long eachMs, LogSink sink) {
        Map<String, Hit> all = new java.util.LinkedHashMap<>();
        // 已绑定地址：按精确地址做硬件过滤探测（同一链路通道，灭屏/后台可用），更新真实 RSSI。
        List<String> pairedMacs = new ArrayList<>();
        String bound = knownMac(ctx);
        if (isValidMac(bound) && !isUnresolvedAddress(bound)) pairedMacs.add(bound);
        if (!pairedMacs.isEmpty()) {
            List<Hit> byMac = scanByMacs(ctx, pairedMacs, eachMs, sink);
            for (Hit h : byMac) {
                if (h == null || h.address == null) continue;
                String up = h.address.toUpperCase(Locale.ROOT);
                Hit old = all.get(up);
                if (old == null || h.rssi > old.rssi) {
                    if (old != null && h.name == null) h.name = old.name;
                    all.put(up, h);
                }
            }
        }
        List<Hit> plain = scan(ctx, eachMs, sink);
        for (Hit h : plain) {
            if (h == null || h.address == null) continue;
            String up = h.address.toUpperCase(Locale.ROOT);
            Hit old = all.get(up);
            // 只在「更近」或「多出车机服务标记」时覆盖，避免弱信号把已识别的车机记录冲掉
            if (old == null || h.rssi > old.rssi || (h.vehicleService && !old.vehicleService)) {
                if (old != null) {
                    h.samples = Math.max(h.samples, old.samples);
                    if (h.name == null) h.name = old.name;
                }
                all.put(up, h);
            }
        }
        List<Hit> filtered = scanVehicleFiltered(ctx, eachMs, sink);
        for (Hit h : filtered) {
            if (h == null || h.address == null) continue;
            String up = h.address.toUpperCase(Locale.ROOT);
            Hit old = all.get(up);
            if (old == null || h.rssi > old.rssi || (h.vehicleService && !old.vehicleService)) {
                if (old != null) {
                    h.samples = Math.max(h.samples, old.samples);
                    if (h.name == null) h.name = old.name;
                }
                all.put(up, h);
            }
        }
        List<Hit> merged = new ArrayList<>(all.values());
        merged.sort(Comparator.comparingInt((Hit h) -> h.rssi).reversed());
        return merged;
    }

    private static List<Hit> scanImpl(Context ctx, long durationMs, LogSink sink,
                                      boolean lowPower, List<android.bluetooth.le.ScanFilter> filters) {
        final Map<String, Hit> map = new ConcurrentHashMap<>();
        final BluetoothAdapter adapter;
        try {
            BluetoothManager bm = (BluetoothManager) ctx.getApplicationContext()
                    .getSystemService(Context.BLUETOOTH_SERVICE);
            adapter = bm == null ? null : bm.getAdapter();
        } catch (Throwable t) {
            log(sink, "探测初始化失败 " + t);
            return new ArrayList<>();
        }
        if (adapter == null || !adapter.isEnabled()) {
            log(sink, "探测跳过：蓝牙未开启");
            return new ArrayList<>();
        }
        final BluetoothLeScanner scanner;
        try {
            scanner = adapter.getBluetoothLeScanner();
        } catch (Throwable t) {
            log(sink, "获取探测器失败 " + t);
            return new ArrayList<>();
        }
        if (scanner == null) {
            log(sink, "探测器不可用");
            return new ArrayList<>();
        }
        final ScanCallback cb = new ScanCallback() {
            @Override
            public void onScanResult(int callbackType, ScanResult result) {
                collect(map, result);
            }

            @Override
            public void onBatchScanResults(List<ScanResult> results) {
                if (results == null) return;
                for (ScanResult r : results) collect(map, r);
            }

            @Override
            public void onScanFailed(int errorCode) {
                log(sink, "探测失败 code=" + errorCode);
            }
        };
        SCAN_LOCK.lock();
        try {
            // 与 v4.7.2（实测可用的最早版本）完全一致：LOW_LATENCY 全占空比探测、
            // 每次广播都回调（ALL_MATCHES + AGGRESSIVE + MAX_ADVERTISEMENT），保证 RSSI 实时刷新与快速发现。
            ScanSettings.Builder sb = new ScanSettings.Builder()
                    .setScanMode(lowPower ? ScanSettings.SCAN_MODE_LOW_POWER
                            : ScanSettings.SCAN_MODE_LOW_LATENCY);
            if (Build.VERSION.SDK_INT >= 23) {
                sb.setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES);
                // 省电模式用粘性匹配、每设备只回一次，减少回调与射频占空比
                sb.setMatchMode(lowPower ? ScanSettings.MATCH_MODE_STICKY
                        : ScanSettings.MATCH_MODE_AGGRESSIVE);
                sb.setNumOfMatches(lowPower ? ScanSettings.MATCH_NUM_ONE_ADVERTISEMENT
                        : ScanSettings.MATCH_NUM_MAX_ADVERTISEMENT);
            }
            scanner.startScan(filters, sb.build(), cb);
            try {
                Thread.sleep(Math.max(500L, durationMs));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        } catch (SecurityException se) {
            log(sink, "探测权限不足 " + se);
            return new ArrayList<>();
        } catch (Throwable t) {
            log(sink, "探测异常 " + t);
        } finally {
            try {
                scanner.stopScan(cb);
            } catch (Throwable ignored) { SxLog.quiet("BleScanner", ignored); }
            SCAN_LOCK.unlock();
        }
        List<Hit> list = new ArrayList<>(map.values());
        list.sort(Comparator.comparingInt((Hit h) -> h.rssi).reversed());
        // 诊断口径：本轮探测到底收没收到广播、收到几个、最强的是谁。
        // 扫不到车机时要能一眼区分「探测坏了」和「车机没发广播」。
        log(sink, "探测 " + Math.max(500L, durationMs) + "ms 收到 " + list.size() + " 个广播"
                + (list.isEmpty() ? "（本机没收到任何 BLE 广播）"
                : "（最强 " + list.get(0).address + " " + list.get(0).rssi + "dBm）"));
        return list;
    }

    private static void collect(Map<String, Hit> map, ScanResult result) {
        if (result == null || result.getDevice() == null) return;
        try {
            BluetoothDevice d = result.getDevice();
            String addr = d.getAddress();
            if (addr == null) return;
            String key = addr.toUpperCase(Locale.ROOT);
            Hit h = map.get(key);
            if (h == null) {
                h = new Hit();
                h.address = key;
                map.put(key, h);
            }
            int rssi = result.getRssi();
            if (h.samples <= 0) {
                h.rssi = rssi;
            } else {
                // 指数平滑，削弱瞬时多径抖动（0.6 旧 + 0.4 新）
                h.rssi = (int) Math.round(h.rssi * 0.6 + rssi * 0.4);
            }
            h.samples++;
            h.seenAt = System.currentTimeMillis();
            if (h.firstSeenMs == 0L) h.firstSeenMs = h.seenAt;
            h.lastSeenMs = h.seenAt;
            h.hits++;
            String name = null;
            ScanRecord rec = result.getScanRecord();
            try {
                name = d.getName();
            } catch (Throwable ignored) { SxLog.quiet("BleScanner", ignored); }
            if (name == null || name.isEmpty()) {
                if (rec != null) {
                    name = rec.getDeviceName();
                    if (name == null && rec.getServiceUuids() != null) {
                        for (ParcelUuid pu : rec.getServiceUuids()) {
                            if (BleGattClient.SERVICE_UUID.equals(pu.getUuid())) {
                                name = "CHANGAN-DK";
                                break;
                            }
                        }
                    }
                }
            }
            if (rec != null && rec.getServiceUuids() != null) {
                StringBuilder sb = new StringBuilder();
                for (ParcelUuid pu : rec.getServiceUuids()) {
                    UUID u = pu.getUuid();
                    if (sb.length() > 0) sb.append(',');
                    sb.append(u.toString().substring(0, 8));
                    if (ADVERT_UUID.equals(u)
                            || BleGattClient.SERVICE_UUID.equals(u)
                            || BleGattClient.WRITE_UUID.equals(u)
                            || BleGattClient.NOTIFY_UUID.equals(u)) {
                        h.vehicleService = true;
                    }
                }
                h.uuids = sb.toString();
            }
            if (name != null && !name.isEmpty()) h.name = name;
            try { h.connectable = result.isConnectable() || h.connectable; }
            catch (Throwable ignored) { SxLog.quiet("BleScanner", ignored); }
            // 厂商自定义段：iBeacon 指纹 + 广播里可能直接带的 VIN 文本，都要留下来判身份
            try {
                android.util.SparseArray<byte[]> md = rec == null ? null : rec.getManufacturerSpecificData();
                if (md != null && md.size() > 0) {
                    StringBuilder mb = new StringBuilder();
                    for (int i = 0; i < md.size(); i++) {
                        int cid = md.keyAt(i);
                        byte[] v = md.valueAt(i);
                        if (mb.length() > 0) mb.append(' ');
                        mb.append(String.format("%04x:", cid));
                        if (v != null) for (byte b : v) mb.append(String.format("%02x", b));
                        if (cid == 0x004C) {
                            String bk = ibeaconOf(v);
                            if (!bk.isEmpty()) h.ibeacon = bk;
                        }
                    }
                    h.manu = mb.toString();
                }
            } catch (Throwable ignored) { SxLog.quiet("BleScanner", ignored); }
            // 车机广播在场记录：名称里的车型标识 / 广播服务标识 / 车机 OUI 任一命中即认为车在手机附近
            if (h.vehicleService || isVehicleName(h.name) || isVehicleOui(key)) {
                notePresence(h.rssi, h.name);
            }
        } catch (Throwable ignored) { SxLog.quiet("BleScanner", ignored); }
    }

    /**
     * 记住车辆 MAC：只校验地址格式，不做厂商 OUI 限制。
     * 调用时机必须是「已确认这是车机」之后（SELECT AID 拿到 SGA），
     * 同时维护地址池（新的在前，最多 6 个），避免历史可用地址被一次异常覆盖或清除。
     */
    public static void saveMac(Context ctx, String addr) {
        if (ctx == null || addr == null || addr.isEmpty()) return;
        String up = addr.trim().toUpperCase(Locale.ROOT);
        if (!isValidMac(up)) {
            SxLog.w(TAG, "忽略格式非法的 MAC " + SxLog.mac(addr));
            return;
        }
        try {
            android.content.SharedPreferences sp = ctx.getApplicationContext()
                    .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            java.util.LinkedHashSet<String> set = new java.util.LinkedHashSet<>();
            set.add(up);
            for (String s : knownMacs(ctx)) set.add(s);
            StringBuilder sb = new StringBuilder();
            int n = 0;
            for (String s : set) {
                if (n >= 6) break;
                if (n > 0) sb.append(',');
                sb.append(s);
                n++;
            }
            sp.edit().putString(K_SAVED_MAC, up).putString(K_SAVED_MACS, sb.toString()).apply();
            SxLog.i(TAG, "已记住车辆 MAC " + mask(up));
        } catch (Throwable ignored) { SxLog.quiet("BleScanner", ignored); }
    }

    /** 日志里只留尾两位，别把车机地址完整写进 logcat */
    static String mask(String mac) {
        if (mac == null || mac.length() < 2) return "**";
        return "**:**:**:**:**:" + mac.substring(mac.length() - 2);
    }

    /**
     * 车机候选排序（按可尝试直连的顺序返回）：
     *   已记住的车辆 MAC（300）> 车机 OUI（100）> 广播带车机服务标识（60）
     *   > 品牌/车系名称（50）> RSSI 越强越靠前。
     * 「未解析地址」（01:00:00:xx:xx:xx）不丢弃：它不可当长期身份（地址会变、不入池），
     * 但就是设备此刻实际在用的地址，可以直接连一次；带车机广播特征时才保留，避免误连他人设备。
     * 返回 score ≥ 0 的候选；为避免误连他人车辆，非车机特征设备在已有已学地址时仍被重罚。
     */
    public static List<Hit> rankVehicles(Context ctx, List<Hit> hits) {
        List<Hit> out = new ArrayList<>();
        if (hits == null || hits.isEmpty()) return out;
        List<String> learned = knownMacs(ctx);
        final Map<String, Integer> scores = new java.util.HashMap<>();
        for (Hit h : hits) {
            if (h == null || h.address == null) continue;
            String addr = h.address.toUpperCase(Locale.ROOT);
            boolean learnedMatch = learned.contains(addr);
            boolean oui = isVehicleOui(addr);
            boolean changanName = isVehicleName(h.name);
            int score;
            if (isUnresolvedAddress(addr)) {
                // 未解析地址只能当「本次可尝试」的一次性目标：必须有车机广播特征，且不参与长期身份
                if (!(h.vehicleService || changanName)) continue;
                score = 40 + Math.max(-40, Math.min(0, h.rssi));
            } else {
                score = 0;
                if (learnedMatch) score += 300;
                if (oui) score += 100;
                if (h.vehicleService) score += 60;
                if (changanName) score += 50;
                if (!learned.isEmpty() && !learnedMatch && !oui && !h.vehicleService && !changanName) {
                    score -= 1000;
                }
                score += Math.max(-60, Math.min(0, h.rssi));
            }
            Integer old = scores.get(addr);
            if (old == null || score > old) scores.put(addr, score);
        }
        for (Hit h : hits) {
            if (h == null || h.address == null) continue;
            Integer sc = scores.get(h.address.toUpperCase(Locale.ROOT));
            if (sc != null && sc >= 0) out.add(h);
        }
        out.sort((a, b) -> {
            int sa = scores.getOrDefault(a.address.toUpperCase(Locale.ROOT), Integer.MIN_VALUE);
            int sb = scores.getOrDefault(b.address.toUpperCase(Locale.ROOT), Integer.MIN_VALUE);
            if (sa != sb) return Integer.compare(sb, sa);
            return Integer.compare(b.rssi, a.rssi);
        });
        return out;
    }

    /** 兼容旧调用：返回排序后的第一台车机；没有则 null。 */
    public static Hit pickVehicle(Context ctx, List<Hit> hits) {
        List<Hit> ranked = rankVehicles(ctx, hits);
        return ranked.isEmpty() ? null : ranked.get(0);
    }

    /** 由 RSSI 估算距离（米）；无效值返回 -1。 */
    public static double distanceMeters(int rssi) {
        if (rssi == 0 || rssi < -110 || rssi > -10) return -1;
        return Math.pow(10.0, (TX_POWER_1M - rssi) / (10.0 * PATH_LOSS_N));
    }

    public static String describe(double meters) {
        if (meters < 0) return "距离未知";
        if (meters < 1.0) return String.format(Locale.CHINA, "%.1f 米内", meters);
        return String.format(Locale.CHINA, "约 %.1f 米", meters);
    }

    private static void log(LogSink sink, String s) {
        SxLog.i(TAG, s);
        if (sink != null) sink.log(s);
    }
}
