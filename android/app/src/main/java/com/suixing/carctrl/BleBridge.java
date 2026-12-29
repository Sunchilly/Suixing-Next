package com.suixing.carctrl;

import android.content.Context;

import com.suixing.carctrl.ble.BleEngine;
import com.suixing.carctrl.ble.BlePermissions;
import com.suixing.carctrl.ble.BleScanner;
import com.suixing.carctrl.ble.VehicleAutoFinder;
import com.suixing.carctrl.engine.sxkey.SxKey;
import com.suixing.carctrl.key.DigitalKeyMaterial;
import com.suixing.carctrl.key.DigitalKeyRepository;

import org.json.JSONArray;
import org.json.JSONObject;

/** 蓝牙控车桥：CarApi / ApiBridge.ble* → BleBridge → BleEngine。 */
public final class BleBridge {
    /** 控车硬超时（秒）：到点无条件打断并返回失败，界面不再一直转圈。 */
    private static final int EXEC_HARD_TIMEOUT_SEC = 30;
    private static volatile BleEngine engine;
    private static volatile boolean autoBindRunning = false;
    private static volatile String autoBindNote = "";
    /** 自动找车（扫描 + 逐地址探测确认）的后台任务状态。 */
    private static volatile boolean autoFindRunning = false;
    private static volatile String autoFindNote = "";

    private BleBridge() {
    }

    private static BleEngine engine(Context context) {
        // 任何入口第一次拿引擎时，先把日志级别按设置同步一次
        SxLog.init(context);
        if (engine == null) {
            synchronized (BleBridge.class) {
                if (engine == null) {
                    engine = new BleEngine(context, null);
                }
            }
        }
        return engine;
    }

    public static BleEngine sharedEngine(Context context) {
        return engine(context);
    }

    public static JSONObject initKey(Context context) throws Exception {
        JSONObject o = new JSONObject();
        try {
            DigitalKeyRepository repo = new DigitalKeyRepository(context);
            DigitalKeyMaterial m = repo.get();
            if (m != null && m.isValid() && !repo.isExpired()) {
                o.put("ok", true).put("msg", "数字钥匙已就绪").put("summary", m.maskedSummary());
            } else {
                // 不再从 APK assets 导入内置钥匙（会泄露车钥匙）；一律经云端下载
                JSONObject ek = ensureKey(context, true);
                o.put("ok", ek.optBoolean("ok", false))
                        .put("msg", ek.optBoolean("ok", false) ? "数字钥匙已从云端下载安装" : ek.optString("msg", "云端下载失败，请登录并重试"));
                if (ek.has("summary")) o.put("summary", ek.optString("summary"));
                if (ek.has("notAfter")) o.put("notAfter", ek.optString("notAfter"));
            }
        } catch (Throwable t) {
            o.put("ok", false).put("msg", String.valueOf(t));
        }
        return o;
    }

    public static JSONObject importKey(Context context, String key) throws Exception {
        JSONObject o = new JSONObject();
        try {
            DigitalKeyMaterial m = new DigitalKeyRepository(context).importKey(key, "manual");
            o.put("ok", true).put("msg", "数字钥匙已导入").put("summary", m.maskedSummary());
        } catch (Throwable t) {
            o.put("ok", false).put("msg", t.getMessage() == null ? "导入失败" : t.getMessage());
        }
        return o;
    }

    public static JSONObject clearKey(Context context) throws Exception {
        new DigitalKeyRepository(context).clear();
        engine(context).release();
        JSONObject o = new JSONObject();
        try {
            o.put("ok", true).put("msg", "数字钥匙已清除");
        } catch (Throwable ignored) { SxLog.quiet("BleBridge", ignored); }
        return o;
    }

    /** 控车方式：cloud=云端通道，ble=蓝牙钥匙（快捷控车与桌面小组件共用此偏好）。 */
    public static String ctrlMode(Context context) {
        try {
            String m = context.getSharedPreferences("carctrl", Context.MODE_PRIVATE)
                    .getString("ctrl_mode", "cloud");
            return "ble".equals(m) ? "ble" : "cloud";
        } catch (Throwable t) {
            return "cloud";
        }
    }

    public static JSONObject setCtrlMode(Context context, String mode) throws Exception {
        String m = "ble".equals(mode) ? "ble" : "cloud";
        JSONObject o = new JSONObject();
        try {
            context.getSharedPreferences("carctrl", Context.MODE_PRIVATE).edit()
                    .putString("ctrl_mode", m).apply();
            o.put("ok", true).put("mode", m)
                    .put("msg", "ble".equals(m) ? "已切换为蓝牙钥匙下发" : "已切换为云端下发");
        } catch (Throwable t) {
            o.put("ok", false).put("mode", m).put("msg", "设置失败：" + t);
        }
        return o;
    }

    public static JSONObject status(Context context) throws Exception {
        JSONObject o = new JSONObject();
        try {
            DigitalKeyRepository repo = new DigitalKeyRepository(context);
            DigitalKeyMaterial m = repo.get();
            JSONObject keyInfo = repo.status();
            boolean has = m != null;
            boolean perms = BlePermissions.hasAll(context);
            boolean enabled = BlePermissions.adapterEnabled(context);
            o.put("ok", true)
                    .put("hasKey", has)
                    .put("key", keyInfo)
                    .put("permissions", perms)
                    .put("bluetoothEnabled", enabled)
                    .put("ready", has && perms && enabled)
                    .put("permissionMsg", BlePermissions.userMessage(context));
            o.put("backend", SxKey.get(context).backend());
            o.put("ctrlMode", ctrlMode(context));
            o.put("nativeLoaded", com.com.forpro.guard.handlers.CYWALLController.isLoaded());
            BleEngine e = engine(context);
            int rssi = e.lastRssi();
            // connected=会话有效（可直接下发）；gattConnected=链路已连（可能待认证）；state 区分 connected / linked
            o.put("connected", e.isSessionValid())
                    .put("sessionReady", e.isSessionValid())
                    .put("gattConnected", e.isGattConnected())
                    .put("state", e.state())
                    .put("lastResult", e.lastResult())
                    .put("lastError", e.lastError())
                    .put("timeout", e.lastTimeout())
                    .put("eventAt", e.lastEventAt())
                    .put("lastRssi", rssi == Integer.MIN_VALUE ? 0 : rssi)
                    .put("distance", e.lastDistance())
                    .put("vehicleMac", !BleScanner.knownMac(context).isEmpty()
                            ? BleScanner.knownMac(context)
                            : (e.targetMac() == null ? "" : e.targetMac()));
            // 车机广播在场信息：广播地址多为未解析占位地址（不可连接），但 RSSI 可用于判定「车在附近」
            int advRssi = BleScanner.lastAdvertRssi();
            long advAt = BleScanner.lastAdvertAt();
            boolean advFresh = advRssi != 0 && System.currentTimeMillis() - advAt < 15000L;
            o.put("advertRssi", advFresh ? advRssi : 0)
                    .put("advertAt", advAt)
                    .put("advertName", BleScanner.lastAdvertName())
                    .put("advertNear", advFresh)
                    .put("advertDistance", advFresh ? BleScanner.distanceMeters(advRssi) : -1.0);
            // 绑定地址是否像车机（防止误填耳机/手表这类地址）
            String boundMac = BleScanner.knownMac(context);
            o.put("macIsVehicle", boundMac.isEmpty() || BleScanner.isVehicleOui(boundMac)
                    || BleScanner.isVehicleName(boundMac));
            android.content.SharedPreferences sp = context.getSharedPreferences("dk_vkey", Context.MODE_PRIVATE);
            o.put("autoIntervalSec", com.suixing.carctrl.ble.NearUnlockService.intervalSec(context));
            boolean autoNear = sp.getBoolean(com.suixing.carctrl.ble.NearUnlockService.PREF_ENABLED, false);
            o.put("autoNear", autoNear)
                    .put("autoAt", sp.getLong(com.suixing.carctrl.ble.NearUnlockService.PREF_AT, 0L))
                    .put("autoRssi", sp.getInt(com.suixing.carctrl.ble.NearUnlockService.PREF_RSSI, 0))
                    .put("autoDistance", sp.getFloat(com.suixing.carctrl.ble.NearUnlockService.PREF_DIST, -1f))
                    .put("autoMsg", sp.getString(com.suixing.carctrl.ble.NearUnlockService.PREF_MSG, ""))
                    .put("autoLock", sp.getBoolean(com.suixing.carctrl.ble.NearUnlockService.PREF_AUTO_LOCK, false))
                    .put("autoLockAt", sp.getLong(com.suixing.carctrl.ble.NearUnlockService.PREF_AUTO_LOCK_AT, 0L))
                    .put("autoWindow", com.suixing.carctrl.ble.NearUnlockService.autoWindowOn(sp))
                    .put("autoWindowAt", sp.getLong(com.suixing.carctrl.ble.NearUnlockService.PREF_AUTO_WINDOW_AT, 0L))
                    .put("autoWindowMsg", sp.getString(com.suixing.carctrl.ble.NearUnlockService.PREF_AUTO_WINDOW_MSG, ""))
                    .put("autoLockMsg", sp.getString(com.suixing.carctrl.ble.NearUnlockService.PREF_AUTO_LOCK_MSG, ""));
            o.put("bgScan", false)
                    .put("autoBindRunning", autoBindRunning)
                    .put("autoBindNote", autoBindNote)
                    .put("autoFindRunning", autoFindRunning)
                    .put("autoFindNote", autoFindNote)
                    .put("batteryIgnored", com.suixing.carctrl.PowerOpt.ignored(context));
        } catch (Throwable t) {
            o.put("ok", false).put("msg", String.valueOf(t));
        }
        return o;
    }

    public static JSONObject hasKey(Context context) throws Exception {
        JSONObject s = status(context);
        JSONObject o = new JSONObject();
        try {
            boolean has = s.optBoolean("hasKey", false);
            o.put("ok", s.optBoolean("ok", false)).put("has", has)
                    .put("msg", has ? "数字钥匙已安装" : "未安装数字钥匙");
        } catch (Throwable ignored) { SxLog.quiet("BleBridge", ignored); }
        return o;
    }

    public static JSONObject prepare(Context context) throws Exception {
        DigitalKeyMaterial m = new DigitalKeyRepository(context).get();
        if (m == null) {
            JSONObject e = new JSONObject();
            try { e.put("ok", false).put("msg", "未安装数字钥匙，请登录并从云端下载").put("log", ""); }
            catch (Throwable ignored) { SxLog.quiet("BleBridge", ignored); }
            return e;
        }
        boolean ok = engine(context).prepare(m);
        JSONObject o = new JSONObject();
        try {
            o.put("ok", ok).put("msg", ok ? "安全引擎与钥匙已就绪" : "安全引擎初始化失败")
                    .put("log", engine(context).drainLog());
        } catch (Throwable ignored) { SxLog.quiet("BleBridge", ignored); }
        return o;
    }

    public static JSONObject diag(Context context) throws Exception {
        JSONObject o = new JSONObject();
        try {
            DigitalKeyMaterial m = new DigitalKeyRepository(context).get();
            boolean perms = BlePermissions.hasAll(context);
            boolean enabled = BlePermissions.adapterEnabled(context);
            boolean keyReady = m != null;
            SxKey cy = SxKey.get(context);
            boolean nativeLoaded = com.com.forpro.guard.handlers.CYWALLController.isLoaded();
            boolean connected = engine(context).isSessionValid();
            boolean gattConnected = engine(context).isGattConnected();
            boolean ready = keyReady && perms && enabled;

            o.put("ok", true)
                    .put("ready", ready)
                    .put("permissions", perms)
                    .put("bluetoothEnabled", enabled)
                    .put("keyReady", keyReady)
                    .put("connected", connected)
                    .put("sessionReady", connected)
                    .put("gattConnected", gattConnected)
                    .put("state", engine(context).state())
                    .put("backend", cy.backend())
                    .put("nativeLoaded", nativeLoaded)
                    .put("info", engine(context).diagnostic(m));

            // 结构化检查项：前端逐条渲染， green/red 一目了然，不倒原始 info 日志。
            org.json.JSONArray checks = new org.json.JSONArray();
            checks.put(check("权限", perms, perms ? "蓝牙/定位权限已授予" : BlePermissions.userMessage(context)));
            checks.put(check("蓝牙", enabled, enabled ? "蓝牙已开启" : "蓝牙未开启，请打开系统蓝牙"));
            checks.put(check("数字钥匙", keyReady, keyReady ? "钥匙材料已就绪" : "未找到钥匙，请先云端认领/申请"));
            checks.put(check("安全引擎", true, cy.backend()));
            checks.put(check("车辆连接", gattConnected,
                    connected ? "已连接车辆（会话有效，可直接下发）"
                            : (gattConnected ? "链路已连接，尚未双向认证（控车时自动认证，属正常）"
                            : "未连接车辆（控车时自动连接，非错误）")));
            boolean battIgnored = com.suixing.carctrl.PowerOpt.ignored(context);
            checks.put(check("电池白名单", battIgnored, battIgnored ? "已加入电池优化白名单，后台保活稳定"
                    : "未加入电池优化白名单，后台 BLE 会被系统冻结（建议开启）"));
            try {
                android.content.SharedPreferences vp = context.getSharedPreferences("dk_vkey", Context.MODE_PRIVATE);
                boolean on = vp.getBoolean(com.suixing.carctrl.ble.NearUnlockService.PREF_ENABLED, false)
                        || vp.getBoolean(com.suixing.carctrl.ble.NearUnlockService.PREF_AUTO_LOCK, false)
                        || com.suixing.carctrl.ble.NearUnlockService.autoWindowOn(vp);
                checks.put(check("后台检测", true,
                        on ? "应用直连模式：前台服务定时低功耗扫描（已取消系统托管/静默扫描/开机自启）"
                                : "未开启近车/离车开关"));
            } catch (Throwable ignored) { SxLog.quiet("BleBridge", ignored); }
            o.put("checks", checks);

            // 返回完整认证日志供 App 内诊断直接查看（无需连接电脑抓 logcat）
            String fullLog = engine(context).drainLog();
            o.put("bleLog", fullLog);
            // 仅保留真正的错误/警告行；saveWrappedKey=0 一类成功 info 不再出现。
            o.put("issues", filterIssues(fullLog));
            try {
                org.json.JSONObject ks = new DigitalKeyRepository(context).status();
                o.put("keyStatus", ks);
                checks.put(check("钥匙证书", ks.optBoolean("hasCertificate", false),
                        "krIndex=" + ks.optInt("krIndex", -1)
                                + " · 证书=" + (ks.optBoolean("hasCertificate", false) ? "已包含" : "缺失")
                                + " · 有效期=" + ks.optString("validFrom", "?") + " ~ " + ks.optString("validUntil", "?")
                                + " · 剩余=" + ks.optInt("daysLeft", -1) + " 天"));
                o.put("checks", checks);
            } catch (Throwable ignored) { SxLog.quiet("BleBridge", ignored); }
        } catch (Throwable t) {
            o.put("ok", false).put("msg", String.valueOf(t));
        }
        return o;
    }

    private static JSONObject check(String name, boolean ok, String detail) {
        JSONObject c = new JSONObject();
        try {
            c.put("name", name).put("ok", ok).put("detail", detail);
        } catch (Throwable ignored) { SxLog.quiet("BleBridge", ignored); }
        return c;
    }

    /** 从引擎日志里挑出真正的异常行，过滤掉正常 info。 */
    private static org.json.JSONArray filterIssues(String log) {
        org.json.JSONArray a = new org.json.JSONArray();
        if (log == null || log.isEmpty()) return a;
        String[] bad = {"异常", "失败", "拒绝", "错误", "无应答", "未取到", "格式错误"};
        String[] ignore = {"连接超时", "目标 ", "saveWrappedKey", "savePrivateKey", "saveKcom",
                "SxKey 引擎", "时间戳已写入", "复用已有会话", "连接已建立"};
        for (String line : log.split("\\n")) {
            String t = line.trim();
            if (t.isEmpty()) continue;
            boolean isBad = false;
            for (String b : bad) if (t.contains(b)) { isBad = true; break; }
            if (!isBad) continue;
            boolean skip = false;
            for (String g : ignore) if (t.contains(g)) { skip = true; break; }
            if (skip) continue;
            a.put(t);
        }
        return a;
    }

    /** 串行锁：页面、小组件、近车服务可能同时发现钥匙缺失，避免重复云端申请。 */
    private static final Object KEY_LOCK = new Object();

    /**
     * 确保本机有一把有效数字钥匙。无钥匙或已到期时自动走云端认领/下载并导入，
     * 页面快捷控车、桌面小组件、近车自动解锁共用这一入口。
     */
    public static JSONObject ensureKey(Context context, boolean force) throws Exception {
        synchronized (KEY_LOCK) {
            DigitalKeyRepository repo = new DigitalKeyRepository(context);
            DigitalKeyMaterial m = repo.get();
            if (!force && m != null && m.isValid() && !repo.isExpired()) {
                JSONObject ok = new JSONObject();
                try {
                    ok.put("ok", true).put("action", "cached")
                            .put("msg", "数字钥匙有效")
                            .put("summary", m.maskedSummary())
                            .put("notAfter", repo.notAfter())
                            .put("daysLeft", repo.daysLeft());
                } catch (Throwable ignored) { SxLog.quiet("BleBridge", ignored); }
                return ok;
            }
            // 先连车再下载：先拿到车机 GATT 链路并 SELECT AID 通过，再走云端签发/下载，
            // 目的是让钥匙下发时车机就在链路上，新 keyId 能在车端当场完成登记/认证。
            com.suixing.carctrl.ble.BleEngine eng = engine(context);
            boolean preLinked = false;
            try {
                preLinked = eng.preconnectNoKey(12000L);
            } catch (Throwable t) {
                SxLog.w("BleBridge", "预连接车机异常 " + t);
            }
            JSONObject r;
            try {
                r = cloudProvision(context);
            } catch (Throwable t) {
                r = new JSONObject().put("ok", false).put("msg", "云端开通异常: " + t);
            }
            JSONObject out = new JSONObject();
            try {
                out.put("action", "downloaded").put("preLinked", preLinked)
                        .put("log", r.optString("log", ""));
                if (r.optBoolean("ok", false)) {
                    DigitalKeyMaterial nm = repo.get();
                    boolean linkAuth = false;
                    if (preLinked && nm != null) {
                        try {
                            linkAuth = eng.authOnExistingLink(nm, 20000L);
                        } catch (Throwable t) {
                            SxLog.w("BleBridge", "下载后链路认证异常 " + t);
                        }
                    }
                    String msg = "已自动下载并安装数字钥匙";
                    if (linkAuth) msg += "（先连车，同一链路已完成双向认证）";
                    else if (preLinked) msg += "（先连车，但链路认证未通过，请在车旁重试控车）";
                    else msg += "（未能先连车，按普通流程下载）";
                    out.put("ok", true)
                            .put("msg", msg)
                            .put("linkAuth", linkAuth)
                            .put("summary", r.optString("summary", ""))
                            .put("notAfter", new DigitalKeyRepository(context).notAfter());
                } else {
                    if (preLinked) {
                        try { eng.release(); } catch (Throwable ignored) { SxLog.quiet("BleBridge", ignored); }
                    }
                    out.put("ok", false)
                            .put("msg", "钥匙下载未成功（现有钥匙未改动，仍可正常控车）：" + r.optString("msg", "未知"));
                }
            } catch (Throwable ignored) { SxLog.quiet("BleBridge", ignored); }
            return out;
        }
    }

    public static JSONObject exec(Context context, String command) throws Exception {
        JSONObject o = new JSONObject();
        BleEngine.Command cmd = BleEngine.Command.from(command);
        if (cmd == null) {
            try {
                o.put("ok", false).put("msg", "不支持的蓝牙指令：" + command);
            } catch (Throwable ignored) { SxLog.quiet("BleBridge", ignored); }
            return o;
        }
        if (!BlePermissions.hasAll(context)) {
            try {
                o.put("ok", false).put("msg", BlePermissions.userMessage(context));
            } catch (Throwable ignored) { SxLog.quiet("BleBridge", ignored); }
            return o;
        }
        if (!BlePermissions.adapterEnabled(context)) {
            try {
                o.put("ok", false).put("msg", "请先开启手机蓝牙");
            } catch (Throwable ignored) { SxLog.quiet("BleBridge", ignored); }
            return o;
        }
        // 点击解锁/锁车等蓝牙操作时，自动判断钥匙是否存在/到期，缺失即云端补下载安装
        DigitalKeyRepository repo = new DigitalKeyRepository(context);
        DigitalKeyMaterial m = repo.get();
        if (m == null || !m.isValid() || repo.isExpired()) {
            JSONObject ek = ensureKey(context, false);
            if (!ek.optBoolean("ok", false)) {
                try {
                    o.put("ok", false).put("timeout", false).put("needKey", true)
                            .put("msg", ek.optString("msg", "数字钥匙不可用"))
                            .put("log", ek.optString("log", ""));
                } catch (Throwable ignored) { SxLog.quiet("BleBridge", ignored); }
                return o;
            }
            m = repo.get();
        }
        if (m == null) {
            try {
                o.put("ok", false).put("msg", "数字钥匙不可用");
            } catch (Throwable ignored) { SxLog.quiet("BleBridge", ignored); }
            return o;
        }
        BleEngine e = engine(context);
        final DigitalKeyMaterial key = m;
        // 硬超时看门狗：引擎内部已有 25 秒总闸，这里再兜一层（30 秒），
        // 万一底层 connect/send 卡死也能强制打断，保证界面一定拿到结果而不是一直等。
        boolean ok;
        java.util.concurrent.ExecutorService pool =
                java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                    Thread t = new Thread(r, "ble-exec-watchdog");
                    t.setDaemon(true);
                    return t;
                });
        try {
            java.util.concurrent.Future<Boolean> f = pool.submit(() -> e.execute(key, cmd));
            ok = Boolean.TRUE.equals(f.get(EXEC_HARD_TIMEOUT_SEC,
                    java.util.concurrent.TimeUnit.SECONDS));
        } catch (java.util.concurrent.TimeoutException te) {
            e.abortHard("超时阻断：蓝牙控车在 " + EXEC_HARD_TIMEOUT_SEC + " 秒内未完成，已强制中止");
            ok = false;
        } catch (Throwable t) {
            e.abortHard("控车异常中断：" + t);
            ok = false;
        } finally {
            pool.shutdownNow();
        }
        try {
            String msg;
            if (ok) {
                msg = "「" + cmdLabel(cmd) + "」已下发成功，车辆已确认（9000）";
            } else if (e.lastTimeout()) {
                msg = e.lastError();
            } else {
                msg = e.lastError().isEmpty() ? "车辆未确认执行" : e.lastError();
            }
            o.put("ok", ok)
                    .put("timeout", e.lastTimeout())
                    .put("connected", e.isSessionValid())
                    .put("gattConnected", e.isGattConnected())
                    .put("state", e.state())
                    .put("cmd", cmd.apiName)
                    .put("result", e.lastResult())
                    .put("rssi", e.lastRssi() == Integer.MIN_VALUE ? 0 : e.lastRssi())
                    .put("distance", e.lastDistance())
                    .put("msg", msg)
                    .put("log", e.drainLog());
        } catch (Throwable ignored) { SxLog.quiet("BleBridge", ignored); }
        return o;
    }

    private static String cmdLabel(BleEngine.Command cmd) {
        switch (cmd) {
            case UNLOCK: return "解锁";
            case LOCK: return "锁车";
            case WINDOW_DOWN: return "开窗";
            case WINDOW_UP: return "关窗";
            case SEARCH: return "鸣笛寻车";
            case TRUNK: return "开尾门";
            case TRUNK_CLOSE: return "关尾门";
            default: return cmd.apiName;
        }
    }

    /**
     * 云端自助申请/下载蓝牙钥匙：用 SxKey 内置 mTLS 直接访问 dck3 完成
     * registerSdk → 对账/申请(reqVkey) → 下载(reqVkDownload)，成功后写入本地钥匙库。
     * 需要 ARM64 真机 + 原生 so；服务端要求 CHANGAN CA 客户端证书，
     * 调试签名环境下 tlsConnect 可能被许可挡住（返回 -1），届时给出明确诊断。
     */
    public static JSONObject cloudProvision(Context context) throws Exception {
        JSONObject o = new JSONObject();
        final StringBuilder log = new StringBuilder();
        try {
            android.content.SharedPreferences sp = context.getSharedPreferences("carctrl", Context.MODE_PRIVATE);
            // 优先用账号态 token；仅当账号态缺失时回退旧版钥匙通道 token 兼容历史数据，
            // 做到「一次验证码登录，车况 / 控车 / 钥匙申请全都能跑」。
            String token = sp.getString("token", "");
            String src = "account";
            if (token == null || token.isEmpty()) {
                token = sp.getString("kc_token", "");
                src = "kc";
            }
            if (token == null || token.isEmpty()) {
                o.put("ok", false).put("needKcLogin", true)
                        .put("msg", "登录已失效：请重新登录后再申请蓝牙钥匙")
                        .put("log", log.toString());
                return o;
            }
            log.append("token 通道: ").append(src).append('\n');
            o.put("tokenSrc", src);
            String vin = sp.getString("vin", "");
            // 直接走云端签发通道：车机蓝牙地址随签发/下载响应一起回来，不把它当下载前置条件。
            final com.suixing.carctrl.cloud.CloudKeyProvisioner.Listener listener =
                    line -> log.append(line).append('\n');
            com.suixing.carctrl.cloud.CloudKeyProvisioner prov =
                    new com.suixing.carctrl.cloud.CloudKeyProvisioner(context, listener);
            com.suixing.carctrl.cloud.CloudKeyProvisioner.Result r = prov.provision(token, vin);
            o.put("ok", r.ok).put("msg", r.msg);
            if (r.ok && r.chanVk1 != null && !r.chanVk1.isEmpty()) {
                try {
                    DigitalKeyMaterial m = new DigitalKeyRepository(context)
                            .importKey(r.chanVk1, "cloud", r.notBefore, r.notAfter);
                    o.put("imported", m != null).put("summary", m == null ? "" : m.maskedSummary())
                            .put("notAfter", new DigitalKeyRepository(context).notAfter());
                    if (m == null) {
                        o.put("ok", false).put("msg", "钥匙已下载但本地导入失败");
                    }
                } catch (Throwable t) {
                    o.put("ok", false).put("msg", "钥匙导入失败: " + t);
                }
            }
        } catch (Throwable t) {
            o.put("ok", false).put("msg", "云端开通异常: " + t);
        }
        o.put("log", log.toString());
        return o;
    }

    /** 开关「近车自动解锁」：开启后前台服务持续检测，蓝牙信号达到阈值并保持 3 秒后自动解锁。 */
    public static JSONObject autoUnlock(Context context, boolean enable) throws Exception {
        JSONObject o = new JSONObject();
        try {
            // 没权限就开不起来：与其让开关"打开"但后台一直扫描失败，不如当场拒绝并说清原因
            if (enable && !BlePermissions.hasAll(context)) {
                return o.put("ok", false).put("enabled", false)
                        .put("msg", "缺少蓝牙权限：请先在系统设置里允许「附近设备」，再打开近车自动解锁");
            }
            context.getSharedPreferences("dk_vkey", Context.MODE_PRIVATE).edit()
                    .putBoolean(com.suixing.carctrl.ble.NearUnlockService.PREF_ENABLED, enable).apply();
            android.content.SharedPreferences sp = context.getSharedPreferences("dk_vkey", Context.MODE_PRIVATE);
            if (enable) {
                com.suixing.carctrl.ble.NearUnlockService.start(context);
            } else if (!sp.getBoolean(com.suixing.carctrl.ble.NearUnlockService.PREF_AUTO_LOCK, false)
                    && !com.suixing.carctrl.ble.NearUnlockService.autoWindowOn(sp)) {
                com.suixing.carctrl.ble.NearUnlockService.stop(context);
            }
            o.put("ok", true)
                    .put("enabled", enable)
                    .put("intervalSec", com.suixing.carctrl.ble.NearUnlockService.intervalSec(context))
                    .put("msg", enable ? "近车自动解锁已开启：每 "
                            + com.suixing.carctrl.ble.NearUnlockService.intervalSec(context)
                            + " 秒检测一次，信号达到 -65 dBm 并持续 3 秒自动解锁（发动机运行时不下发）"
                            : "近车自动解锁已关闭");
        } catch (Throwable t) {
            o.put("ok", false).put("enabled", false).put("msg", "设置失败：" + t);
        }
        return o;
    }

    /** 用户自定义后台扫描间隔（秒，15~86400）；间隔越短越耗电。修改后下一轮生效。 */
    public static JSONObject setAutoInterval(Context context, long seconds) throws Exception {
        JSONObject o = new JSONObject();
        long sec = Math.max(15, Math.min(seconds, 86400L));
        try {
            context.getSharedPreferences("dk_vkey", Context.MODE_PRIVATE).edit()
                    .putLong(com.suixing.carctrl.ble.NearUnlockService.PREF_INTERVAL_SEC, sec).apply();
            // 让正在运行的前台服务立即按新间隔重排定时（不改动任何开关）
            android.content.SharedPreferences sp = context.getSharedPreferences("dk_vkey", Context.MODE_PRIVATE);
            if (sp.getBoolean(com.suixing.carctrl.ble.NearUnlockService.PREF_ENABLED, false)
                    || sp.getBoolean(com.suixing.carctrl.ble.NearUnlockService.PREF_AUTO_LOCK, false)
                    || com.suixing.carctrl.ble.NearUnlockService.autoWindowOn(sp)) {
                com.suixing.carctrl.ble.NearUnlockService.start(context);
            }
            o.put("ok", true).put("seconds", sec)
                    .put("msg", "后台扫描间隔已设为 " + sec + " 秒（间隔越短越耗电，建议 ≥60 秒）");
        } catch (Throwable t) {
            o.put("ok", false).put("msg", "设置失败：" + t);
        }
        return o;
    }

    /** 离车自动上锁：蓝牙断开/超出范围后，熄火且未落锁则经网络下发锁车。 */
    public static JSONObject autoLock(Context context, boolean enable) throws Exception {
        JSONObject o = new JSONObject();
        try {
            android.content.SharedPreferences sp = context.getSharedPreferences("dk_vkey", Context.MODE_PRIVATE);
            sp.edit().putBoolean(com.suixing.carctrl.ble.NearUnlockService.PREF_AUTO_LOCK, enable).apply();
            boolean nearUnlock = sp.getBoolean(com.suixing.carctrl.ble.NearUnlockService.PREF_ENABLED, false);
            boolean autoLock = sp.getBoolean(com.suixing.carctrl.ble.NearUnlockService.PREF_AUTO_LOCK, false);
            boolean autoWin = com.suixing.carctrl.ble.NearUnlockService.autoWindowOn(sp);
            if (enable || nearUnlock || autoLock || autoWin) com.suixing.carctrl.ble.NearUnlockService.start(context);
            else com.suixing.carctrl.ble.NearUnlockService.stop(context);
            // 锁车/关窗都是加密下发，控车码是必要条件：没设置时后台每轮都会被云端拒绝，
            // 用户只会看到「自动上锁失败」，所以在打开开关时就把原因说清楚
            boolean pinReady = com.suixing.carctrl.ApiBridge.hasPin(context);
            String msg = enable
                    ? "离车自动上锁已开启：蓝牙断开且熄火未落锁时自动网络上锁"
                            + (pinReady ? "" : "（本机还没设置控车码，锁车和关窗会下发失败，请先在控车页设置控车码）")
                    : "离车自动上锁已关闭";
            o.put("ok", true)
                    .put("enabled", enable)
                    .put("pinReady", pinReady)
                    .put("msg", msg);
        } catch (Throwable t) {
            o.put("ok", false).put("enabled", false).put("msg", "设置失败：" + t);
        }
        return o;
    }

    /** 离车自动关窗：独立开关，与自动上锁解耦；离车确认熄火且有窗开时经网络下发关窗。 */
    public static JSONObject autoWindow(Context context, boolean enable) throws Exception {
        JSONObject o = new JSONObject();
        try {
            android.content.SharedPreferences sp = context.getSharedPreferences("dk_vkey", Context.MODE_PRIVATE);
            sp.edit().putBoolean(com.suixing.carctrl.ble.NearUnlockService.PREF_AUTO_WINDOW, enable).apply();
            boolean nearUnlock = sp.getBoolean(com.suixing.carctrl.ble.NearUnlockService.PREF_ENABLED, false);
            boolean autoLock = sp.getBoolean(com.suixing.carctrl.ble.NearUnlockService.PREF_AUTO_LOCK, false);
            if (enable || nearUnlock || autoLock) com.suixing.carctrl.ble.NearUnlockService.start(context);
            else com.suixing.carctrl.ble.NearUnlockService.stop(context);
            boolean pinReady = com.suixing.carctrl.ApiBridge.hasPin(context);
            String msg = enable
                    ? "离车自动关窗已开启：离车确认熄火且有窗开着时自动关窗"
                            + (pinReady ? "" : "（本机还没设置控车码，关窗会下发失败，请先在控车页设置控车码）")
                    : "离车自动关窗已关闭：只上锁，不再自动关窗";
            o.put("ok", true)
                    .put("enabled", enable)
                    .put("pinReady", pinReady)
                    .put("msg", msg);
        } catch (Throwable t) {
            o.put("ok", false).put("enabled", false).put("msg", "设置失败：" + t);
        }
        return o;
    }

    /** 开关系统级静默扫描（PendingIntent + MAC 过滤）。 */
    public static JSONObject setBgScan(Context context, boolean enable) throws Exception {
        JSONObject o = new JSONObject();
        try {
            context.getSharedPreferences("dk_vkey", Context.MODE_PRIVATE)
                    .edit().putBoolean(com.suixing.carctrl.ble.BleBackgroundScan.PREF_BG_SCAN, enable).apply();
            com.suixing.carctrl.ble.BleBackgroundScan.stop(context);
            o.put("ok", true).put("enabled", false)
                    .put("msg", "已回退应用直连模式，系统级静默扫描已停用");
        } catch (Throwable t) {
            o.put("ok", false).put("msg", String.valueOf(t));
        }
        return o;
    }

    /**
     * 打开系统「自启动 / 后台运行」管理页（小米/Redmi 跳自启动管理，其它厂商退到应用详情）。
     * 系统自启动权限是「开机自启 + 划掉后台仍能恢复蓝牙服务」的前提，无法用代码读取开关状态，只能引导用户开启。
     */
    public static JSONObject openAutoStart(Context context) {
        JSONObject o = new JSONObject();
        try {
            android.content.Context ctx = context.getApplicationContext();
            String mf = android.os.Build.MANUFACTURER == null ? ""
                    : android.os.Build.MANUFACTURER.toLowerCase(java.util.Locale.ROOT);
            boolean opened = false;
            if (mf.contains("xiaomi") || mf.contains("redmi")) {
                String[][] comps = {
                        {"com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"},
                        {"com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartActivity"},
                };
                for (String[] c : comps) {
                    try {
                        android.content.Intent it = new android.content.Intent()
                                .setComponent(new android.content.ComponentName(c[0], c[1]))
                                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                        ctx.startActivity(it);
                        opened = true;
                        break;
                    } catch (Throwable ignored) { SxLog.quiet("BleBridge", ignored); }
                }
                if (!opened) {
                    try {
                        android.content.Intent it = new android.content.Intent("miui.intent.action.OP_AUTO_START")
                                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                        ctx.startActivity(it);
                        opened = true;
                    } catch (Throwable ignored) { SxLog.quiet("BleBridge", ignored); }
                }
            }
            if (!opened) {
                try {
                    android.content.Intent it = new android.content.Intent(
                            android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                            .setData(android.net.Uri.parse("package:" + ctx.getPackageName()))
                            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                    ctx.startActivity(it);
                    opened = true;
                } catch (Throwable ignored) { SxLog.quiet("BleBridge", ignored); }
            }
            o.put("ok", opened)
                    .put("msg", opened
                            ? "请在系统设置中允许本应用「自启动」和「后台运行」，这样划掉后台/重启手机后也能自动恢复蓝牙感应"
                            : "无法打开自启动设置，请手动到系统设置 → 应用 → 自启动 中允许本应用");
        } catch (Throwable t) {
            try { o.put("ok", false).put("msg", "打开自启动设置失败：" + t); } catch (Throwable ignored) { SxLog.quiet("BleBridge", ignored); }
        }
        return o;
    }

    /** 运行期状态自检：只回引擎加载情况与当前后端，不含协议向量与设备标识。 */
    public static JSONObject selfTest(Context context) throws Exception {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", true)
                    .put("nativeLoaded", com.com.forpro.guard.handlers.CYWALLController.isLoaded())
                    .put("backend", SxKey.get(context).backend());
        } catch (Throwable t) {
            o.put("ok", false).put("msg", String.valueOf(t));
        }
        return o;
    }

    /**
     * 按已绑定地址做一次建链验证：不做任何扫描/搜索，只用用户填写的车机真实地址
     * 走 SELECT AID + 本机数字钥匙双向认证 9000，通过即说明地址正确、链路可用。
     */
    public static JSONObject startAutoBind(Context context) {
        JSONObject o = new JSONObject();
        try {
            if (autoBindRunning) {
                return o.put("ok", true).put("running", true).put("msg", "连接验证进行中…");
            }
            final DigitalKeyMaterial m = new DigitalKeyRepository(context).get();
            autoBindRunning = true;
            autoBindNote = "正在用已绑定地址连接…";
            final Context app = context.getApplicationContext();
            SxTask.run("carctrl-autobind", () -> {
                try {
                    String mac = BleScanner.knownMac(app);
                    if (mac.isEmpty()) {
                        autoBindNote = "还没填车机地址：请点「车机蓝牙地址」填写车机的真实蓝牙地址";
                        return;
                    }
                    if (m == null) {
                        autoBindNote = "已填地址 " + mac + "，但本地还没有数字钥匙，暂不做认证";
                        return;
                    }
                    BleEngine e = engine(app);
                    boolean ok = e.connect(m, System.currentTimeMillis() + 40000L);
                    autoBindNote = ok
                            ? ("✅ 连接并通过认证 " + mac)
                            : ("地址 " + mac + " 未通过：" + (e.lastError().isEmpty() ? "连接超时或认证失败" : e.lastError()));
                } catch (Throwable t) {
                    autoBindNote = "连接验证异常：" + t;
                } finally {
                    autoBindRunning = false;
                }
            });
            o.put("ok", true).put("running", true).put("msg", "已开始按已绑定地址连接验证");
        } catch (Throwable t) {
            autoBindRunning = false;
            try { o.put("ok", false).put("msg", "启动连接验证失败：" + t); } catch (Throwable ignored) { SxLog.quiet("BleBridge", ignored); }
        }
        return o;
    }

    /**
     * 自动找车：扫一轮附近广播，按「已记指纹 → 广播里的本车 VIN → 车机广播特征 → 强度穷举」的顺序确认车机，
     * 任一步命中即绑定该地址，随后立刻用本地钥匙做一次双向认证，成功即视为真连通。
     * 全程在后台跑（扫描 + 逐条建链探测），界面每 2 秒读 status 里的 autoFind* 字段看进度。
     */
    public static JSONObject startAutoFind(Context context) {
        JSONObject o = new JSONObject();
        try {
            if (autoFindRunning) {
                return o.put("ok", true).put("running", true).put("msg", autoFindNote);
            }
            autoFindRunning = true;
            autoFindNote = "正在扫描附近蓝牙广播…";
            final Context app = context.getApplicationContext();
            SxTask.run("carctrl-autofind", () -> {
                try {
                    VehicleAutoFinder.Found f = VehicleAutoFinder.find(app, 8000L,
                            VehicleAutoFinder.DEFAULT_RSSI_FLOOR, VehicleAutoFinder.DEFAULT_MAX_PROBE,
                            VehicleAutoFinder.DEFAULT_PER_PROBE_MS, line -> autoFindNote = line);
                    if (!f.ok()) {
                        autoFindNote = "没找到车机：" + f.error;
                        return;
                    }
                    autoFindNote = "已绑定地址（" + f.how + "，" + f.rssi + "dBm），正在用它认证…";
                    DigitalKeyMaterial m = new DigitalKeyRepository(app).get();
                    if (m == null) {
                        autoFindNote = "已自动绑定车机地址，但本地还没有数字钥匙，先下载钥匙";
                        return;
                    }
                    BleEngine e = engine(app);
                    e.setTargetMac(f.mac);
                    boolean ok = e.connect(m, System.currentTimeMillis() + 45000L);
                    autoFindNote = ok
                            ? ("✅ 已自动找到车机并连上（" + f.how + "，" + f.rssi + "dBm）")
                            : ("地址已绑定，但认证未通过：" + (e.lastError().isEmpty() ? "超时" : e.lastError()));
                } catch (Throwable t) {
                    autoFindNote = "自动找车异常：" + t;
                } finally {
                    autoFindRunning = false;
                }
            });
            return o.put("ok", true).put("running", true).put("msg", "已开始扫描并逐个地址确认车机");
        } catch (Throwable t) {
            autoFindRunning = false;
            try { o.put("ok", false).put("msg", "启动自动找车失败：" + t); } catch (Throwable ignored) { SxLog.quiet("BleBridge", ignored); }
        }
        return o;
    }

    /** 自动找车进度（界面轮询用）。 */
    public static JSONObject autoFindStatus() {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", true).put("running", autoFindRunning).put("note", autoFindNote);
        } catch (Throwable t) {
            SxLog.quiet("BleBridge", t);
        }
        return o;
    }

    /** 手动绑定车机 BLE 地址（不写死默认值）：清空当前会话，下次控车直连该地址。 */
    public static JSONObject bindMac(Context context, String mac) {
        JSONObject o = new JSONObject();
        try {
            String up = mac == null ? "" : mac.trim().toUpperCase(java.util.Locale.ROOT);
            if (!BleScanner.bindMac(context, up)) {
                o.put("ok", false).put("msg", "MAC 格式错误，应为 XX:XX:XX:XX:XX:XX");
            } else {
                sharedEngine(context).release();
                o.put("ok", true).put("vehicleMac", up)
                        .put("msg", "已绑定车辆蓝牙地址 " + up + "，靠近车辆后可直接连接");
            }
        } catch (Throwable t) {
            try { o.put("ok", false).put("msg", "绑定失败：" + t); } catch (Throwable ignored) { SxLog.quiet("BleBridge", ignored); }
        }
        return o;
    }

    /** 清除已绑定的车辆地址，之后按新填写的地址连接。 */    public static JSONObject clearMac(Context context) {
        JSONObject o = new JSONObject();
        try {
            BleScanner.clearSavedMac(context);
            BleEngine eng = sharedEngine(context);
            // 只清 prefs 不够：引擎内存里的 targetMac 会让「清除」后下一个请求
            // 仍按旧地址去连（表现为清完又自己绑回来），所以连内存目标一起清。
            eng.setTargetMac(null);
            eng.release();
            o.put("ok", true).put("msg", "已清除车辆蓝牙地址，靠近车辆后重新扫描识别");
        } catch (Throwable t) {
            try { o.put("ok", false).put("msg", "清除失败：" + t); } catch (Throwable ignored) { SxLog.quiet("BleBridge", ignored); }
        }
        return o;
    }
}
