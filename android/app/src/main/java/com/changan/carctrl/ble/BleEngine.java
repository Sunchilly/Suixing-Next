package com.changan.carctrl.ble;

import com.changan.carctrl.SxLog;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import com.changan.carctrl.engine.sxkey.SxKey;
import com.changan.carctrl.engine.protocol.FrameCodec;
import com.changan.carctrl.engine.protocol.PlainCodec;
import com.changan.carctrl.key.DigitalKeyMaterial;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;

/**
 * 纯 Java 控车会话引擎：建链、认证、证书写入、指令下发。
 * 只调用本仓库的协议层与 SxKey 门面。
 */
public final class BleEngine {
    private static final String TAG = "BleEngine";
    private static final long SESSION_TTL_MS = BleTimeouts.SESSION_TTL_MS;
    /**
     * SELECT AID 之后到下发 AUTH 之间的就绪等待（毫秒）。
     * 车机选卡后需要一小段准备时间：紧接着发 AUTH 会被直接判 0x6982（安全状态不满足），
     * 静默等约 2.5 秒再发可稳定通过（真机连测 2/2）。
     */
    private static final long AUTH_SETTLE_MS = 2500L;
    /** 单次控车总超时：超过立即中止并提示（超时阻断），避免界面长时间无反馈。 */
    public static final long COMMAND_TIMEOUT_MS = BleTimeouts.COMMAND_MS;
    /** 单次建链超时上限（含已记住地址直连 / 扫描 / 系统候选 / 认证）。 */
    public static final long CONNECT_TIMEOUT_MS = BleTimeouts.LINK_MS;
    /**
     * 建链预算的层级与数值统一定义在 {@link BleTimeouts}，这里只做别名，保留原有字段名供外部引用。
     * 车机深度休眠时一次尝试等 6s 未回连即放弃，交给下一轮退避，比死等总预算更快给出可用反馈。
     */
    private static final long CONNECT_FIRST_ATTEMPT_MS = BleTimeouts.ATTEMPT_FIRST_MS;
    private static final long CONNECT_RETRY_ATTEMPT_MS = BleTimeouts.ATTEMPT_RETRY_MS;
    /** 建链失败后定向唤醒的等待窗口。 */
    private static final long CONNECT_WAKE_WINDOW_MS = BleTimeouts.WAKE_WINDOW_MS;
    /** 失败重试间隔。 */
    private static final long RETRY_DELAY_MS = BleTimeouts.RETRY_DELAY_MS;
    /** 引擎日志缓冲上限（字符），防止后台长效连接长期运行时无限增长。 */
    private static final int LOG_MAX_CHARS = 64 * 1024;
    /** 心跳间隔（秒）：认证后按此节奏发 0x0E/0x01 心跳，避免 MCU 侧会话被判空闲。 */
    private static final long HEARTBEAT_INTERVAL_MS = 12_000L;
    /** 调试开关：认证后穷举控制平面帧形态（定位 IV / MAC 规则），已定案：mode=2 + 全0 IV，置回 false。 */
    private static final boolean PROBE_CONTROL = false;
    private long lastHeartbeatAt;
    private String lastHeartbeatMsg = "";

    public enum Command {
        UNLOCK(0, "UNLOCK", "UnLockDoor"),
        LOCK(1, "LOCK", "LockDoor"),
        WINDOW_DOWN(2, "WINDOW_DOWN", "OpenWindow"),
        WINDOW_UP(3, "WINDOW_UP", "CloseWindow"),
        SEARCH(4, "SEARCH", "RemoteSearchCar"),
        TRUNK(5, "TRUNK", "OpenTrunk"),
        TRUNK_CLOSE(6, "TRUNK_CLOSE", "CloseTrunk");

        public final int index;
        public final String oiName;
        public final String apiName;

        Command(int index, String oiName, String apiName) {
            this.index = index;
            this.oiName = oiName;
            this.apiName = apiName;
        }

        public static Command from(String name) {
            if (name == null) {
                return null;
            }
            String n = name.trim().toUpperCase(java.util.Locale.ROOT)
                    .replace("-", "_").replace(" ", "_");
            for (Command c : values()) {
                if (c.oiName.equalsIgnoreCase(n) || c.apiName.equalsIgnoreCase(n)) {
                    return c;
                }
            }
            return null;
        }
    }

    private final Context ctx;
    private BleGattClient client;
    private Session session;
    /** 功能设置帧变体轮换序号：每次认证成功换下一个变体，连四次覆盖 v0~v3。 */
    private static final java.util.concurrent.atomic.AtomicInteger SETTING_VARIANT_SEQ =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private final StringBuilder log = new StringBuilder();
    private volatile String state = "idle";      // idle / connecting / connected
    private volatile String lastResult = "";     // ok / timeout / failed
    private volatile String lastError = "";
    private volatile long lastEventAt = 0L;
    private volatile String targetMac = null;    // 自动发现/记住的车辆 BLE MAC
    private volatile int lastRssi = Integer.MIN_VALUE;
    private volatile double lastDistance = -1;
    private volatile boolean busy = false;
    private volatile String lastAttemptError = "";

    /** 是否正在执行控车/建链（供后台近车服务避让，避免后台扫描抢占正在进行的连接）。 */
    public boolean isBusy() {
        return busy;
    }

    public interface Sink {
        void onLog(String line);
    }

    private final Sink sink;

    public BleEngine(Context context, Sink sink) {
        this.ctx = context.getApplicationContext();
        this.sink = sink;
    }

    /**
     * GATT 链路是否已建立（系统托管 autoConnect 连上即 true）。
     * 注意：系统托管连上后尚未完成双向认证，不代表可直接控车；认证态请用 isSessionValid()。
     */
    public boolean isGattConnected() {
        if (session != null && session.client != null && session.client.isConnected()) {
            return true;
        }
        return client != null && client.isConnected();
    }

    /** 是否可立即下发控车指令：只要有已认证会话且链路在就算可用。
     *  不再按 5 分钟 TTL 判过期——提前重认证会让每次点控车都多等 2~4 秒；
     *  车机侧真过期时，execute 收到未确认会自动原地补认证并重发。 */
    public boolean isSessionValid() {
        return session != null && session.client != null && session.client.isConnected();
    }

    /** 会话距今是否仍在 5 分钟内（仅诊断/展示用，控车不再依赖它）。 */
    public boolean isSessionFresh() {
        return session != null && System.currentTimeMillis() - session.createdAt < SESSION_TTL_MS;
    }

    /** 兼容旧调用：链路已连接（GATT 已建立）；认证态请用 isSessionValid()。 */
    public boolean isConnected() {
        return isGattConnected();
    }

    /**
     * 系统托管挂起连接已停用：回退应用内直连模式。
     * 保留方法仅用于兼容旧调用，始终返回 false；需要连接时统一走 connect(m) 主动建链。
     */
    public synchronized boolean ensureSystemConnect() {
        log("系统托管连接已停用（回退应用直连模式）");
        return false;
    }

    /** 从当前链路读一次 RSSI 并缓存（供近车服务复用系统托管连接时判断距离）。 */
    public int refreshRssi() {
        int r = Integer.MIN_VALUE;
        try {
            if (session != null && session.client != null) r = session.client.readRssi(1200);
            else if (client != null) r = client.readRssi(1200);
        } catch (Throwable ignored) { SxLog.quiet("BleEngine", ignored); }
        if (r != Integer.MIN_VALUE && r != 0) updateRssi(r);
        return r;
    }

    /** 引擎状态：idle / connecting / linked（链路已连待认证）/ connected（会话有效）。 */
    public String state() {
        if (isSessionValid()) return "connected";
        if (isGattConnected()) return "linked";
        if ("connected".equals(state)) return "idle";
        return state;
    }

    public String lastResult() {
        return lastResult;
    }

    public String lastError() {
        return lastError;
    }

    public long lastEventAt() {
        return lastEventAt;
    }

    public boolean lastTimeout() {
        return "timeout".equals(lastResult);
    }

    /** 指定目标车辆 MAC（由扫描或近车服务传入）；为空时建链前自动扫描发现。 */
    public void setTargetMac(String mac) {
        this.targetMac = (mac == null || mac.isEmpty()) ? null : mac.toUpperCase(java.util.Locale.ROOT);
    }

    public String targetMac() {
        return targetMac;
    }

    public int lastRssi() {
        return lastRssi;
    }

    public double lastDistance() {
        return lastDistance;
    }

    public void updateRssi(int rssi) {
        if (rssi != Integer.MIN_VALUE && rssi != 0) {
            lastRssi = rssi;
            lastDistance = BleScanner.distanceMeters(rssi);
        }
    }

    public String drainLog() {
        synchronized (log) {
            String s = log.toString();
            log.setLength(0);
            return s;
        }
    }

    private void log(String s) {
        // 后台长效连接会持续写日志，必须限长，否则长时间运行内存只增不减
        synchronized (log) {
            log.append(s).append('\n');
            if (log.length() > LOG_MAX_CHARS) {
                log.delete(0, log.length() - LOG_MAX_CHARS);
            }
        }
        SxLog.i(TAG, s);
        if (sink != null) {
            try {
                sink.onLog(s);
            } catch (Throwable ignored) { SxLog.quiet("BleEngine", ignored); }
        }
    }

    /** 准备 SxKey 引擎并把钥匙材料写入安全存储。 */
    public boolean prepare(DigitalKeyMaterial m) {
        SxKey cy = SxKey.get(ctx);
        int rc = cy.init(null, log);
        log("SxKey 引擎=" + cy.backend() + " init rc=" + rc);
        if (m == null) {
            log("未安装数字钥匙");
            return false;
        }
        try {
            byte[] wrap = hex(m.wrapKey);
            byte[] priv = hex(m.privateKey);
            byte[] kcom = hex(m.kcom);
            if (wrap != null && wrap.length > 0) {
                log("saveWrappedKey=" + cy.saveWrappedKey(wrap, wrap.length));
            }
            if (priv != null && priv.length > 0) {
                log("savePrivateKey=" + cy.savePrivateKey(priv, priv.length));
            }
            if (kcom != null && kcom.length > 0) {
                log("saveKcom=" + cy.saveKcom(kcom, kcom.length, m.krIndex));
            }
            cy.storageWrite("sxkeyId", m.sxKeyId);
            return true;
        } catch (Throwable t) {
            log("钥匙写入异常 " + t);
            return false;
        }
    }

    /** 建链 + 双向认证；成功后会话可复用 5 分钟。 */
    public synchronized boolean connect(DigitalKeyMaterial m) {
        return connect(m, System.currentTimeMillis() + CONNECT_TIMEOUT_MS);
    }

    /**
     * 建链 + 双向认证。优先级（不写死任何地址，既保证"已学地址秒连"，也保证换车/分享后自动重新识别）：
     *  1) 调用方指定地址（近车服务扫描命中 / 手动绑定）→ 直接连该地址；
     *  2) 已记住的车辆地址池（最近验证通过的在最前）→ 直接连，不等扫描，干脆利落；
     *  3) 无过滤扫描 + 车机服务 UUID 过滤扫描 → rankVehicles 打分 → 依次尝试前 2 台；
     *  4) 广播无特征时探测信号最强的 1~2 台（SELECT AID 校验后才入池）；
     *  5) 本机系统蓝牙已配对列表中的车机候选（读取系统缓存，非硬编码）。
     * 只有 SELECT AID 拿到 SGA（车机协议应答）才把地址写入地址池，认证偶发失败不会抹掉可用地址。
     */
    public synchronized boolean connect(DigitalKeyMaterial m, long deadline) {
        // 只要 GATT 链路还在就直接复用，不再按 5 分钟 TTL 提前重认证：
        // 二次认证会多花 2~4 秒，用户点一下控车按钮不该先等一次握手。
        // 真过期了车机会在指令上拒绝，runExecute 会原地补认证后立刻重发。
        if (session != null && session.client != null && session.client.isConnected()) {
            log("复用已有会话（链路保持中）");
            state = "connected";
            return true;
        }
        release();
        lastAttemptError = "";
        if (System.currentTimeMillis() >= deadline) {
            return failConnect("超时阻断：建链开始前已超时");
        }
        if (!prepare(m)) {
            state = "idle";
            return false;
        }
        FrameCodec.resetSeq();

        // 1) 指定目标地址（近车服务传入 / 重试已确定车辆）
        if (targetMac != null) {
            String mac = targetMac;
            long budget = Math.max(1200L, Math.min(deadline - System.currentTimeMillis(), CONNECT_WAKE_WINDOW_MS));
            if (attemptConnect(m, mac, deadline, budget)) return connectSuccess(mac);
            targetMac = null;
            return failConnect(lastAttemptError.isEmpty() ? "连接车辆失败" : lastAttemptError);
        }

        // 2) 已记住地址池：直接连，不等待扫描
        java.util.List<String> learned = BleScanner.knownMacs(ctx);
        java.util.Set<String> tried = new java.util.HashSet<>();
        for (int i = 0; i < Math.min(2, learned.size()); i++) {
            String mac = learned.get(i);
            tried.add(mac);
            // 车机对已授权设备可能只发定向广播，普通扫描捕获不到；按已学地址连续重试
            // 等待其可连接窗口（不交给系统托管，仍由 App 主动直连完成 9000 双向认证）。
            for (int retry = 0; retry < 3; retry++) {
                long remain0 = deadline - System.currentTimeMillis();
                if (remain0 < 4500L) break;
                long budget = Math.min(i == 0 ? CONNECT_FIRST_ATTEMPT_MS : CONNECT_RETRY_ATTEMPT_MS, remain0 - 2800L);
                if (budget < 1200L) break;
                log(retry == 0 ? "尝试已记住的车辆 " + SxLog.mac(mac)
                        : "重试已记住的车辆 " + SxLog.mac(mac) + "（" + (retry + 1) + "/3，等待车机可连接窗口）");
                if (attemptConnect(m, mac, deadline, budget)) return connectSuccess(mac);
                if (System.currentTimeMillis() >= deadline) break;
                sleepQuiet(1200);
            }
            if (System.currentTimeMillis() >= deadline) break;
        }

        // 2b) 云端车辆档案中若带 BLE MAC 字段，自动提取为候选并直连验证（无字段则跳过）
        try {
            String carsJson = ctx.getSharedPreferences("carctrl", Context.MODE_PRIVATE)
                    .getString("cars", "");
            if (carsJson != null && !carsJson.isEmpty()) {
                for (String cMac : BleScanner.importMacsFromJson(ctx, new org.json.JSONObject(carsJson))) {
                    long rc = deadline - System.currentTimeMillis();
                    if (rc < 4500L) break;
                    if (!tried.add(cMac)) continue;
                    log("云端车辆档案候选 " + SxLog.mac(cMac));
                    long cb = Math.min(5000L, rc - 2800L);
                    if (cb < 1200L) break;
                    if (attemptConnect(m, cMac, deadline, cb)) return connectSuccess(cMac);
                }
            }
        } catch (Throwable ignored) { SxLog.quiet("BleEngine", ignored); }

        // 2c) 系统蓝牙已配对车机候选：来自 Android 系统配对表（非硬编码，与本应用的
        // DeviceAddress 过滤来源一致），优先直连验证，保证「干脆利落」且不受 MIUI 扫描限制。
        java.util.List<BleScanner.Hit> pairedCandidates = BleScanner.systemCandidates(ctx);
        for (BleScanner.Hit hit : pairedCandidates) {
            long remainP = deadline - System.currentTimeMillis();
            if (remainP < 4500L) break;
            String mac = hit.address.toUpperCase(java.util.Locale.ROOT);
            if (!tried.add(mac)) continue;
            log("系统已配对车机直连 " + SxLog.mac(mac));
            long pb = Math.min(CONNECT_FIRST_ATTEMPT_MS, remainP - 2500L);
            if (pb < 1200L) break;
            if (attemptConnect(m, mac, deadline, pb)) return connectSuccess(mac);
            // 车机广播/可连接窗口可能是间歇的：首次 status=62 时隔 1 秒再直连一次同一地址
            long remainP2 = deadline - System.currentTimeMillis();
            if (remainP2 >= 5000L) {
                sleepQuiet(900);
                long pb2 = Math.min(5000L, remainP2 - 2500L);
                if (pb2 >= 1200L && attemptConnect(m, mac, deadline, pb2)) return connectSuccess(mac);
            }
        }

        // 3) 自动发现车辆（同一链路硬件过滤通道 + 无过滤全占空比扫描）：
        // 过滤扫描带车机服务 UUID 与 OUI 掩码按车机前缀匹配，绕开 MIUI 灭屏/后台对无过滤扫描的限制。
        java.util.List<BleScanner.Hit> allHits = new java.util.ArrayList<>();
        java.util.List<BleScanner.Hit> ranked = new java.util.ArrayList<>();
        long remain = deadline - System.currentTimeMillis();
        if (remain > 2600L) {
            long eachMs = Math.min(2500L, (remain - 1500L) / 2);
            if (eachMs >= 600L) {
                allHits = BleScanner.discoverVehicles(ctx, eachMs, this::log);
                ranked = BleScanner.rankVehicles(ctx, allHits);
                log("自动发现 " + allHits.size() + " 个设备，其中车机候选 " + ranked.size() + " 个");
                if (!allHits.isEmpty()) log("扫描明细 " + BleScanner.describeHits(allHits));
            }
        }
        if (ranked.isEmpty()) {
            log("未识别到车机广播（附近扫描到 " + allHits.size() + " 个 BLE 设备）");
        }
        int tries = 0;
        for (BleScanner.Hit hit : ranked) {
            if (tries >= 2) break;
            String mac = hit.address.toUpperCase(java.util.Locale.ROOT);
            if (!tried.add(mac)) continue;
            long remain2 = deadline - System.currentTimeMillis();
            if (remain2 < 3200L) break;
            log("扫描发现车辆 " + SxLog.mac(mac)
                    + " RSSI=" + hit.rssi + " " + BleScanner.describe(BleScanner.distanceMeters(hit.rssi)));
            updateRssi(hit.rssi);
            if (attemptConnect(m, mac, deadline, remain2)) return connectSuccess(mac);
            tries++;
            if (System.currentTimeMillis() >= deadline) break;
        }

        // 3b) 广播不带可识别特征、或只带「未解析占位地址」时的兜底：
        // 只探测未解析占位地址以外的、信号达标的设备；门槛 -90 覆盖车在几米外的弱信号，
        // 未解析地址(01:00:00:xx)不消耗建链预算。仅 SELECT AID 返回 SGA 才认作车机。
        if (!allHits.isEmpty()) {
            java.util.List<BleScanner.Hit> probes = new java.util.ArrayList<>();
            for (BleScanner.Hit h : allHits) {
                if (h == null || h.address == null) continue;
                if (BleScanner.isUnresolvedAddress(h.address)) continue;
                if (h.rssi == 0 || h.rssi < -90) continue;
                if (tried.contains(h.address.toUpperCase(java.util.Locale.ROOT))) continue;
                probes.add(h);
            }
            probes.sort((a, b) -> Integer.compare(b.rssi, a.rssi));
            int probed = 0;
            for (BleScanner.Hit hit : probes) {
                if (probed >= 3) break;
                long remain3 = deadline - System.currentTimeMillis();
                if (remain3 < 3000L) break;
                String mac = hit.address.toUpperCase(java.util.Locale.ROOT);
                if (!tried.add(mac)) continue;
                log("探测附近设备 " + mac + " RSSI=" + hit.rssi);
                long pb = Math.min(CONNECT_RETRY_ATTEMPT_MS, remain3 - 1500L);
                if (pb < 1200L) break;
                if (attemptConnect(m, mac, deadline, pb)) return connectSuccess(mac);
                probed++;
                if (System.currentTimeMillis() >= deadline) break;
            }
        }
        // 能扫到车机广播却连不上：说明广播地址是未解析的可解析私有地址，真实地址拿不到
        boolean sawAdvert = BleScanner.lastAdvertRssi() != 0
                && System.currentTimeMillis() - BleScanner.lastAdvertAt() < 15000L;
        return failConnect(lastAttemptError.isEmpty()
                ? (sawAdvert
                    ? "扫到车机广播（" + BleScanner.lastAdvertName() + " RSSI=" + BleScanner.lastAdvertRssi()
                      + "），但其广播地址未解析、不可连接：请在「车机蓝牙地址」里绑定一次真实地址，之后按该地址直连"
                    : "附近没搜到车机：车机熄火休眠后会停发广播，点「车机蓝牙地址」可自动搜索或手动绑一次真实地址")
                : lastAttemptError);
    }

    /** 认证成功后收尾：自动绑定已通过本机数字钥匙认证的车机地址（进入地址池）并读一次 RSSI。 */
    private boolean connectSuccess(String mac) {
        targetMac = mac.toUpperCase(java.util.Locale.ROOT);
        if (BleScanner.isUnresolvedAddress(targetMac)) {
            // 广播里的未解析地址会随车机轮换，写进池子只会让下次拿旧地址空连，所以只在本次会话用
            log("✅ 已连接车机（本次广播地址 " + SxLog.mac(targetMac) + "，动态地址不入地址池）");
        } else {
            boolean isNew = !BleScanner.knownMacs(ctx).contains(targetMac);
            BleScanner.saveMac(ctx, targetMac);
            if (isNew) log("✅ 已自动绑定车辆蓝牙地址 " + SxLog.mac(targetMac));
            // 地址确定后交给系统做后台定向扫描：进程被清理也能在车机出现时被拉起
            NearbyScanService.register(ctx, targetMac);
        }
        try {
            if (client != null) updateRssi(client.readRssi(600));
        } catch (Throwable ignored) { SxLog.quiet("BleEngine", ignored); }
        state = "connected";
        return true;
    }

    // ==================== 长效连接（auto-link） ====================
    // 车机广播多为未解析地址：RSSI 可作在场判据，连接必须用绑定过的真实地址。
    // 这里提供：按地址直连、原地续期会话、链路探活读 RSSI。

    /** 按固定地址直连并完成认证，不扫描、不等广播；已认证且地址相同则直接复用。 */
    public synchronized boolean connectDirect(DigitalKeyMaterial m, String mac, long budgetMs) {
        String target = mac == null ? "" : mac.trim().toUpperCase(java.util.Locale.ROOT);
        if (target.isEmpty()) {
            log("长效连接缺少车机地址");
            return false;
        }
        if (isSessionValid() && target.equalsIgnoreCase(String.valueOf(targetMac))) {
            return true;
        }
        release();
        lastAttemptError = "";
        if (!prepare(m)) {
            state = "idle";
            return false;
        }
        targetMac = target;
        long budget = Math.max(2000L, budgetMs);
        long deadline = System.currentTimeMillis() + budget + CONNECT_FIRST_ATTEMPT_MS;
        if (attemptConnect(m, target, deadline, budget)) {
            return connectSuccess(target);
        }
        state = "idle";
        return false;
    }

    /** 链路还在但会话过期（超过 5 分钟）时，原地重新握手，不重连 GATT。 */
    public synchronized boolean renewSession(DigitalKeyMaterial m) {
        return renewSession(m, false);
    }

    /** 强制原地重新握手：跳过「会话仍算有效」的早退，用于车辆已拒绝上一条指令的场景。 */
    public synchronized boolean forceRenewSession(DigitalKeyMaterial m) {
        return renewSession(m, true);
    }

    private synchronized boolean renewSession(DigitalKeyMaterial m, boolean force) {
        if (!force && isSessionValid()) {
            return true;
        }
        BleGattClient c = session != null ? session.client : client;
        if (c == null || !c.isConnected()) {
            return false;
        }
        log("会话已过期，在现有链路上重新认证");
        session = null;
        return handshake(m, System.currentTimeMillis() + 12000L);
    }

    /** 链路是否仍然存在（GATT 层，不代表已认证）。 */
    public boolean isLinked() {
        BleGattClient c = session != null ? session.client : client;
        return c != null && c.isConnected();
    }

    /** 读一次链路 RSSI，同时作为链路探活；失败返回 Integer.MIN_VALUE。 */
    public synchronized int pingLink(int timeoutMs) {
        BleGattClient c = session != null ? session.client : client;
        if (c == null || !c.isConnected()) {
            return Integer.MIN_VALUE;
        }
        int r = Integer.MIN_VALUE;
        try {
            r = c.readRssi(Math.max(400, timeoutMs));
        } catch (Throwable ignored) { SxLog.quiet("BleEngine", ignored); }
        if (r != Integer.MIN_VALUE && r != 0) {
            updateRssi(r);
        }
        return r;
    }

    /** 已记住的车机地址（长效连接优先用它，不再等广播）。 */
    public String learnedMac() {
        java.util.List<String> known = BleScanner.knownMacs(ctx);
        if (!known.isEmpty()) return known.get(0);
        // 池子空、但本次会话已经连上过一台「广播地址会变」的车机：先用内存里的它，失效了就重新扫
        String t = targetMac;
        return (t != null && !t.isEmpty()) ? t : null;
    }

    /** 底层加解密后端标签，便于区分认证失败是链路问题还是引擎问题。 */
    public String backendLabel() {
        try {
            return SxKey.get(ctx).backend();
        } catch (Throwable t) {
            return "unknown";
        }
    }

    /**
     * 「先连车再下载钥匙」用的预连接：只做 GATT 建链 + SELECT AID，不需要钥匙材料。
     * 成功后链路保持打开（state=preconnected），等云端把钥匙下载下来再走 {@link #authOnExistingLink}。
     */
    public synchronized boolean preconnectNoKey(long timeoutMs) {
        if (client != null && client.isConnected()) {
            log("预连接：已有链路，直接复用");
            state = "preconnected";
            return true;
        }
        long deadline = System.currentTimeMillis() + Math.max(4000L, timeoutMs);
        java.util.List<String> cands = new java.util.ArrayList<>();
        if (targetMac != null) cands.add(targetMac);
        for (String k : BleScanner.knownMacs(ctx)) {
            if (!cands.contains(k)) cands.add(k);
        }
        if (cands.isEmpty()) {
            log("预连接：尚无已知车机地址（需先成功认证过一次），跳过先连车");
            return false;
        }
        closeAttempt();
        for (int i = 0; i < Math.min(2, cands.size()); i++) {
            long remain = deadline - System.currentTimeMillis();
            if (remain < 3500L) break;
            String mac = cands.get(i);
            client = new BleGattClient(ctx, this::log, mac);
            state = "preconnecting";
            log("预连接车机 " + SxLog.mac(mac) + "（先连车再下载钥匙）");
            if (!client.connect(Math.min(CONNECT_FIRST_ATTEMPT_MS, remain))) {
                log("预连接失败 " + SxLog.mac(mac));
                closeAttempt();
                continue;
            }
            byte[] aidResp = client.send(FrameCodec.frameSelectAid(), 4, 26);
            if (aidResp == null || PlainCodec.extractSga(aidResp) == null) {
                log("预连接 " + SxLog.mac(mac) + " 未取到 SGA，换成下一个候选");
                closeAttempt();
                continue;
            }
            log("✅ 已先连上车机 " + SxLog.mac(mac) + "（SELECT AID 正常），保持链路，开始下载钥匙");
            state = "preconnected";
            return true;
        }
        state = "idle";
        return false;
    }

    /**
     * 钥匙刚下载完，直接在预连接链路上完成 SELECT AID → 时间戳 → 双向认证，
     * 让车机在这次「车在线」的过程中认下这把新 keyId，而不是等下一次控车才第一次握手。
     */
    public synchronized boolean authOnExistingLink(DigitalKeyMaterial m, long timeoutMs) {
        if (client == null || !client.isConnected()) {
            log("下载后认证：预连接链路已断开，跳过（下次控车会重新建链认证）");
            return false;
        }
        if (m == null || !prepare(m)) {
            log("下载后认证：钥匙材料写入失败");
            return false;
        }
        FrameCodec.resetSeq();
        return handshake(m, System.currentTimeMillis() + Math.max(CONNECT_FIRST_ATTEMPT_MS, timeoutMs));
    }

    /**
     * 「功能设置」帧：把当前钥匙的 SN 交给车机，是控制平面的常驻维护帧之一。
     * 明文 48 字节 = 02 2E 03 08 | 01 50 50 01 01 00 32 F0 04 20 | ASCII(SN,32) | 00 00，
     * 外层走 frameControl(tag 0x2A23, 内层 01 35 80 12 80 00 30 | 48B | 23)。
     * 认证成功后必须发一次，且加密口径与控制平面对齐：mode=2 + 16 字节全零 IV、
     * 不追加校验尾、密文与明文等长 48 字节；用控车族的 mode=1 + 8 字节校验尾会让车机解不开整帧。
     *
     * 变体探测（仅调试用）：v0 明文 / v1 密文(iv=counter 不递增) /
     * v2 密文(counter 递增) / v3 密文+8 字节 MAC。返回是否收到 9000 级应答。
     */
    public synchronized boolean sendSettingState(DigitalKeyMaterial m, int variant) {
        if (client == null || !client.isConnected() || m == null) {
            log("功能设置帧：链路未就绪，跳过 v" + variant);
            return false;
        }
        Session s = session;
        if (s == null) {
            log("功能设置帧：会话未建立，跳过 v" + variant);
            return false;
        }
        String sn = m.serialNumber == null ? "" : m.serialNumber.trim().toLowerCase(java.util.Locale.ROOT);
        if (sn.length() != 32) {
            log("功能设置帧：SN 格式异常（" + sn + "）");
            return false;
        }
        byte[] plain = PlainCodec.plain48(0, sn.getBytes(StandardCharsets.US_ASCII));
        if (plain == null) {
            log("功能设置帧构造失败");
            return false;
        }
        byte[] payload;
        try {
            SxKey cy = SxKey.get(ctx);
            if (variant == 0) {
                payload = plain;
            } else if (variant == 4) {
                // 车端用固定 IV 解控制帧（车端两帧重发只有末 2 字节不同，说明 IV 恒定），
                // CBC 无填充，48 字节明文 -> 48 字节密文，与官方帧长一致。
                byte[] iv = PlainCodec.controlIv0();
                payload = cy.cipherInMemory(true, s.krIndex, 2, plain, plain.length, iv, iv.length);
            } else if (variant == 1 || variant == 2) {
                byte[] iv = PlainCodec.controlIv(variant == 2 ? s.counter++ : s.counter);
                payload = cy.cipherInMemory(true, s.krIndex, 1, plain, plain.length, iv, iv.length);
            } else {
                byte[] iv = PlainCodec.controlIv(s.counter);
                byte[] enc = cy.cipherInMemory(true, s.krIndex, 1, plain, plain.length, iv, iv.length);
                byte[] macInput = FrameCodec.scp03MacInput(s.chain, enc);
                byte[] macFull = cy.cipherInMemory(true, s.krIndex, 0, macInput, macInput.length, new byte[16], 16);
                if (enc == null || macFull == null || macFull.length < 16) {
                    log("功能设置帧 v3 加密/MAC 失败");
                    return false;
                }
                payload = concat(enc, Arrays.copyOfRange(macFull, macFull.length - 8, macFull.length));
            }
        } catch (Throwable t) {
            log("功能设置帧加密异常 v" + variant + " " + t);
            return false;
        }
        if (payload == null) {
            log("功能设置帧加密失败 v" + variant);
            return false;
        }
        byte[] f = FrameCodec.frameControl(payload);
        if (f == null) {
            log("功能设置帧组帧失败 v" + variant);
            return false;
        }
        byte[] resp = client.send(f, 1, 0x12);
        boolean ok = resp != null;
        String hex = resp == null ? "" : SxLog.hex(resp);
        log("功能设置帧 v" + variant + "（0x2E 加密=" + (variant != 0) + " SN=" + sn + "）"
                + (ok ? "已确认" : "无应答") + " code=0x" + Integer.toHexString(client.lastCode())
                + (hex.isEmpty() ? "" : " " + hex));
        return ok;
    }

    /**
     * 认证通过后的固定节奏：立即发功能设置帧（控制平面口径），随即补一帧心跳，之后按 12 秒周期维持。
     * 车机会在认证后按 SN 维护这把钥匙的控制平面状态，本机这一步不做完，后面车机侧发起的钥匙挑战就无从响应。
     * 功能设置帧重试 3 次、失败只记录不阻断控车，避免把 25~30 秒的控车预算整段吃进等应答里。
     */
    private void afterAuthConfigured(DigitalKeyMaterial m) {
        if (PROBE_CONTROL) {
            probeControlVariants(m);
            return;
        }
        // 功能设置帧：mode=2 + 16 字节全零 IV 的 48 字节密文，与车端 0x27/0x28 帧同构，车机回 0x2A23/0x22。
        // 明文形态与 mode=1（8 字节校验尾）都实测无应答，本实现不再回落明文，省掉一次白等超时。
        ensureSettingState(m);
        // 认证一过就立刻补一帧带 PEPS 位的心跳，别等 12 秒周期，免得人已坐进车里车机还没收到在场声明
        lastHeartbeatAt = 0L;
    }

    /**
     * 确保本次会话已把「当前这把钥匙」的功能配置交给车机（控制平面维护帧，按 SN 登记）。
     * 换任何一把钥匙（新 SN、新 krIndex）都必须各自配一次，不能只发一帧就放过；
     * 重试 3 次、每次 1 秒超时，失败只记录不阻断控车。
     */
    private synchronized boolean ensureSettingState(DigitalKeyMaterial m) {
        Session s = session;
        if (s != null && s.settingConfirmed) return true;
        for (int i = 0; i < 3; i++) {
            if (sendSettingState(m, 4)) {
                Session cur = session;
                if (cur != null) cur.settingConfirmed = true;
                log("认证后功能配置 => 已确认（第 " + (i + 1) + " 次）");
                return true;
            }
            if (i < 2) sleepQuiet(250);
        }
        log("认证后功能配置 => 3 次无应答（控制平面维护帧未确认，继续维持链路）");
        return false;
    }

    /**
     * 认证后一次性穷举控制平面帧形态，定位车机真正能解的 IV 规则与是否需要 MAC。
     * 同一会话内逐帧发，车机对每帧独立判断，命中即停并打 ★。
     */
    public synchronized void probeControlVariants(DigitalKeyMaterial m) {
        Session s = session;
        if (s == null || client == null || !client.isConnected()) {
            log("控制变体探测：会话未就绪");
            return;
        }
        SxKey cy = SxKey.get(ctx);
        log("控制变体探测开始 krIndex=" + s.krIndex + " counter=" + s.counter);

        // 0) 对照：先发一帧真实控车（升窗，窗已关时无可见动作），确认本会话密钥与密文链路是否被车机认可。
        try {
            byte[] op = PlainCodec.plainOperate(PlainCodec.opCode(Command.WINDOW_UP.index), 0);
            byte[] of = buildOperateFrame(s, op);
            byte[] or = of == null ? null : client.send(of, 3, 0x12);
            log("对照-升窗 " + (or == null ? "无应答（说明车机未认可本会话）" : "有应答 " + SxLog.hex(or)));
        } catch (Throwable t) {
            log("对照-升窗 异常 " + t);
        }
        sleepQuiet(700);

        // 1) 心跳 16 字节：穷举 mode（0..2）× IV（全0 / counter）
        for (int mode = 0; mode <= 2; mode++) {
            for (int ivk = 0; ivk < 2; ivk++) {
                byte[] p = FrameCodec.heartbeat16(1, 1, 1);
                byte[] iv = ivk == 0 ? PlainCodec.controlIv0() : PlainCodec.controlIv(s.counter);
                byte[] enc;
                try {
                    enc = cy.cipherInMemory(true, s.krIndex, mode, p, p.length, iv, iv.length);
                } catch (Throwable t) {
                    log("HB-mode" + mode + "-iv" + ivk + " 异常 " + t.getMessage());
                    continue;
                }
                if (enc == null) {
                    log("HB-mode" + mode + "-iv" + ivk + " 返回null");
                    continue;
                }
                byte[] r = client.send(FrameCodec.frameHeartbeat(enc), 2, 0x12);
                log("HB-mode" + mode + "-iv" + (ivk == 0 ? "0" : "C") + " len=" + enc.length
                        + (r == null ? " 无应答" : " 有应答 " + SxLog.hex(r)));
                if (r != null) {
                    log("★ 心跳命中 mode=" + mode + " iv=" + (ivk == 0 ? "全0" : "counter"));
                    return;
                }
                sleepQuiet(600);
            }
        }

        // 2) 功能设置 48 字节：穷举 cipherInMemory 的 mode（0..4）× IV（全0 / counter），外加 aesEncrypt 直连。
        String sn = m.serialNumber == null ? "" : m.serialNumber.trim().toLowerCase(java.util.Locale.ROOT);
        if (sn.length() == 32) {
            byte[] plain48 = PlainCodec.plain48(0, sn.getBytes(StandardCharsets.US_ASCII));
            for (int mode = 0; mode <= 4; mode++) {
                for (int ivk = 0; ivk < 2; ivk++) {
                    byte[] iv = ivk == 0 ? PlainCodec.controlIv0() : PlainCodec.controlIv(s.counter);
                    byte[] enc;
                    try {
                        enc = cy.cipherInMemory(true, s.krIndex, mode, plain48, plain48.length, iv, iv.length);
                    } catch (Throwable t) {
                        log("SET-mode" + mode + "-iv" + ivk + " 异常 " + t.getMessage());
                        continue;
                    }
                    if (enc == null) {
                        log("SET-mode" + mode + "-iv" + ivk + " 返回null");
                        continue;
                    }
                    byte[] f = FrameCodec.frameControl(enc);
                    if (f == null) {
                        log("SET-mode" + mode + "-iv" + ivk + " len=" + enc.length + " 组帧失败");
                        continue;
                    }
                    byte[] r = client.send(f, 1, 0x12);
                    log("SET-mode" + mode + "-iv" + (ivk == 0 ? "0" : "C") + " len=" + enc.length
                            + (r == null ? " 无应答" : " 有应答 " + SxLog.hex(r)));
                    if (r != null) {
                        log("★ 功能设置命中 mode=" + mode + " iv=" + (ivk == 0 ? "全0" : "counter"));
                        return;
                    }
                    sleepQuiet(500);
                }
            }
            // 3) aesEncrypt 直连（另一套对称接口）
            try {
                byte[] enc = cy.aesEncrypt(new byte[16], 16, plain48, plain48.length, s.krIndex);
                if (enc != null) {
                    byte[] f = FrameCodec.frameControl(enc);
                    byte[] r = f == null ? null : client.send(f, 1, 0x12);
                    log("SET-aesEncrypt len=" + enc.length + (r == null ? " 无应答" : " 有应答 " + SxLog.hex(r)));
                    if (r != null) {
                        log("★ 功能设置命中 aesEncrypt");
                        return;
                    }
                } else {
                    log("SET-aesEncrypt 返回null");
                }
            } catch (Throwable t) {
                log("SET-aesEncrypt 异常 " + t.getMessage());
            }
        }
        log("控制变体探测结束：全部无应答");
    }

    /**
     * 控制平面探测：控制平面心跳/功能设置帧内容都是「密文」，
     * 这里先用 AES 加密心跳连发 3 帧，再看车机是否开始回 0x2A23 状态帧；
     * 若有回，再补发加密的功能设置帧。
     */
    public synchronized void probeControlPlane(DigitalKeyMaterial m) {
        release();
        if (!connect(m)) {
            log("控制平面探测：建链失败");
            return;
        }
        Session s = session;
        if (s == null) {
            log("控制平面探测：会话未建立");
            return;
        }
        SxKey cy = SxKey.get(ctx);
        for (int i = 0; i < 3; i++) {
            byte[] plain = PlainCodec.heartbeat16(0, 0, 0);
            byte[] iv = PlainCodec.controlIv(s.counter++);
            byte[] enc = cy.cipherInMemory(true, s.krIndex, 1, plain, plain.length, iv, iv.length);
            if (enc == null) {
                log("心跳加密失败");
                return;
            }
            byte[] f = FrameCodec.frameHeartbeat(enc);
            byte[] resp = client.send(f, 2, 0x12);
            log("加密心跳#" + i + (resp == null ? " 无应答" : " 有应答 " + SxLog.hex(resp)));
            sleepQuiet(1200);
        }
        // 再补发加密功能设置帧
        int okBefore = 0;
        String sn = m.serialNumber == null ? "" : m.serialNumber.trim().toLowerCase(java.util.Locale.ROOT);
        if (sn.length() == 32) {
            byte[] plain48 = PlainCodec.plain48(0, sn.getBytes(StandardCharsets.US_ASCII));
            byte[] iv = PlainCodec.controlIv(s.counter++);
            byte[] enc = plain48 == null ? null : cy.cipherInMemory(true, s.krIndex, 1, plain48, plain48.length, iv, iv.length);
            if (enc != null) {
                byte[] f = FrameCodec.frameControl(enc);
                byte[] resp = client.send(f, 3, 0x12);
                log("加密功能设置帧" + (resp == null ? " 无应答" : " 有应答 " + SxLog.hex(resp)));
            }
        }
        // 收尾：再发一帧加密心跳，确认控制平面是否已打通
        byte[] plain = PlainCodec.heartbeat16(0, 0, 0);
        byte[] iv = PlainCodec.controlIv(s.counter++);
        byte[] enc = cy.cipherInMemory(true, s.krIndex, 1, plain, plain.length, iv, iv.length);
        if (enc != null) {
            byte[] resp = client.send(FrameCodec.frameHeartbeat(enc), 2, 0x12);
            log("收尾加密心跳" + (resp == null ? " 无应答" : " 有应答 " + SxLog.hex(resp)));
        }
        release();
    }

    /**
     * 控制平面探测（IV=全 0，不占 counter）：AES-CBC 用 16 字节 0 作 IV 加密心跳与功能设置帧。
     * 与 probeControlPlane 的区别是 IV 不再取 controlIv(counter)，因此不影响后续控车的计数器。
     */
    public synchronized void probeControlZeroIv(DigitalKeyMaterial m) {
        release();
        if (!connect(m)) {
            log("零IV探测：建链失败");
            return;
        }
        Session s = session;
        if (s == null) {
            log("零IV探测：会话未建立");
            return;
        }
        SxKey cy = SxKey.get(ctx);
        byte[] zeroIv = new byte[16];
        for (int i = 0; i < 2; i++) {
            byte[] plain = PlainCodec.heartbeat16(0, 0, 0);
            byte[] enc = cy.cipherInMemory(true, s.krIndex, 1, plain, plain.length, zeroIv, 16);
            if (enc == null) {
                log("零IV心跳加密失败");
                return;
            }
            byte[] resp = client.send(FrameCodec.frameHeartbeat(enc), 2, 0x12);
            log("零IV心跳#" + i + (resp == null ? " 无应答" : " 有应答 " + SxLog.hex(resp)));
            sleepQuiet(1200);
        }
        String sn = m.serialNumber == null ? "" : m.serialNumber.trim().toLowerCase(java.util.Locale.ROOT);
        if (sn.length() == 32) {
            byte[] plain48 = PlainCodec.plain48(0, sn.getBytes(StandardCharsets.US_ASCII));
            byte[] enc = plain48 == null ? null
                    : cy.cipherInMemory(true, s.krIndex, 1, plain48, plain48.length, zeroIv, 16);
            if (enc != null) {
                byte[] resp = client.send(FrameCodec.frameControl(enc), 3, 0x12);
                log("零IV功能设置帧" + (resp == null ? " 无应答" : " 有应答 " + SxLog.hex(resp)));
                sleepQuiet(1200);
            }
        }
        byte[] plain = PlainCodec.heartbeat16(0, 0, 0);
        byte[] enc = cy.cipherInMemory(true, s.krIndex, 1, plain, plain.length, zeroIv, 16);
        if (enc != null) {
            byte[] resp = client.send(FrameCodec.frameHeartbeat(enc), 2, 0x12);
            log("零IV收尾心跳" + (resp == null ? " 无应答" : " 有应答 " + SxLog.hex(resp)));
        }
        release();
    }

    /** 最近一次 AUTH 的 random8 / sga / eTk / mac16，供控制平面密钥候选探测使用。 */
    private volatile byte[][] lastAuthValues;

    private void applyAuthValues(Session s) {
        byte[][] v = lastAuthValues;
        if (s == null || v == null) {
            return;
        }
        s.random8 = v[0];
        s.sga = v[1];
        s.eTk = v[2];
        s.mac16 = v[3];
    }

    /** 控制平面密钥候选探测：分别用 kcom / eTk / mac16 / 派生值当 AES key 发心跳，看车机认哪一把。 */
    public synchronized void probeKeyCandidates(DigitalKeyMaterial m) {
        release();
        boolean ok = false;
        for (int attempt = 0; attempt < 3 && !ok; attempt++) {
            if (attempt > 0) {
                sleepQuiet(2500);
            }
            ok = connect(m);
            if (!ok) {
                log("密钥探测：建链失败（第 " + (attempt + 1) + " 次），稍后重试");
            }
        }
        if (!ok) {
            log("密钥探测：建链失败，放弃");
            return;
        }
        Session s = session;
        if (s == null || s.random8 == null) {
            log("密钥探测：会话参数缺失");
            release();
            return;
        }
        byte[] kcom = hex(m.kcom);
        java.util.LinkedHashMap<String, byte[]> keys = new java.util.LinkedHashMap<>();
        if (kcom != null && kcom.length >= 16) {
            keys.put("kcom", Arrays.copyOf(kcom, 16));
            keys.put("sha256(kcom)", Arrays.copyOf(sha256(kcom), 16));
        }
        if (s.eTk != null && s.eTk.length >= 16) {
            keys.put("eTk尾16", Arrays.copyOfRange(s.eTk, s.eTk.length - 16, s.eTk.length));
        }
        if (s.mac16 != null && s.mac16.length >= 16) {
            keys.put("mac16", Arrays.copyOf(s.mac16, 16));
        }
        byte[] mat = concat(s.random8, s.sga);
        keys.put("random8+sga", Arrays.copyOf(mat, 16));
        keys.put("sha256(mat+kcom)", Arrays.copyOf(sha256(concat(mat, kcom == null ? new byte[0] : kcom)), 16));
        keys.put("sga+random8", Arrays.copyOf(concat(s.sga, s.random8), 16));
        byte[] discv = hex(m.discoveryValue);
        if (discv != null && discv.length >= 16) {
            keys.put("disc", Arrays.copyOf(discv, 16));
        }

        byte[] plain = PlainCodec.heartbeat16(0, 0, 0);
        byte[] zeroIv = new byte[16];
        for (java.util.Map.Entry<String, byte[]> e : keys.entrySet()) {
            String name = e.getKey();
            byte[] ivs[] = {zeroIv, PlainCodec.controlIv(s.counter)};
            String tag = "";
            for (byte[] iv : ivs) {
                byte[] enc = aesCbc(true, e.getValue(), iv, plain);
                if (enc == null) {
                    tag += "加密失败 ";
                    continue;
                }
                byte[] resp = client.send(FrameCodec.frameHeartbeat(enc), 2, 0x12);
                tag += (resp == null ? "无应答 " : "有应答 " + SxLog.hex(resp) + " ");
                if (resp != null) {
                    log("★★ 密钥命中：" + name + " iv=" + SxLog.hex(iv) + " 应答=" + SxLog.hex(resp));
                }
                sleepQuiet(900);
            }
            log("密钥候选 " + name + " → " + tag.trim());
        }
        release();
    }

    private static byte[] sha256(byte[] d) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(d);
        } catch (Throwable t) {
            return new byte[32];
        }
    }

    private static byte[] aesCbc(boolean encrypt, byte[] key, byte[] iv, byte[] data) {
        try {
            javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("AES/CBC/NoPadding");
            c.init(encrypt ? javax.crypto.Cipher.ENCRYPT_MODE : javax.crypto.Cipher.DECRYPT_MODE,
                    new javax.crypto.spec.SecretKeySpec(Arrays.copyOf(key, 16), "AES"),
                    new javax.crypto.spec.IvParameterSpec(Arrays.copyOf(iv, 16)));
            return c.doFinal(data);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 依次探测 4 种功能设置帧写法（每次都重新建链认证，避免相互污染会话）。 */
    public synchronized void probeSettingVariants(DigitalKeyMaterial m) {
        for (int v = 0; v < 4; v++) {
            release();
            if (!connect(m)) {
                log("探测 v" + v + "：建链失败，跳过");
                continue;
            }
            boolean ok = sendSettingState(m, v);
            log("探测结果 v" + v + " = " + (ok ? "车机已确认" : "无应答"));
        }
        release();
    }

    /** 长效连接期间的心跳：按标准节奏发 0x0E/0x01，失败只记录不打断链路。 */
    public synchronized boolean heartbeatIfDue() {
        if (client == null || !client.isConnected()) {
            return false;
        }
        long now = System.currentTimeMillis();
        if (now - lastHeartbeatAt < HEARTBEAT_INTERVAL_MS) {
            return false;
        }
        lastHeartbeatAt = now;
        // 心跳末位是 keyFunc（无钥匙进入/迎宾解锁/迎宾上锁三开关），
        // 云端默认全开，车端据此判定这把钥匙是否具备无钥匙进入与启动能力。传 0 等于声明「无任何无钥匙功能」。
        int noKeyEnter = 1;
        int welcomeUnlock = 1;
        int welcomeLock = 1;
        byte[] plain = FrameCodec.heartbeat16(noKeyEnter, welcomeUnlock, welcomeLock);
        // 心跳的 16 字节必须是密文（车端每次都有 0x2A23/0x22 回执），明文一律被丢。
        // 口径与控制平面一致：mode=2 + 16 字节全零 IV、CBC 无填充，16 -> 16 字节，帧长与车端一致。
        byte[] payload;
        Session s = session;
        if (s == null) {
            return false;
        }
        try {
            payload = SxKey.get(ctx).cipherInMemory(true, s.krIndex, 2,
                    plain, plain.length, PlainCodec.controlIv0(), 16);
        } catch (Throwable t) {
            log("心跳加密异常 " + t);
            return false;
        }
        if (payload == null || payload.length != plain.length) {
            log("心跳加密返回异常，本帧不发");
            return false;
        }
        byte[] f = FrameCodec.frameHeartbeat(payload);
        if (f == null) {
            return false;
        }
        byte[] resp = client.send(f, 2, 24);
        int code = client.lastCode();
        lastHeartbeatMsg = (resp == null ? "无应答" : "应答")
                + " code=0x" + Integer.toHexString(code) + " keyFunc=1,1,1";
        log("心跳帧 " + lastHeartbeatMsg);
        return resp != null;
    }

    public String lastHeartbeatMsg() {
        return lastHeartbeatMsg;
    }

    /**
     * 外部硬超时打断（桥接层看门狗调用）：不做 synchronized，直接关掉底层链路，
     * 让卡在 connect/send 等待里的线程立刻返回，并把结果标成 timeout，
     * 保证界面在固定时限内一定拿到「超时阻断」而不是一直转圈。
     */
    public void abortHard(String msg) {
        log("⏱ " + msg);
        lastResult = "timeout";
        lastError = msg;
        lastEventAt = System.currentTimeMillis();
        busy = false;
        state = "idle";
        BleGattClient c = session != null ? session.client : client;
        if (c != null) {
            try {
                c.close();
            } catch (Throwable ignored) { SxLog.quiet("BleEngine", ignored); }
        }
    }

    /**
     * 对单个地址完成 GATT 建链 + SELECT AID 校验 + 时间戳 + 双向认证（含 6A88 写证书）。
     * 失败只关闭本次链路，不删除已记住的地址池；SELECT AID 拿到 SGA 即证明是车机，立刻写入地址池。
     */
    private boolean attemptConnect(DigitalKeyMaterial m, String mac, long deadline, long connectBudgetMs) {
        lastAttemptError = "";
        if (client != null) {
            try { client.close(); } catch (Throwable ignored) { SxLog.quiet("BleEngine", ignored); }
            client = null;
            session = null;
        }
        client = new BleGattClient(ctx, this::log, mac);
        state = "connecting";
        long budget = Math.max(1200L, Math.min(connectBudgetMs, deadline - System.currentTimeMillis()));
        if (!client.connect(budget)) {
            lastAttemptError = "连接车辆失败（" + mac + "）";
            log(lastAttemptError);
            closeAttempt();
            // 车机不在可连接窗口时 connectGatt 直接吃 status=62：改成先定向扫描把它叫醒，
            // 命中（车机开始应答）后立刻重连一次，这才是「手机发信号→车机唤醒→握手」的顺序。
            long remainW = deadline - System.currentTimeMillis();
            long wakeMs = Math.min(CONNECT_WAKE_WINDOW_MS, remainW - 4500L);
            if (wakeMs >= 1500L && BleScanner.wakeVehicle(ctx, mac, wakeMs, this::log)) {
                long remainR = deadline - System.currentTimeMillis();
                long budget2 = Math.max(1500L, Math.min(5200L, remainR - 2500L));
                if (budget2 >= 1500L) {
                    client = new BleGattClient(ctx, this::log, mac);
                    state = "connecting";
                    log("唤醒成功，重连 " + SxLog.mac(mac) + "（预算 " + budget2 + "ms）");
                    if (client.connect(budget2)) {
                        log("链路已建立 " + SxLog.mac(mac) + "，开始 SELECT AID 校验");
                        if (System.currentTimeMillis() < deadline) return handshake(m, deadline);
                    } else {
                        lastAttemptError = "唤醒后仍连接失败（" + mac + "）";
                        log(lastAttemptError);
                    }
                    closeAttempt();
                }
            }
            return false;
        }
        log("链路已建立 " + SxLog.mac(mac) + "，开始 SELECT AID 校验");
        if (System.currentTimeMillis() >= deadline) {
            lastAttemptError = "超时阻断：连接后已无时间认证";
            log(lastAttemptError);
            closeAttempt();
            return false;
        }
        return handshake(m, deadline);
    }

    /**
     * 在已建立的 GATT 链路上完成 SELECT AID → 时间戳 → 双向认证。
     * 抽出来是为了长效连接：链路不断、会话到期时只需重跑这一步，不必重连 GATT。
     */
    private boolean handshake(DigitalKeyMaterial m, long deadline) {
        FrameCodec.resetSeq();
        // 原始 qi.d 流程：SELECT AID → 取 SGA → 写时间戳 → AUTH；
        // 6A88（卡内无证书）时安装证书，然后（不重新 SELECT AID）用同一 SGA 立即再 AUTH。
        // 如果仍失败，第二轮重新 SELECT AID 取新 SGA 重试一次。
        for (int round = 0; round < 2; round++) {
            if (round > 0) {
                sleepQuiet(300);
            }
            int aidWait = waitSeconds(deadline, round == 0 ? 4 : 8);
            if (aidWait <= 0) {
                lastAttemptError = "超时阻断：SELECT AID 前已超时";
                break;
            }
            byte[] aidResp = client.send(FrameCodec.frameSelectAid(), aidWait, 26);
            if (aidResp == null) {
                lastAttemptError = "选择 AID 无应答（" + targetMac + "）";
                log(lastAttemptError);
                closeAttempt();
                return false;
            }
            byte[] sga = PlainCodec.extractSga(aidResp);
            if (sga == null) {
                lastAttemptError = "未取到 SGA（" + targetMac + " 不是车机或协议不匹配）";
                log(lastAttemptError);
                closeAttempt();
                return false;
            }
            // AID 只证明是长安车机，不证明是「我的车」；必须等数字钥匙双向认证 9000 成功
            // 才由 connectSuccess 自动绑定到地址池，避免误绑他人的同品牌车辆。
            log("SELECT AID 应答正常，等待本机数字钥匙双向认证（认证通过后自动绑定）");
            // 车机选卡后需要先就绪再收 AUTH：抢发会被判 6982，静默等 AUTH_SETTLE_MS 后稳定通过。
            // 这段窗口同时接收车机可能主动推送的挑战帧（若车端发起，则改由挑战应答驱动）。
            byte[] push = client.await(AUTH_SETTLE_MS);
            if (push != null) {
                int n = Math.min(10, push.length);
                log("车机主动推送 len=" + push.length + " head=" + SxLog.hex(Arrays.copyOfRange(push, 0, n)));
                if (containsTag(push, 0x9F, 0x1E) && containsTag(push, 0x9F, 0x37)) {
                    log("识别到 GPD 挑战（含 9F1E/9F37）");
                }
                if (containsTag(push, 0x77, -1)) {
                    log("识别到 77 容器（疑似 AUTH 密文）");
                }
            }
            if (System.currentTimeMillis() >= deadline) {
                lastAttemptError = "超时阻断：写入时间戳前已超时";
                break;
            }
            byte[] tsResp = client.send(FrameCodec.frameStoreData(System.currentTimeMillis() / 1000),
                    Math.max(1, waitSeconds(deadline, 8)), 24);
            if (tsResp == null) {
                lastAttemptError = "时间戳写入无应答";
                log(lastAttemptError);
                closeAttempt();
                return false;
            }
            log("时间戳已写入");
            if (System.currentTimeMillis() >= deadline) {
                lastAttemptError = "超时阻断：认证前已超时";
                break;
            }
            byte[] authResp = authenticate(m, sga, deadline);
            if (authResp == null) {
                lastAttemptError = "认证帧无应答 code=0x" + Integer.toHexString(client.lastCode());
                log(lastAttemptError);
                closeAttempt();
                return false;
            }
            if (has9000(authResp)) {
                log(round == 0 ? "✅ 双向认证成功" : "✅ 证书写入后双向认证成功");
                session = new Session(client, m.krIndex, System.currentTimeMillis());
                applyAuthValues(session);
                state = "connected";
                lastHeartbeatAt = System.currentTimeMillis();
                afterAuthConfigured(m);
                return true;
            }
            int code = client.lastCode();
            if (code == 0x6a88 && round == 0) {
                log("卡内无证书（6A88），写入证书后重新认证");
                if (!installCertificate(m, deadline)) {
                    lastAttemptError = "证书写入失败或超时";
                    log(lastAttemptError);
                    closeAttempt();
                    return false;
                }
                // 与原始 qi.d 一致：安装证书后不重新 AID，直接用同一 SGA 再认证一次
                sleepQuiet(150);
                if (System.currentTimeMillis() >= deadline) {
                    lastAttemptError = "超时阻断：证书写入后已超时";
                    break;
                }
                authResp = authenticate(m, sga, deadline);
                if (authResp == null) {
                    lastAttemptError = "证书写入后认证无应答 code=0x"
                            + Integer.toHexString(client.lastCode());
                    log(lastAttemptError);
                    closeAttempt();
                    return false;
                }
                if (has9000(authResp)) {
                    log("✅ 证书写入后双向认证成功");
                    session = new Session(client, m.krIndex, System.currentTimeMillis());
                    applyAuthValues(session);
                    state = "connected";
                    lastHeartbeatAt = System.currentTimeMillis();
                    afterAuthConfigured(m);
                    return true;
                }
                code = client.lastCode();
                log("证书写入后认证被拒（0x" + Integer.toHexString(code) + "），重新 SELECT AID 重试");
                continue;
            }
            lastAttemptError = "认证被拒（0x" + Integer.toHexString(code) + "）";
            log(lastAttemptError);
            closeAttempt();
            return false;
        }
        if (lastAttemptError.isEmpty()) lastAttemptError = "认证失败";
        log(lastAttemptError);
        closeAttempt();
        return false;
    }

    private void closeAttempt() {
        if (client != null) {
            try { client.close(); } catch (Throwable ignored) { SxLog.quiet("BleEngine", ignored); }
        }
        client = null;
        session = null;
        state = "idle";
    }

    private boolean failConnect(String msg) {
        if (msg != null && !msg.isEmpty()) {
            log(msg);
        }
        release();
        state = "idle";
        return false;
    }

    /** 剩余预算换算成 send 的等待秒数（至少 1 秒；已超时返回 0 表示立即放弃）。 */
    private static int waitSeconds(long deadline, int capSec) {
        long remainMs = deadline - System.currentTimeMillis();
        if (remainMs < 1000L) {
            return 0;
        }
        return (int) Math.min(capSec, remainMs / 1000L);
    }

    /** 在任意偏移扫描 TLV tag；t2 小于 0 表示单字节 tag。 */
    private static boolean containsTag(byte[] data, int t1, int t2) {
        if (data == null) {
            return false;
        }
        if (t2 < 0) {
            for (byte b : data) {
                if ((b & 0xFF) == t1) {
                    return true;
                }
            }
            return false;
        }
        for (int i = 0; i + 1 < data.length; i++) {
            if ((data[i] & 0xFF) == t1 && (data[i + 1] & 0xFF) == t2) {
                return true;
            }
        }
        return false;
    }

    private byte[] authenticate(DigitalKeyMaterial m, byte[] sga, long deadline) {
        SxKey cy = SxKey.get(ctx);
        byte[] random8 = new byte[8];
        new SecureRandom().nextBytes(random8);
        cy.sessionKeyGenerate(m.krIndex, random8, sga);
        byte[] sn = hex(m.serialNumber);
        byte[] discv = hex(m.discoveryValue);
        if (sn == null || discv == null) {
            log("sn/discval 格式错误");
            return null;
        }
        try {
            byte[] uidHash = MessageDigest.getInstance("SHA-1")
                    .digest(m.personId.getBytes(StandardCharsets.UTF_8));
            byte[] sxkeyId = hex(m.sxKeyId.replace("-", ""));
            byte[] engine = PlainCodec.buildEngine(uidHash, sxkeyId);
            byte[] paddedEngine = PlainCodec.pad(engine);
            byte[] keyMaterial = concat(random8, sga);
            byte[] eTk = cy.aesEncrypt(keyMaterial, keyMaterial.length,
                    paddedEngine, paddedEngine.length, m.krIndex);
            if (eTk == null) {
                log("eTk 计算失败");
                return null;
            }
            byte[] sig = concat(concat(sn, discv), concat(eTk, sga));
            byte[] paddedSig = PlainCodec.pad(sig);
            byte[] mac = cy.aesEncrypt(new byte[16], 16, paddedSig, paddedSig.length, m.krIndex);
            if (mac == null || mac.length < 16) {
                log("签名计算失败");
                return null;
            }
            byte[] mac16 = Arrays.copyOfRange(mac, mac.length - 16, mac.length);
            // 注意参数顺序（对照原始 qi.b）：frameAuth(krIndex, sn, disc, eTk, random8, mac16)
            // 第 5 段（tag 0x85）是 8 字节 random8，第 6 段（tag 0x5F37）才是 16 字节 mac。
            log("AUTH random8=" + SxLog.hex(random8) + " mac=" + SxLog.hex(mac16));
            lastAuthValues = new byte[][]{random8, sga, eTk, mac16};
            byte[] frame = FrameCodec.frameAuth(m.krIndex, sn, discv, eTk, random8, mac16);
            if (frame == null) {
                log("认证帧构造失败");
                return null;
            }
            return client.send(frame, waitSeconds(deadline, 12), 10);
        } catch (Throwable t) {
            log("认证异常 " + t);
            return null;
        }
    }

    private boolean installCertificate(DigitalKeyMaterial m, long deadline) {
        byte[] cert = hex(m.certificate);
        if (cert == null || cert.length == 0) {
            log("未提供证书：跳过安装（将无法点火）");
            return false;
        }
        log("安装证书 length=" + cert.length);
        int pos = 0;
        int idx = 0;
        while (pos < cert.length) {
            int end = Math.min(pos + 208, cert.length);
            byte[] chunk = Arrays.copyOfRange(cert, pos, end);
            int a = (end >= cert.length) ? 0x88 : 0x08;
            byte[] frame = FrameCodec.frameStoreChunk(a, idx, chunk);
            if (frame == null) {
                log("证书第 " + (idx + 1) + " 块组帧失败");
                return false;
            }
            byte[] resp = client.send(frame, waitSeconds(deadline, 10), 24);
            log("证书块 → " + (resp == null ? "无应答" : "OK"));
            if (resp == null) {
                return false;
            }
            pos = end;
            idx++;
        }
        return true;
    }

    /**
     * 自动模式专用下发：底层安全闸——发动机运行中（点火/行驶）一律禁止自动解锁/自动上锁。
     * guard 由调用方提供（读取实时车况），仅本次调用生效；手动点击解锁/上锁不经过此闸。
     */
    public boolean executeAuto(DigitalKeyMaterial m, Command cmd, java.util.function.BooleanSupplier runningGuard) {
        if ((cmd == Command.UNLOCK || cmd == Command.LOCK) && runningGuard != null
                && runningGuard.getAsBoolean()) {
            log("发动机运行中：自动" + (cmd == Command.UNLOCK ? "解锁" : "上锁") + "已阻断");
            lastResult = "engine_running";
            lastError = "发动机运行中，不下发自动控车指令";
            lastEventAt = System.currentTimeMillis();
            return false;
        }
        return execute(m, cmd);
    }

    /**
     * 下发一条控车指令：整体限时 COMMAND_TIMEOUT_MS（超时阻断），
     * 失败自动重建会话并重试，成功必须以车辆 9000 确认应答为准。
     */
    public synchronized boolean execute(DigitalKeyMaterial m, Command cmd) {
        if (cmd == null) {
            log("不支持的蓝牙指令");
            return false;
        }
        SharedPreferences sp = ctx.getSharedPreferences("dk_vkey", Context.MODE_PRIVATE);
        int used = sp.getInt("used_counts", 0);
        if (used <= 0) {
            used = 100000;
        }
        long started = System.currentTimeMillis();
        long deadline = started + COMMAND_TIMEOUT_MS;
        lastResult = "";
        lastError = "";
        lastEventAt = started;
        state = "connecting";
        busy = true;
        try {
            return runExecute(m, cmd, sp, used, started, deadline);
        } finally {
            // 任何异常路径都必须复位，否则后台自动解锁会永久以为「正在忙」而停摆
            busy = false;
        }
    }

    private boolean runExecute(DigitalKeyMaterial m, Command cmd, SharedPreferences sp,
                               int used, long started, long deadline) {
        for (int attempt = 0; attempt < 3; attempt++) {
            if (System.currentTimeMillis() >= deadline) {
                break;
            }
            long connectDeadline = Math.min(deadline, System.currentTimeMillis() + CONNECT_TIMEOUT_MS);
            if (!connect(m, connectDeadline)) {
                if (System.currentTimeMillis() >= deadline) {
                    break;
                }
                log("建链失败（第 " + (attempt + 1) + " 次），重试");
                release();
                sleepQuiet(RETRY_DELAY_MS);
                continue;
            }
            Session s = session;
            // 会话续期（或上次配置帧失败）后到此仍未确认功能配置：控车前补一次，
            // 保证车机已按这把钥匙的 SN 登记过功能位，否则车内按键起动会被拒。
            if (s != null && !s.settingConfirmed) ensureSettingState(m);
            s = session;
            byte[] plain = PlainCodec.plainOperate(PlainCodec.opCode(cmd.index), attempt);
            byte[] frame = buildOperateFrame(s, plain);
            if (frame == null) {
                log("控车帧构造失败");
                release();
                continue;
            }
            int waitSec = Math.max(1, waitSeconds(deadline, 10));
            byte[] resp = s.client.send(frame, waitSec, 18);
            // flags=18(0x12) 不含 0x08：send 仅在收到末尾 9000 的有效应答时才返回非 null。
            if (resp != null) {
                sp.edit().putInt("used_counts", Math.max(0, used - 1)).apply();
                lastResult = "ok";
                lastError = "";
                lastEventAt = System.currentTimeMillis();
                state = "connected";
                log("✅ 蓝牙指令已下发成功：" + cmd.apiName + "（已收到车辆 9000 确认，耗时 "
                        + ((System.currentTimeMillis() - started) / 1000) + "s）");
                busy = false;
                return true;
            }
            log("车辆未确认执行（第 " + (attempt + 1) + " 次）");
            // 链路还在时先不清链路：原地补一次认证再立刻重发（多见于车机会话过期），
            // 只有补认证也失败才整条链路重建。
            if (attempt == 0 && isLinked() && forceRenewSession(m)) {
                log("已在原链路上补认证，立即重发指令");
                continue;
            }
            release();
            if (System.currentTimeMillis() >= deadline) {
                break;
            }
            sleepQuiet(RETRY_DELAY_MS);
        }

        boolean timedOut = System.currentTimeMillis() >= deadline;
        lastResult = timedOut ? "timeout" : "failed";
        lastError = timedOut
                ? "超时阻断：在 " + (COMMAND_TIMEOUT_MS / 1000) + " 秒内未连接车辆或未收到 9000 确认，已中止"
                : (lastAttemptError.isEmpty() ? "车辆未确认执行（未收到 9000 应答）" : lastAttemptError);
        if (!timedOut && lastError.contains("连接车辆失败")) {
            lastError += "（车机蓝牙未响应：可能车辆已休眠或被其它 App 占用，请用实体钥匙开一次门唤醒后重试）";
        }
        lastEventAt = System.currentTimeMillis();
        state = isConnected() ? "connected" : "idle";
        busy = false;
        log("✖ " + lastError);
        return false;
    }

    private static void sleepQuiet(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** qi.c：AES-CBC 加密 + SCP03 MAC 链 + frameOperate。 */
    private byte[] buildOperateFrame(Session s, byte[] plain) {
        try {
            SxKey cy = SxKey.get(ctx);
            byte[] iv = PlainCodec.controlIv(s.counter++);
            byte[] enc = cy.cipherInMemory(true, s.krIndex, 1, plain, plain.length, iv, iv.length);
            if (enc == null) {
                return null;
            }
            byte[] macInput = FrameCodec.scp03MacInput(s.chain, enc);
            byte[] macFull = cy.cipherInMemory(true, s.krIndex, 0, macInput, macInput.length, new byte[16], 16);
            if (macFull == null || macFull.length < 16) {
                return null;
            }
            s.chain = Arrays.copyOfRange(macFull, macFull.length - 16, macFull.length);
            return FrameCodec.frameOperate(enc, Arrays.copyOf(s.chain, 8));
        } catch (Throwable t) {
            log("控车帧异常 " + t);
            return null;
        }
    }

    private static boolean has9000(byte[] b) {
        return b != null && b.length >= 2
                && (b[b.length - 2] & 0xff) == 0x90 && (b[b.length - 1] & 0xff) == 0x00;
    }

    public synchronized void release() {
        if (client != null) {
            client.close();
        }
        client = null;
        session = null;
        // 断开后清空缓存的 RSSI/距离，避免页面拿旧值显示错误距离
        lastRssi = Integer.MIN_VALUE;
        lastDistance = -1;
    }

    public String diagnostic(DigitalKeyMaterial m) {
        StringBuilder sb = new StringBuilder();
        SxKey cy = SxKey.get(ctx);
        sb.append("backend=").append(cy.backend())
                .append(" nativeLoaded=").append(com.changan.carctrl.keynative.SXCARKController.isLoaded())
                .append(" ready=").append(m != null)
                .append(" connected=").append(isGattConnected())
                .append(" session=").append(isSessionValid());
        return sb.toString();
    }

    private static final class Session {
        final BleGattClient client;
        final int krIndex;
        final long createdAt;
        int counter = 1;
        byte[] chain = new byte[16];
        byte[] random8;
        byte[] sga;
        byte[] eTk;
        byte[] mac16;
        /** 本次会话是否已把当前钥匙的功能配置（SN）送到车机 MCU。换会话/换钥匙即失效。 */
        volatile boolean settingConfirmed = false;

        Session(BleGattClient client, int krIndex, long createdAt) {
            this.client = client;
            this.krIndex = krIndex;
            this.createdAt = createdAt;
        }
    }

    private static String toHex(byte[] b) {
        return com.changan.carctrl.engine.protocol.ByteUtil.toHex(b);
    }

    private static byte[] hex(String s) {
        return com.changan.carctrl.engine.protocol.ByteUtil.parseHex(s);
    }

    private static byte[] concat(byte[] a, byte[] b) {
        return com.changan.carctrl.engine.protocol.ByteUtil.concat(a, b);
    }
}
