package com.suixing.carctrl.ble;

import android.content.Context;

import com.suixing.carctrl.SxLog;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 车机蓝牙自动发现：不依赖系统配对，也不需要用户手填地址。
 *
 * 分四步，任一命中即可绑定：
 *   ① 已记住的广播指纹命中（iBeacon uuid-major-minor 与上次认证成功的那台一致）——地址随机化也能认出来；
 *   ② 广播里直接带本车 VIN 文本；
 *   ③ 广播带车机服务标识 / 车机名称，且强度够近；
 *   ④ 穷举：把周边强信号地址按强度从高到低逐个建链并下发一次选择应用（SELECT AID），
 *      拿到车机协议应答（SGA）就说明是真的车机，直接绑定这个地址。
 *
 * 只有第 ④ 步会真正占用射频：每条候选单独建链、单独关闭，命中即停，不再往下试。
 */
public final class VehicleAutoFinder {
    private static final String TAG = "AutoFind";

    /** 低于这个强度基本不在车边，连了也白连。 */
    public static final int DEFAULT_RSSI_FLOOR = -85;
    public static final int DEFAULT_MAX_PROBE = 8;
    public static final long DEFAULT_PER_PROBE_MS = 6000L;

    public static final class Found {
        public String mac = "";
        public int rssi = 0;
        public String name = "";
        /** 命中方式：beacon / vin / service / probe */
        public String how = "";
        public String beacon = "";
        public String error = "";

        public boolean ok() {
            return mac != null && !mac.isEmpty();
        }
    }

    private VehicleAutoFinder() {
    }

    /** 扫一轮并按上面的顺序确认车机，命中即写入地址池（并记住广播指纹）。 */
    public static Found find(Context ctx, long scanMs, int rssiFloor, int maxProbe,
                             long perProbeMs, BleScanner.LogSink sink) {
        Found out = new Found();
        if (ctx == null) {
            out.error = "缺少上下文";
            return out;
        }
        long scan = Math.max(3000L, scanMs);
        List<BleScanner.Hit> hits;
        try {
            hits = BleScanner.scan(ctx, scan, sink);
        } catch (Throwable t) {
            out.error = "扫描失败：" + t;
            log(sink, out.error);
            return out;
        }
        if (hits == null || hits.isEmpty()) {
            out.error = "附近没有收到蓝牙广播（确认车在附近、手机蓝牙已开）";
            log(sink, out.error);
            return out;
        }

        String vin = "";
        try {
            vin = ctx.getApplicationContext()
                    .getSharedPreferences("carctrl", Context.MODE_PRIVATE)
                    .getString("vin", "");
        } catch (Throwable ignored) {
            SxLog.quiet(TAG, ignored);
        }

        // ① 广播指纹：上次认证成功的车机，地址会变但指纹不变
        String knownBeacon = BleScanner.knownBeacon(ctx);
        if (!knownBeacon.isEmpty()) {
            for (BleScanner.Hit h : hits) {
                if (h != null && knownBeacon.equals(h.ibeacon) && h.rssi >= rssiFloor) {
                    out.mac = h.address;
                    out.rssi = h.rssi;
                    out.name = h.name == null ? "" : h.name;
                    out.beacon = h.ibeacon;
                    out.how = "beacon";
                    BleScanner.bindMac(ctx, h.address);
                    log(sink, "按广播指纹认出车机 " + SxLog.mac(h.address) + " " + h.rssi + "dBm，已绑定");
                    return out;
                }
            }
            log(sink, "广播指纹未出现（车机可能换了广播内容），继续按 VIN/特征/穷举确认");
        }

        // ② 广播里直接带本车 VIN
        if (vin != null && vin.length() >= 8) {
            for (BleScanner.Hit h : hits) {
                if (h != null && h.rssi >= rssiFloor && BleScanner.advertHasVin(h, vin)) {
                    out.mac = h.address;
                    out.rssi = h.rssi;
                    out.name = h.name == null ? "" : h.name;
                    out.beacon = h.ibeacon;
                    out.how = "vin";
                    BleScanner.bindMac(ctx, h.address);
                    if (!h.ibeacon.isEmpty()) BleScanner.bindBeacon(ctx, h.ibeacon);
                    log(sink, "广播里带本车 VIN，已绑定地址 " + SxLog.mac(h.address) + " " + h.rssi + "dBm");
                    return out;
                }
            }
        }

        // ③ 车机广播特征（服务标识 / 车机名称），强度达标即先用它
        List<BleScanner.Hit> ranked = BleScanner.rankVehicles(ctx, hits);
        for (BleScanner.Hit h : ranked) {
            if (h == null) continue;
            boolean strong = h.rssi >= Math.min(-70, rssiFloor);
            if (!strong) continue;
            if (h.vehicleService || BleScanner.isVehicleName(h.name) || BleScanner.isVehicleOui(h.address)) {
                out.mac = h.address;
                out.rssi = h.rssi;
                out.name = h.name == null ? "" : h.name;
                out.beacon = h.ibeacon;
                out.how = "service";
                BleScanner.bindMac(ctx, h.address);
                if (!h.ibeacon.isEmpty()) BleScanner.bindBeacon(ctx, h.ibeacon);
                log(sink, "广播带车机特征 " + SxLog.mac(h.address) + " " + h.rssi + "dBm，已绑定");
                return out;
            }
        }

        // ④ 穷举：强信号候选逐个建链路 + 下发一次选择应用，有车机协议应答才算命中
        List<BleScanner.Hit> cands = probeCandidates(ctx, hits, ranked, rssiFloor, maxProbe);
        if (cands.isEmpty()) {
            out.error = "周边没有可尝试的蓝牙地址";
            log(sink, out.error);
            return out;
        }
        log(sink, "开始逐个探测 " + cands.size() + " 个候选地址（每条单独建链，命中即停）");
        int idx = 0;
        for (BleScanner.Hit h : cands) {
            idx++;
            String mac = h.address;
            int remain = cands.size() - idx;
            log(sink, "[" + idx + "/" + cands.size() + "] 试 " + SxLog.mac(mac) + " " + h.rssi + "dBm"
                    + (h.name == null || h.name.isEmpty() ? "" : " " + h.name));
            BleEngine eng = null;
            boolean hit = false;
            try {
                eng = new BleEngine(ctx, line -> log(sink, "  " + line));
                eng.setTargetMac(mac);
                hit = eng.preconnectNoKey(Math.max(4000L, perProbeMs));
            } catch (Throwable t) {
                log(sink, "  探测异常：" + t);
            } finally {
                try {
                    if (eng != null) eng.release();
                } catch (Throwable ignored) {
                    SxLog.quiet(TAG, ignored);
                }
            }
            if (hit) {
                out.mac = mac;
                out.rssi = h.rssi;
                out.name = h.name == null ? "" : h.name;
                out.beacon = h.ibeacon;
                out.how = "probe";
                BleScanner.bindMac(ctx, mac);
                if (!h.ibeacon.isEmpty()) BleScanner.bindBeacon(ctx, h.ibeacon);
                log(sink, "✅ 该地址有车机协议应答，已绑定 " + SxLog.mac(mac)
                        + "（剩余候选 " + remain + " 个不再尝试）");
                return out;
            }
            log(sink, "  无应答，换下一个");
        }
        out.error = "试了 " + cands.size() + " 个地址都没有车机应答（确认人在车边、车机已上电）";
        log(sink, out.error);
        return out;
    }

    /**
     * 候选顺序：先「车机特征 + 强度」排序的结果，再补上其余强信号且可建链的地址。
     * 已记住的地址始终排最前；不可连接的广播地址（随机化占位）仍然试一次，因为连不连得上本来就只能在建链时才知道。
     */
    private static List<BleScanner.Hit> probeCandidates(Context ctx, List<BleScanner.Hit> hits,
                                                        List<BleScanner.Hit> ranked, int floor, int max) {
        List<BleScanner.Hit> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        List<String> known = BleScanner.knownMacs(ctx);
        for (BleScanner.Hit h : hits) {
            if (h == null || h.address == null) continue;
            String up = h.address.toUpperCase(Locale.ROOT);
            if (known.contains(up) && h.rssi >= floor) out.add(h);
        }
        for (BleScanner.Hit h : ranked) {
            if (h == null || h.address == null || h.rssi < floor) continue;
            if (!seen.add(h.address.toUpperCase(Locale.ROOT))) continue;
            out.add(h);
        }
        List<BleScanner.Hit> rest = new ArrayList<>(hits);
        rest.sort((a, b) -> Integer.compare(b.rssi, a.rssi));
        for (BleScanner.Hit h : rest) {
            if (h == null || h.address == null || h.rssi < Math.min(-75, floor + 10)) continue;
            if (!seen.add(h.address.toUpperCase(Locale.ROOT))) continue;
            out.add(h);
        }
        if (out.size() > max) out = new ArrayList<>(out.subList(0, max));
        return out;
    }

    private static void log(BleScanner.LogSink sink, String s) {
        SxLog.i(TAG, s);
        if (sink != null) sink.log(s);
    }
}
