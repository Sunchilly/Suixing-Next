package com.changan.carctrl;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.spec.MGF1ParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import javax.crypto.Cipher;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;

/**
 * 应用服务接口层。
 * 调用方传动作名与参数，dispatch(name, json) 返回 JSON 字符串。
 * 仅供本人车辆自用。
 */
public class ApiBridge {
    private static final String TAG = "ApiBridge";
    private static final String BASE = "https://incallapi.changan.com.cn";
    private static final String IOV = "https://m.iov.changan.com.cn";
    /** 车主云网关（蓝牙钥匙授权项 / 车主钥匙 / 分享钥匙）。应用凭证不写死在源码里：构建时由 local/keys/appkeys.json 注入 assets（不入库）。 */
    private static final String OSTSP = "https://ostsp.changan.com.cn";
    private static volatile String kAppId = "";
    private static volatile String kAppSecret = "";
    private static volatile String kRefreshClient = "";
    private static volatile boolean keysLoaded = false;
    private static final String SIGN_CHARS = "ABCDEFGHJKMNPQRSTWXYZabcdefhijkmnprstwxyz2345678";
    /** 缺少凭证时的统一提示（前端会直接显示）。 */
    public static final String MSG_NO_CREDS = "缺少应用凭证：请按 docs/BUILD.md 用 local/keys/appkeys.json 构建安装包";
    private static final String[] HEAD_KEYS = {
        "Accept", "vcs-app-id", "X-Requested-With", "response-form", "User-Agent"
    };
    private static final String[] HEAD_VALS = {
        "application/json, text/plain, */*", "inCall", "cn.com.changan." + "cvim", "json", "okhttp/4.12.0"
    };

    private final Context ctx;
    private final SharedPreferences sp;
    private final int netTimeoutMs;

    public ApiBridge(Context ctx) {
        this(ctx, 25000);
    }

    /** 小组件等后台场景使用更短超时，避免 PendingResult 被系统判定无响应。 */
    public ApiBridge(Context ctx, int timeoutMs) {
        this.ctx = ctx;
        this.netTimeoutMs = timeoutMs > 0 ? timeoutMs : 25000;
        this.sp = ctx.getSharedPreferences("carctrl", Context.MODE_PRIVATE);
        loadKeys(ctx);
        // 首次启动：把 assets/session_seed.json 里的登录态导入（token/carId/vin/pinCode 等）
        if (!sp.getBoolean("seeded", false)) {
            try {
                String seed = readAsset(ctx, "session_seed.json");
                JSONObject s = new JSONObject(seed);
                sp.edit()
                    .putString("token", s.optString("token", ""))
                    .putString("refresh", s.optString("refresh", ""))
                    .putString("phone", s.optString("phone", ""))
                    .putString("carId", s.optString("carId", ""))
                    .putString("vin", s.optString("vin", ""))
                    .putString("carName", s.optString("carName", ""))
                    .putString("pinCode", s.optString("pinCode", ""))
                    .putLong("expiresAt", s.optLong("expiresAt", 0))
                    .putString("cars", s.opt("cars") == null ? "" : s.opt("cars").toString())
                    .putString("funCode", s.opt("funCode") == null ? "" : s.opt("funCode").toString())
                    .putBoolean("seeded", true).apply();
            } catch (Exception e) {
                // 发布包故意不携带 session_seed.json；标记已处理，避免每次 new ApiBridge 都重复读 assets 抛异常
                SxLog.i(TAG, "seed import skipped: " + e.getMessage());
                sp.edit().putBoolean("seeded", true).apply();
            }
        }
    }

    private static String readAsset(Context ctx, String name) throws Exception {
        InputStream in = ctx.getAssets().open(name);
        try {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            // 不能用 in.available()：asset 流长度不可靠，会截断文件
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            try { in.close(); } catch (Exception ignored) { SxLog.quiet("ApiBridge", ignored); }
        }
    }

    /** 应用凭证（构建时注入 assets/appkeys.json），缺失时云端接口不可用。 */
    private static synchronized void loadKeys(Context ctx) {
        if (keysLoaded) return;
        keysLoaded = true;
        try {
            JSONObject o = new JSONObject(readAsset(ctx, "appkeys.json"));
            kAppId = o.optString("appId", "");
            kAppSecret = o.optString("appSecret", "");
            kRefreshClient = o.optString("refreshClient", "");
            if (kAppId.isEmpty() || kAppSecret.isEmpty()) {
                SxLog.w(TAG, MSG_NO_CREDS);
            }
        } catch (Exception e) {
            SxLog.w(TAG, MSG_NO_CREDS);
        }
    }

    // ---------- 会话 ----------
    private String token() {
        return sp.getString("token", "");
    }
    private String carId() { return sp.getString("carId", ""); }

    /**
     * 补齐 carId：刚登录时新令牌在云端偶有短暂同步窗口，按短退避重试车辆列表，
     * 有总预算兜底，避免网络慢时把一次请求拖成多次长超时。
     */
    private boolean ensureCarId(int attempts, long budgetMs) {
        long deadline = System.currentTimeMillis() + budgetMs;
        for (int i = 0; i < attempts && System.currentTimeMillis() < deadline; i++) {
            if (!carId().isEmpty()) return true;
            if (token().isEmpty()) return false;
            try { cars(); } catch (Exception e) { SxLog.w(TAG, "ensureCarId try=" + (i + 1), e); }
            if (!carId().isEmpty()) return true;
            if (i + 1 < attempts) {
                try { Thread.sleep(400L * (i + 1)); } catch (InterruptedException ignore) { Thread.currentThread().interrupt(); }
            }
        }
        return !carId().isEmpty();
    }
    /** 控车码：兼容旧 carctrl/pinCode 与 Compose 页 sx_native_ui/pin 两处落盘 */
    private String pin() {
        String p = sp.getString("pinCode", "").trim();
        if (p.isEmpty()) {
            p = ctx.getSharedPreferences("sx_native_ui", Context.MODE_PRIVATE)
                    .getString("pin", "").trim();
        }
        return p;
    }

    private String withToken(String url) {
        try { return url.replace("TOKEN", enc(token())); }
        catch (Exception e) { return url.replace("TOKEN", token()); }
    }

    // ---------- HTTP ----------
    private static String enc(String s) throws Exception {
        return URLEncoder.encode(s == null ? "" : s, "UTF-8");
    }

    private static String form(JSONObject o) throws Exception {
        StringBuilder sb = new StringBuilder();
        Iterator<String> it = o.keys();
        while (it.hasNext()) {
            String k = it.next();
            Object v = o.opt(k);
            if (v == null || v == JSONObject.NULL) continue;
            if (sb.length() > 0) sb.append('&');
            sb.append(enc(k)).append('=').append(enc(String.valueOf(v)));
        }
        return sb.toString();
    }

    /** 返回解析后的 JSONObject；非 JSON 时包一层 {raw:...}；失败抛异常 */
    private JSONObject request(String url, String method, String body) throws Exception {
        return request(url, method, body, null);
    }

    /** 带附加请求头的重载（智能维保 m.iov 接口需要 X-VCS-User-Token / vcs-app-id / Request-Id） */
    private JSONObject request(String url, String method, String body, String[][] extra) throws Exception {
        byte[] payload = body == null ? null : body.getBytes(StandardCharsets.UTF_8);
        Http.Res res = Http.send(url, method,
                payload == null ? null : "application/x-www-form-urlencoded",
                payload, headersWith(extra), netTimeoutMs);
        JSONObject out;
        try {
            out = new JSONObject(res.body);
        } catch (Exception e) {
            out = new JSONObject().put("raw", res.body);
        }
        out.put("httpCode", res.code);
        if (res.code == 401 || res.code == 403) out.put("authExpired", true);
        String encHeader = header(res.headers, "X-Content-Encrypted");
        if (!encHeader.isEmpty()) out.put("encrypted", true);
        return out;
    }

    private static String header(Map<String, List<String>> headers, String name) {
        if (headers == null) return "";
        for (Map.Entry<String, List<String>> e : headers.entrySet()) {
            if (name.equalsIgnoreCase(e.getKey()) && e.getValue() != null && !e.getValue().isEmpty()) {
                String v = e.getValue().get(0);
                return v == null ? "" : v.trim();
            }
        }
        return "";
    }

    /** 统一响应成功判定：兼容 {code:0} 与 {success:true}（按接口契约 code=0 / success=true 均可表示成功）。 */
    private static boolean okResp(JSONObject r) {
        if (r == null) return false;
        return r.optInt("code", -1) == 0 || r.optBoolean("success", false);
    }

    /** 把响应 data 归一成车辆数组：兼容 JSONArray、数组字符串、对象及对象字符串。 */
    private static JSONArray dataArray(Object d, int depth) {
        if (depth <= 0 || d == null || d == JSONObject.NULL) return null;
        if (d instanceof JSONArray) return (JSONArray) d;
        if (d instanceof String) {
            String s = ((String) d).trim();
            if (s.startsWith("[")) {
                try { return new JSONArray(s); }
                catch (Exception e) { SxLog.quiet("ApiBridge", e); return null; }
            }
            if (!s.startsWith("{")) return null;
            try { d = new JSONObject(s); }
            catch (Exception e) { SxLog.quiet("ApiBridge", e); return null; }
        }
        if (d instanceof JSONObject) {
            JSONObject o = (JSONObject) d;
            for (String k : new String[]{"list", "cars", "carList", "data", "records"}) {
                JSONArray a = dataArray(o.opt(k), depth - 1);
                if (a != null && a.length() > 0) return a;
            }
        }
        return null;
    }

    private static boolean emptyNode(Object node) {
        if (node == null || node == JSONObject.NULL) return true;
        if (node instanceof String) return ((String) node).trim().isEmpty();
        if (node instanceof JSONObject) return ((JSONObject) node).length() == 0;
        if (node instanceof JSONArray) return ((JSONArray) node).length() == 0;
        return false;
    }

    /** 车况节点归一：data 可能是字符串；加密响应的 cipherText 不能当车况字段回填。 */
    private static JSONObject carNode(Object node) {
        if (node instanceof JSONObject) {
            JSONObject o = (JSONObject) node;
            if (o.has("cipherText") && o.length() <= 3) return new JSONObject();
            return o;
        }
        if (node instanceof String) {
            String s = ((String) node).trim();
            if (s.startsWith("{")) {
                try { return new JSONObject(s); }
                catch (Exception e) { SxLog.quiet("ApiBridge", e); }
            }
        }
        return new JSONObject();
    }

    /** 公共请求头 + 调用点附加头，合成一份交给 {@link Http}。 */
    private String[][] headersWith(String[][] extra) {
        int base = HEAD_KEYS.length;
        int n = base + (extra == null ? 0 : extra.length);
        String[][] all = new String[n][];
        for (int i = 0; i < base; i++) all[i] = new String[]{HEAD_KEYS[i], HEAD_VALS[i]};
        if (extra != null) System.arraycopy(extra, 0, all, base, extra.length);
        return all;
    }
    // ---------- RSA-OAEP(SHA-256, MGF1-SHA256) ----------
    private static String encryptText(String plain, String publicKeyBase64) throws Exception {
        String b64 = publicKeyBase64.replaceAll("\\s", "")
            .replace("-----BEGINPUBLICKEY-----", "").replace("-----ENDPUBLICKEY-----", "");
        byte[] der = Base64.getDecoder().decode(b64);
        PublicKey pub = KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(der));
        Cipher c = Cipher.getInstance("RSA/ECB/OAEPPadding");
        OAEPParameterSpec spec = new OAEPParameterSpec("SHA-256", "MGF1",
            MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT);
        c.init(Cipher.ENCRYPT_MODE, pub, spec);
        byte[] enc = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
        return Base64.getEncoder().encodeToString(enc);
    }

    private static String encryptCmd(JSONObject plain, String publicKeyBase64) throws Exception {
        return encryptText(plain.toString(), publicKeyBase64);
    }

    // ---------- routes ----------
    /** token 快过期时自动刷新（失败不阻塞，交给后续接口/前端登录流程兜底） */
    private synchronized void ensureToken() {
        long exp = sp.getLong("expiresAt", 0);
        String rf = sp.getString("refresh", "");
        if (rf.isEmpty()) return;
        if (exp - System.currentTimeMillis() > 5 * 60 * 1000) return; // 还有 5 分钟以上
        try {
            String url = IOV + "/cac/api/v1/oauth2/refresh_token?client_id=" + kRefreshClient +
                "&refresh_token=" + enc(rf);
            JSONObject r = request(url, "GET", null);
            // 实际响应：{status_code:"0", message:"成功", access_token:"...", expires_in:3600, refresh_token:"..."}
            JSONObject d = r.optJSONObject("data");
            if (d == null) d = r; // 字段在顶层
            boolean ok = r.optString("status_code", "").equals("0")
                || r.optInt("code", -1) == 0;
            String nt = d.optString("access_token", "");
            if (ok && !nt.isEmpty()) {
                sp.edit().putString("token", nt)
                    .putString("refresh", d.optString("refresh_token", rf))
                    .putLong("expiresAt", System.currentTimeMillis() + d.optLong("expires_in", 3600) * 1000)
                    .apply();
                SxLog.i(TAG, "token refreshed");
            }
        } catch (Exception e) {
            SxLog.w(TAG, "token refresh failed, will rely on re-login", e);
        }
    }

    public String dispatch(String name, JSONObject p) {
        try {
            if (!name.equals("login") && !name.equals("loginAll") &&
                !name.equals("sendCode") && !name.equals("logout") && !name.equals("setPin") &&
                !name.equals("kcLogin") && !name.equals("kcInfo") && !name.startsWith("oa") &&
                !name.startsWith("ble") && !name.startsWith("feedback")) {
                ensureToken();
            }
            switch (name) {
                // 意见反馈：未登录也能提交，不走车辆接口鉴权
                case "feedback": return Feedback.submit(ctx, p.optString("title", ""), p.optString("text", "")).toString();
                case "feedbackEnv": return new JSONObject()
                        .put("ok", true)
                        .put("anonymous", Feedback.anonymousReady())
                        .put("version", Feedback.appVersion(ctx))
                        .toString();
                // 蓝牙直连（CHANVK1 数字钥匙 + 纯 Java 协议栈）
                case "bleInit": return BleBridge.initKey(ctx).toString();
                case "bleImport": return BleBridge.importKey(ctx, p.optString("key", "")).toString();
                case "bleClear": return BleBridge.clearKey(ctx).toString();
                case "bleStatus": return BleBridge.status(ctx).toString();
                case "bleHasKey": return BleBridge.hasKey(ctx).toString();
                case "blePrepare": return BleBridge.prepare(ctx).toString();
                // 蓝牙扫描/连接是 Android 12+ 的运行时权限，必须由系统弹窗让用户点同意，
                // 之前只在设置里手动给才生效，进控车页要能自己拉起来
                case "blePerm": {
                    java.util.List<String> miss = com.changan.carctrl.ble.BlePermissions.missing(ctx);
                    if (!miss.isEmpty() && ctx instanceof android.app.Activity) {
                        try {
                            ((android.app.Activity) ctx).requestPermissions(
                                    miss.toArray(new String[0]), 3302);
                        } catch (Throwable ignored) { SxLog.quiet("ApiBridge", ignored); }
                    }
                    return new JSONObject().put("ok", miss.isEmpty()).put("missing", miss.size())
                            .put("msg", miss.isEmpty() ? "蓝牙权限已具备" : "已弹出蓝牙授权，请选择允许").toString();
                }
                case "bleDiag": return BleBridge.diag(ctx).toString();
                case "bleSelfTest": return BleBridge.selfTest(ctx).toString();
                case "bleExec": return BleBridge.exec(ctx, p.optString("cmd", p.optString("command", ""))).toString();
                case "bleCloudProvision": {
                    String gate = kcGate();
                    return (gate.isEmpty() ? BleBridge.cloudProvision(ctx)
                            : new JSONObject().put("ok", false).put("msg", gate)).toString();
                }
                case "bleEnsureKey": {
                    // 钥匙申请只复用界面登录时已经拿到的账号登录态：不在这一步去动钥匙通道的登录或刷新，
                    // 否则验证码/续期会和登录页抢同一份状态。没登录就直接把用户送去登录页。
                    boolean keyOk = false;
                    try {
                        com.changan.carctrl.key.DigitalKeyMaterial km =
                                new com.changan.carctrl.key.DigitalKeyRepository(ctx).get();
                        keyOk = !p.optBoolean("force", false) && km != null && km.isValid();
                    } catch (Throwable ignored) { SxLog.quiet("ApiBridge", ignored); }
                    if (!keyOk) {
                        String acct = token();
                        if (acct == null || acct.isEmpty()) {
                            return new JSONObject().put("ok", false).put("needKcLogin", true)
                                    .put("msg", "请先登录后再申请蓝牙钥匙").toString();
                        }
                    }
                    // 先走钥匙库链路（/app2/api/dk 信封），不通再走签发通道（vkey 原生通道）
                    JSONObject ensured;
                    try {
                        ensured = BleBridge.ensureKey(ctx, p.optBoolean("force", false));
                    } catch (Throwable te) {
                        ensured = new JSONObject().put("ok", false).put("msg", "钥匙链路异常：" + te);
                    }
                    diagDump("provision", ensured.toString());
                    if (ensured.optBoolean("ok", false)) return ensured.toString();
                    // 账号 token 优先，仅回退旧版 kc_token 兼容历史数据
                    String tk2 = sp.getString("token", "");
                    String src2 = "account";
                    if (tk2 == null || tk2.isEmpty()) {
                        tk2 = sp.getString("kc_token", "");
                        src2 = "kc";
                    }
                    SxLog.i(TAG, "方案二 令牌 kcLen=" + sp.getString("kc_token", "").length()
                            + " acctLen=" + sp.getString("token", "").length()
                            + " same=" + sp.getString("kc_token", "").equals(sp.getString("token", ""))
                            + " kcRefreshLen=" + sp.getString("kc_refresh", "").length());
                    if (tk2 == null || tk2.isEmpty()) return ensured.toString();
                    try {
                        // 方案二：完整签发通道——认领优先，云端没有就提交申请单领一把新钥匙，再轮询下载
                        final StringBuilder plog = new StringBuilder();
                        com.changan.carctrl.cloud.CloudKeyProvisioner prov =
                                new com.changan.carctrl.cloud.CloudKeyProvisioner(ctx, line -> {
                                    plog.append(line).append('\n');
                                    SxLog.i(TAG, "方案二 " + line);
                                });
                        com.changan.carctrl.cloud.CloudKeyProvisioner.Result r2 =
                                prov.provision(tk2, sp.getString("vin", ""));
                        SxLog.i(TAG, "方案二 结果 src=" + src2 + " ok=" + r2.ok + " msg=" + r2.msg
                                + " vk1=" + (r2.chanVk1 == null ? 0 : r2.chanVk1.length()));
                        ensured.put("fallback", "vkey:" + src2).put("fallbackMsg", r2.msg);
                        if (r2.ok && r2.chanVk1 != null && !r2.chanVk1.isEmpty()) {
                            try {
                                com.changan.carctrl.key.DigitalKeyMaterial m =
                                        new com.changan.carctrl.key.DigitalKeyRepository(ctx)
                                                .importKey(r2.chanVk1, "cloud", r2.notBefore, r2.notAfter);
                                ensured.put("ok", m != null)
                                        .put("msg", m == null ? "钥匙已下载但本地导入失败"
                                                : "已通过签发通道安装数字钥匙");
                            } catch (Throwable ti) {
                                SxLog.w(TAG, "方案二 导入失败", ti);
                            }
                        } else if (!r2.ok) {
                            ensured.put("fallbackError", r2.msg);
                        }
                    } catch (Throwable t2) {
                        SxLog.w(TAG, "方案二 异常", t2);
                        ensured.put("fallback", "vkey:" + src2).put("fallbackError", String.valueOf(t2));
                    }
                    return ensured.toString();
                }
                case "bleAutoUnlock": return BleBridge.autoUnlock(ctx, p.optBoolean("enable", false)).toString();
                case "bleAutoLock": return BleBridge.autoLock(ctx, p.optBoolean("enable", false)).toString();
                case "bleAutoInterval": return BleBridge.setAutoInterval(ctx, p.optLong("seconds", 60)).toString();
                case "blePowerOpt": return PowerOpt.status(ctx).toString();
                case "blePowerOptRequest": return PowerOpt.askOnce(ctx, true).toString();
                case "blePowerOptOnce": return PowerOpt.askOnce(ctx, false).toString();
                case "bleBgScan": return BleBridge.setBgScan(ctx, p.optBoolean("enable", true)).toString();
                case "openAutoStart": return BleBridge.openAutoStart(ctx).toString();
                case "bleSetMode": return BleBridge.setCtrlMode(ctx, p.optString("mode", "cloud")).toString();
                case "bleBindMac": return BleBridge.bindMac(ctx, p.optString("mac", "")).toString();
                case "bleClearMac": return BleBridge.clearMac(ctx).toString();
                case "bleAutoBind": return BleBridge.startAutoBind(ctx).toString();
        case "bleAutoFind": return BleBridge.startAutoFind(ctx).toString();
        case "bleAutoFindStatus": return BleBridge.autoFindStatus().toString();
                // 长效连接状态：链路是否在、RSSI、连接/断开次数、最近事件（诊断用）
                case "bleLink": return com.changan.carctrl.ble.NearUnlockService.linkStatus(ctx).toString();
            case "v2Status": return V2Bridge.status(ctx).toString();
            case "v2Provision": return V2Bridge.provision(ctx).toString();
            case "v2Presence": return V2Bridge.presence(ctx, p.optBoolean("enable", false)).toString();
            case "v2Clear": return V2Bridge.clear(ctx).toString();
            // 车况统一入口：本地有开放平台凭证就先读它，没有就走云端主通道
            case "statusSmart": return statusSmart(p).toString();
            // 开放平台网关（扫码 OAuth 凭证直连）：车况 / 控车
            case "oaStatus": return openApiStatus().toString();
            case "oaControl": return openApiControl(p.optString("cmd", "")).toString();
            case "sessionMigrate": {
                // 会话已收敛为单一账号 token 键位；保留动作仅返回诊断信息，不再做 kc→账号回填
                return new JSONObject().put("ok", true).put("moved", false)
                        .put("hasToken", !sp.getString("token", "").isEmpty()).toString();
            }
            case "oaTokenInfo": {
                // 登录态以账号态 token 为唯一口径，不再从钥匙/扫码键位回填或参与判定
                String qt = sp.getString("qr_token", ""), qs = sp.getString("qr_secret", "");
                String at = sp.getString("token", "");
                // 账号 id 来自短信登录/车辆列表的 userId，历史数据可回退 car_belong
                String uid = sp.getString("userId", "");
                if (uid.isEmpty()) uid = sp.getString("car_belong", "");
                SxLog.i(TAG, "tokenInfo uidLen=" + uid.length());
                String ph = sp.getString("phone", "");
                if (ph.length() >= 7) ph = ph.substring(0, 3) + "****" + ph.substring(ph.length() - 4);
                return new JSONObject().put("hasToken", !at.isEmpty())
                        .put("hasAccount", !at.isEmpty()).put("hasQr", !qt.isEmpty())
                        .put("hasSecret", !qs.isEmpty())
                        .put("uid", uid).put("phone", ph)
                        .put("expiresAt", sp.getLong("expiresAt", 0L)).toString();
            }
            case "oaRepairUid": {
                // 账号 id 可能没随登录一起下发：从车辆列表补一次，拿到就落到本地
                String got = sp.getString("userId", "");
                if (got.isEmpty()) {
                    try { cars(); } catch (Throwable e) { SxLog.quiet("ApiBridge", e); }
                    got = sp.getString("userId", "");
                }
                SxLog.i(TAG, "repairUid uidLen=" + got.length());
                return new JSONObject().put("ok", !got.isEmpty()).put("uidLen", got.length()).toString();
            }
            case "appInfo": {
                // 版本号以 APK 为准，前端不再写死，避免显示与实际包不一致
                String vn = "";
                long vc = 0;
                try {
                    android.content.pm.PackageInfo pi = ctx.getPackageManager()
                            .getPackageInfo(ctx.getPackageName(), 0);
                    vn = pi.versionName == null ? "" : pi.versionName;
                    vc = android.os.Build.VERSION.SDK_INT >= 28 ? pi.getLongVersionCode() : pi.versionCode;
                } catch (Throwable ignored) { SxLog.quiet("ApiBridge", ignored); }
                return new JSONObject().put("ok", true).put("versionName", vn).put("versionCode", vc).toString();
            }
                // WiFi 省电判据需要定位权限才能读到 WiFi 信号强度（Android 12+ 限制）
                case "wifiPerm": {
                    boolean granted = ctx.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)
                            == android.content.pm.PackageManager.PERMISSION_GRANTED;
                    if (!granted && ctx instanceof android.app.Activity) {
                        try {
                            ((android.app.Activity) ctx).requestPermissions(
                                    new String[]{android.Manifest.permission.ACCESS_FINE_LOCATION}, 3301);
                        } catch (Throwable ignored) { SxLog.quiet("ApiBridge", ignored); }
                    }
                    return new JSONObject().put("ok", true).put("granted", granted)
                            .put("msg", granted ? "定位权限已具备，WiFi 省电判据可用（系统定位也需开启）"
                                    : "已弹出定位授权，请选择「仅在使用中允许」；授权后连 WiFi 才会暂停探测").toString();
                }
                case "debugGet": return new JSONObject()
                        .put("ok", true)
                        .put("debug", ctx.getSharedPreferences("carctrl", Context.MODE_PRIVATE)
                                .getBoolean("debug_mode", false)).toString();
                case "debugSet": {
                    boolean on = p.optBoolean("on", false);
                    ctx.getSharedPreferences("carctrl", Context.MODE_PRIVATE).edit()
                            .putBoolean("debug_mode", on).apply();
                    SxLog.setVerbose(on);
                    return new JSONObject().put("ok", true).put("debug", on)
                            .put("msg", on ? "调试模式已开启（adb 诊断入口可用，用完记得关闭）"
                                    : "调试模式已关闭（诊断入口全部忽略）").toString();
                }
                case "control": return controlSmart(p).toString();
                case "state": return state().toString();
                case "sendCode": return sendCode(p).toString();
                case "login": return login(p).toString();
                case "loginAll": return loginAll(p).toString();
                case "cyProvision": {
                    // 走完整链路：对账 → 无可认领则申请（按车主全量授权位提交）→ 轮询下载 → 本地导入。
                    // 之前这里只调 SxKeyCloud.provision（只会认领已有钥匙），云端没钥匙时永远 downloadIds=0。
                    String gate = kcGate();
                    return (gate.isEmpty() ? BleBridge.cloudProvision(ctx)
                            : new JSONObject().put("ok", false).put("msg", gate)).toString();
                }
                case "kcLogin":
                    return kcLogin(p.optString("phone", sp.getString("phone", "")),
                            p.optString("code", "")).toString();
                case "kcInfo": {
                    String xt = sp.getString("kc_token", "");
                    return new JSONObject().put("hasToken", !xt.isEmpty()).put("len", xt.length())
                            .put("expireAt", sp.getLong("kc_exp", 0L)).toString();
                }
                case "logout": return logout().toString();
                case "cars": return cars().toString();
                case "status": return statusSmart(p).toString();
                case "capabilities": return capabilities().toString();
                case "capsParse": return capsParse(p).toString();
                case "capsPreview": return capsPreview(p).toString();
                case "exec": return controlSmart(p).toString();
                case "driving": return driving(p).toString();
                case "trajectory": return trajectory(p).toString();
                case "photos": return photos(p).toString();
                case "carcheck": return carcheck(p).toString();
                case "maintInfo": return maintInfo(p).toString();
                case "setCar": return setCar(p).toString();
                case "setPin": return setPin(p).toString();
                default:
                    return new JSONObject().put("error", "unknown api: " + name).toString();
            }
        } catch (Exception e) {
            SxLog.e(TAG, "api " + name + " failed", e);
            try { return new JSONObject().put("ok", false)
                    .put("msg", e.getMessage() == null ? "error" : e.getMessage())
                    .put("error", e.getMessage() == null ? "error" : e.getMessage()).toString(); }
            catch (Exception ignore) { return "{\"ok\":false,\"error\":\"error\"}"; }
        }
    }

    private JSONObject state() {
        JSONObject o = new JSONObject();
        try {
            o.put("loggedIn", !token().isEmpty());
            o.put("phone", sp.getString("phone", ""));
            o.put("carId", carId());
            o.put("vin", sp.getString("vin", ""));
            o.put("carName", sp.getString("carName", ""));
            o.put("pinSet", !pin().isEmpty());
            o.put("expiresAt", sp.getLong("expiresAt", 0));
            String vin = sp.getString("vin", "");
            o.put("vin", vin);
            // 服务端按 VIN/配置码下发 funCode：优先取当前 VIN 专属缓存，避免多车串配置
            String fc = sp.getString("funCode", "");
            if (!vin.isEmpty()) {
                String perVin = sp.getString("funCode_" + vin, "");
                if (!perVin.isEmpty()) fc = perVin;
            }
            o.put("funCode", fc.isEmpty() ? JSONObject.NULL : new JSONObject(fc));
            String cars = sp.getString("cars", "");
            o.put("cars", cars.isEmpty() ? JSONObject.NULL : new JSONObject(cars));
        } catch (Exception e) { SxLog.e(TAG, "state", e); }
        return o;
    }

    /**
     * 登录验证码下发：与官方登录页同源。
     * 旧的 /api/sms/sendAuthcode 是绑定车辆/找回密码通道（字段 contact/usage），
     * 不会给登录交换 stageOne 签发可用验证码；登录链路必须先取 RSA 公钥，
     * 再用 OAEP-SHA256 加密手机号POST /app2/api/v2/user/login/code。
     */
    private JSONObject sendCode(JSONObject p) throws Exception {
        String phone = p.optString("phone", "");
        if (!phone.matches("1[0-9]{10}")) {
            return new JSONObject().put("ok", false).put("code", 40000).put("msg", "请输入 11 位手机号");
        }
        String deviceToken = android.provider.Settings.Secure.getString(
            ctx.getContentResolver(), android.provider.Settings.Secure.ANDROID_ID);
        if (deviceToken == null || deviceToken.isEmpty()) {
            return new JSONObject().put("ok", false).put("code", -1).put("msg", "无法读取设备标识，请重试");
        }
        deviceToken = deviceToken.replace("+", "1");
        JSONObject kr = request(BASE + "/app2/api/v2/security/key?token=" + enc(deviceToken), "GET", null);
        Object kd = kr.opt("data");
        String pub = kd instanceof String ? (String) kd
            : kd instanceof JSONObject ? ((JSONObject) kd).optString("publicKey", "") : "";
        if (pub.isEmpty()) {
            return new JSONObject().put("ok", false)
                .put("code", kr.optInt("code", -1))
                .put("msg", "获取验证码加密公钥失败，请稍后重试");
        }
        String encrypted = encryptText(phone, pub);
        JSONObject r = request(BASE + "/app2/api/v2/user/login/code", "POST",
            form(new JSONObject().put("mobile", encrypted).put("token", deviceToken)));
        SxLog.i(TAG, "sendCode => code=" + r.opt("code") + " success=" + r.optBoolean("success", false)
                + " msg=" + r.optString("msg", ""));
        return r;
    }

    /** 钥匙通道车控登录（v2）：返回 data.token，SxKey registerSdk 认这个 token。 */
    private JSONObject kcLogin(String phone, String code) throws Exception {
        JSONObject f = new JSONObject()
            .put("phone", phone)
            .put("verifyCode", code)
            .put("needToken", "false")
            .put("isNev", "0")
            .put("type", "0");
        String[][] hdr = new String[][]{
            {"vcs-app-id", "inCall"},
            {"charset", "utf-8"},
            {"User-Agent", "okhttp/4.12.0"}
        };
        JSONObject r = request(BASE + "/app2/api/v2/user/login", "POST", form(f), hdr);
        JSONObject out = new JSONObject().put("code", r.optInt("code", -1)).put("msg", r.optString("msg", ""));
        JSONObject d = r.optJSONObject("data");
        if (r.optInt("code", -1) == 0 && d != null) {
            String tk = d.optString("token", "");
            out.put("tokenLen", tk.length());
            if (!tk.isEmpty()) {
                long exp = d.optLong("expiresIn", d.optLong("expires_in", 3600));
                android.content.SharedPreferences.Editor ked = sp.edit()
                    .putString("kc_token", tk)
                    .putString("kc_refresh", d.optString("refreshToken", ""))
                    .putString("kc_uid", d.optString("userId", ""))
                    .putLong("kc_exp", System.currentTimeMillis() + exp * 1000L);
                // 只写钥匙通道自己的键：凭证方向固定为「车况通道 → 钥匙通道」，
                // 这里绝不回写账号态，两条通道不再互相覆盖
                ked.apply();
                out.put("ok", true);
            }
        } else {
            out.put("ok", false);
        }
        // 只记 code/msg，不输出服务端完整响应（日志脱敏红线）
        SxLog.i(TAG, "kcLogin => code=" + out.optInt("code", -1) + " msg=" + out.optString("msg", ""));
        return out;
    }

    /** 申请蓝牙钥匙的登录态闸门：只认账号 token，可用返回空串，否则返回给用户看的原因。 */
    private String kcGate() {
        if (!sp.getString("token", "").isEmpty()) return "";
        return "登录已失效：请重新登录后再申请蓝牙钥匙";
    }

    /** 用 kc_refresh 走 OAuth 刷新，续期成功则覆盖本地 token（跟车况通道同一套刷新网关）。 */
    private boolean refreshKc(String rf) {
        try {
            String url = IOV + "/cac/api/v1/oauth2/refresh_token?client_id=" + kRefreshClient
                    + "&refresh_token=" + enc(rf);
            JSONObject r = request(url, "GET", null);
            JSONObject d = r.optJSONObject("data");
            if (d == null) d = r;
            boolean ok = r.optString("status_code", "").equals("0") || r.optInt("code", -1) == 0;
            String nt = d.optString("access_token", "");
            if (!ok || nt.isEmpty()) return false;
            sp.edit().putString("kc_token", nt)
                    .putString("kc_refresh", d.optString("refresh_token", rf))
                    .putLong("kc_exp", System.currentTimeMillis() + d.optLong("expires_in", 3600) * 1000L)
                    .apply();
            SxLog.i(TAG, "kc token refreshed");
            return true;
        } catch (Exception e) {
            SxLog.w(TAG, "kc refresh failed", e);
            return false;
        }
    }

    /**
     * 换号登录时清掉上一账号的会话与车辆状态：
     * 车、钥匙、权限位都属于账号，留着就会串车、串号，车况和签发都会拿错对象。
     */
    private void clearCarState() {
        SharedPreferences.Editor ed = sp.edit()
                .remove("carId").remove("vin").remove("carName").remove("cars")
                .remove("userId").remove("pinCode").remove("funCode").remove("cfg")
                .remove("token").remove("refresh").remove("expiresAt").remove("cfg_preview")
                .remove("kc_token").remove("kc_refresh").remove("kc_uid").remove("kc_exp")
                .remove("device_reported");
        for (String k : sp.getAll().keySet()) {
            if (k != null && (k.startsWith("funCode_") || k.startsWith("cfg_"))) ed.remove(k);
        }
        ed.apply();
        SxLog.i(TAG, "换号登录：已清空上一账号的会话与车辆状态");
    }

    /**
     * 一次验证码登录：只做一次 stageOne 登录交换，成功后单一账号 token 供全链路共用。
     * 车辆列表与设备上报仍按原顺序补拉，失败不影响登录结果。
     */
    private JSONObject loginAll(JSONObject p) throws Exception {
        final String phone = p.optString("phone", ""), code = p.optString("code", "");
        // 换了手机号登录：先把上一账号的会话与车辆状态清掉，否则会沿用旧 carId/VIN 去查车况、签钥匙
        String prevPhone = sp.getString("phone", "");
        if (!prevPhone.isEmpty() && !prevPhone.equals(phone)) clearCarState();

        // 主通道：车况（账号态）登录。一次验证码只做这一次登录交换，失败就是失败
        JSONObject app2;
        try {
            app2 = login(new JSONObject().put("phone", phone).put("code", code));
        } catch (Exception e) {
            app2 = new JSONObject().put("ok", false).put("error", String.valueOf(e.getMessage()));
        }
        boolean app2Ok = app2 != null && app2.optBoolean("loginOk", false);
        JSONObject out = new JSONObject()
                .put("ok", app2Ok)
                .put("app2Ok", app2Ok)
                .put("app2Code", app2 == null ? -1 : app2.optInt("code", -1))
                .put("kcOk", false);
        if (!app2Ok) {
            out.put("msg", "验证码校验失败或已过期，请重新获取");
            SxLog.i(TAG, "loginAll => 主通道未通过 code=" + out.opt("app2Code"));
            return out;
        }

        // 车辆列表：carId / VIN / funCode 全靠它落盘，进主页就能看车、控车、申请钥匙。
        // 首次登录云端令牌生效有短暂延迟，按预算补拉几次，不能让用户进主页就看到「未获取到车辆 carId」。
        boolean hasCar = ensureCarId(6, 15000L);
        out.put("carId", sp.getString("carId", ""));
        out.put("vin", sp.getString("vin", ""));
        String carsRaw = sp.getString("cars", "");
        if (!carsRaw.isEmpty()) {
            try { out.put("cars", new JSONObject(carsRaw).opt("data")); }
            catch (Exception ignore) { SxLog.quiet(TAG, ignore); }
        }
        // 首次登录强制唤醒并预拉一次车况：进主页直接是最新数据，而不是旧缓存或同步态
        if (hasCar) {
            try {
                JSONObject st = status(new JSONObject().put("wake", true));
                out.put("statusOk", st.optBoolean("ok", false));
            } catch (Exception e) { SxLog.w(TAG, "登录后强制刷新车况失败", e); }
        } else {
            out.put("pendingCarId", true);
        }
        out.put("msg", "已登录");
        SxLog.i(TAG, "loginAll => 主通道通过 hasCar=" + hasCar
                + " statusOk=" + out.optBoolean("statusOk", false));
        try { out.put("device", deviceSync()); } catch (Exception ignore) { SxLog.quiet(TAG, ignore); }
        return out;
    }

    private JSONObject login(JSONObject p) throws Exception {
        JSONObject f = new JSONObject()
            .put("mobile", p.optString("phone", ""))
            .put("vercode", p.optString("code", ""));
        JSONObject r = request(BASE + "/app2/api/oauth2login/token/stageOne", "POST", form(f));
        if (okResp(r)) {
            Object node = r.opt("data");
            if (node instanceof String) node = carNode(node);
            if (node instanceof JSONObject) {
                JSONObject d = (JSONObject) node;
                // 契约 /user/login 返回 token；本网关实测用 access_token，两者兼容取首个非空
                String tk = firstNonEmpty(d, "access_token", "token", "accessToken");
                if (!tk.isEmpty()) {
                    android.content.SharedPreferences.Editor ed = sp.edit()
                        .putString("token", tk)
                        .putString("refresh", firstNonEmpty(d, "refresh_token", "refreshToken"))
                        .putString("phone", p.optString("phone", ""))
                        // 账号态登录一旦建立，就把过去遗留的开放平台与钥匙通道凭证清空，只保留一份账号会话
                        .putString("qr_token", "").putString("qr_secret", "")
                        .remove("kc_token").remove("kc_refresh").remove("kc_uid").remove("kc_exp")
                        .putLong("expiresAt", System.currentTimeMillis()
                                + d.optLong("expires_in", d.optLong("expiresIn", 7200)) * 1000);
                    if (!d.optString("pinCode", "").isEmpty()) ed.putString("pinCode", d.optString("pinCode", ""));
                    String uid = firstNonEmpty(d, "userId", "user_id");
                    if (!uid.isEmpty()) ed.putString("userId", uid);
                    ed.apply();
                    r.put("loginOk", true);
                }
            }
        }
        return r;
    }

    private JSONObject openApiStatus() throws Exception {
        JSONObject o = new JSONObject();
        String cid = carId();
        if (cid.isEmpty() && !ensureCarId(2, 5000L)) return o.put("ok", false).put("pendingCarId", true)
                .put("error", "正在同步车辆信息，请稍候");
        cid = carId();
        try {
            JSONObject r = new com.changan.carctrl.cloud.OpenApi(ctx).statusNormalized(cid);
            o.put("ok", r.optInt("code", -1) == 0);
            o.put("carId", cid);
            o.put("carStatus", r.opt("carStatus"));
            o.put("raw", r);
        } catch (com.changan.carctrl.cloud.OpenApi.AuthExpired e) {
            o.put("ok", false).put("authExpired", true).put("error", e.getMessage());
        } catch (Exception e) {
            SxLog.e(TAG, "oaStatus", e);
            o.put("ok", false).put("error", String.valueOf(e.getMessage()));
        }
        return o;
    }

    private JSONObject openApiControl(String cmd) throws Exception {
        JSONObject o = new JSONObject();
        String[] c = com.changan.carctrl.cloud.OpenApi.cmdOf(cmd);
        if (c == null) return o.put("ok", false).put("error", "未知指令：" + cmd);
        String cid = carId();
        if (cid.isEmpty() && !ensureCarId(2, 5000L)) return o.put("ok", false).put("pendingCarId", true)
                .put("error", "正在同步车辆信息，请稍候");
        cid = carId();
        try {
            JSONObject r = new com.changan.carctrl.cloud.OpenApi(ctx).control(cid, c[0], c[1], null);
            o.put("cmd", cmd).put("carId", cid).put("resp", r);
            o.put("ok", r.optBoolean("ok", false));
            o.put("status", r.optString("status", ""));
            if (r.has("msg")) o.put("msg", r.optString("msg", ""));
            if (r.has("send")) o.put("send", r.opt("send"));
        } catch (com.changan.carctrl.cloud.OpenApi.AuthExpired e) {
            o.put("ok", false).put("authExpired", true).put("error", e.getMessage());
        } catch (Exception e) {
            SxLog.e(TAG, "oaControl", e);
            o.put("ok", false).put("error", String.valueOf(e.getMessage()));
        }
        return o;
    }

    private JSONObject logout() throws Exception {        // 保留控车通道偏好：退出登录不应把用户选好的「蓝牙钥匙/云端」通道悄悄改回云端
        String mode = sp.getString("ctrl_mode", "cloud");
        sp.edit().clear().putBoolean("seeded", true).putString("ctrl_mode", mode).apply();
        return new JSONObject().put("ok", true);
    }

    private JSONObject cars() throws Exception {
        String url = withToken(BASE + "/app2/api/user/cars?type=0&token=TOKEN");
        // 契约 /user/cars 为 POST 表单信封；实测 GET 不被支持，主路径必须 POST + 空 body
        JSONObject r = request(url, "POST", "");
        JSONArray arr = dataArray(r.opt("data"), 2);
        // POST 空 data 或失败时按接口手册用 GET 补一次，仅一次不循环
        if ((arr == null || arr.length() == 0) && !r.optBoolean("authExpired", false)) {
            JSONObject retry = request(url, "GET", null);
            JSONArray ra = dataArray(retry.opt("data"), 2);
            if (ra != null && ra.length() > 0 && (okResp(retry) || !okResp(r))) {
                r = retry;
                arr = ra;
            }
        }
        SxLog.i(TAG, "cars => http=" + r.optInt("httpCode", -1) + " code=" + r.opt("code")
                + " len=" + (arr == null ? -1 : arr.length()) + " ok=" + okResp(r)
                + " msg=" + r.optString("msg", r.optString("message", "")));
        if (okResp(r) && arr != null && arr.length() > 0 && !r.optBoolean("authExpired", false)) {
            // 昵称来自云端车辆列表，每位用户不同；多车时优先匹配当前 carId，避免取错昵称
            String cid = carId();
            JSONObject c = arr.optJSONObject(0);
            if (c == null) c = new JSONObject();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String id = o.optString("carId", o.optString("id", ""));
                if (!cid.isEmpty() && cid.equals(id)) { c = o; break; }
            }
            String tryNick = firstNonEmpty(c, "carName", "nickName", "nickname", "vehicleName");
            String uid = firstNonEmpty(c, "userId", "user_id", "ownerId", "memberId", "memberUserId", "uid");
            if (uid.isEmpty()) uid = firstNonEmpty(r, "userId", "user_id", "ownerId", "memberId", "uid");
            if (uid.isEmpty()) {
                String bg = firstNonEmpty(c, "belong");
                if (bg.length() >= 6 && bg.matches("[0-9]+")) uid = bg;
            }
            if (!uid.isEmpty()) sp.edit().putString("userId", uid).apply();
            // 当前 carId 必须来自这次的车辆列表：换号/换车后旧 carId 留着会去查别人车，
            // 所以列表里没有它就改用列表第一辆，并把 VIN 一起纠正（VIN 是钥匙签发与权限位的键）。
            String pickedId = c.optString("carId", c.optString("id", ""));
            String pickedVin = c.optString("vin", "");
            boolean keepCurrent = !cid.isEmpty() && cid.equals(pickedId);
            SharedPreferences.Editor ed = sp.edit();
            String useId = keepCurrent ? cid : pickedId;
            if (!useId.isEmpty()) ed.putString("carId", useId);
            String oldVin = sp.getString("vin", "");
            if (!pickedVin.isEmpty() && !pickedVin.equals(oldVin)) {
                ed.putString("vin", pickedVin);
                if (!keepCurrent) ed.remove("vin_" + oldVin);
            }
            if (!tryNick.isEmpty()) ed.putString("carName", tryNick);
            // 服务端按 VIN/配置码下发 funCode：为每辆车单独缓存，切车/配置变更后按 VIN 取用
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String v = o.optString("vin", "");
                String f = funCodeOf(o);
                if (!v.isEmpty() && !f.isEmpty()) ed.putString("funCode_" + v, f);
                // 同一条响应里的 json 是车辆功能配置（#能力位 -> 0/1），按 VIN 存一份做界面能力判定
                String cfg = cfgOf(o);
                if (!v.isEmpty() && !cfg.isEmpty()) ed.putString("cfg_" + v, cfg);
                // belong 区分自有车与他人/共享车（官方以 "other" 标记），决定按钮是否可下发
                String bg = firstNonEmpty(o, "belong");
                if (!v.isEmpty() && !bg.isEmpty()) ed.putString("belong_" + v, bg);
            }
            String curFc = funCodeOf(c);
            if (!curFc.isEmpty()) ed.putString("funCode", curFc);
            String curCfg = cfgOf(c);
            if (!curCfg.isEmpty()) ed.putString("cfg", curCfg);
            String curBg = firstNonEmpty(c, "belong");
            if (!curBg.isEmpty()) ed.putString("belong", curBg);
            ed.apply();
            sp.edit().putString("cars", r.toString()).apply();
        }
        return r;
    }

    /** 从车辆对象提取 funCode 字符串（服务端可能返回 JSON 字符串或对象） */
    private static String funCodeOf(JSONObject o) {
        if (o == null) return "";
        Object fc = o.opt("funCode");
        if (fc instanceof String) return (String) fc;
        if (fc instanceof JSONObject) return fc.toString();
        return "";
    }

    /** 从车辆对象提取功能配置串（同一条车辆档案响应里的 json 字段，键为 #能力位） */
    private static String cfgOf(JSONObject o) {
        if (o == null) return "";
        Object j = o.opt("json");
        if (j instanceof String) return ((String) j).trim();
        if (j instanceof JSONObject) return j.toString();
        return "";
    }

    /**
     * 把车辆功能配置里散落在各段落（carControl / toolkit/newService / remoteBaseControl / 空调段…）的
     * "#能力位 -> 0|1" 拍平成一张表。缺失的键不落表，由界面按本地默认决定显示。
     */
    private static JSONObject capsOf(String cfgJson) {
        JSONObject out = new JSONObject();
        if (cfgJson == null) return out;
        String s = cfgJson.trim();
        if (s.isEmpty()) return out;
        if (s.startsWith("{")) {
            try { collectCaps(new JSONObject(s), out); } catch (Exception ignore) { SxLog.quiet("ApiBridge", ignore); }
        }
        // 兼容从原始响应里整段复制的情况：内层 json 是字符串，引号被转义，需要先还原再解析
        if (out.length() == 0) {
            String un = s.replace("\\\"", "\"").replace("\\/", "/");
            int a = un.indexOf('{'), b = un.lastIndexOf('}');
            if (a >= 0 && b > a) {
                try { collectCaps(new JSONObject(un.substring(a, b + 1)), out); } catch (Exception ignore) { SxLog.quiet("ApiBridge", ignore); }
            }
        }
        return out;
    }

    private static void collectCaps(Object o, JSONObject out) {
        if (o instanceof JSONObject) {
            JSONObject j = (JSONObject) o;
            Iterator<String> it = j.keys();
            while (it.hasNext()) {
                String k = it.next();
                Object v = j.opt(k);
                if (k.startsWith("#")) {
                    int n = -1;
                    if (v instanceof Number) n = ((Number) v).intValue();
                    else if (v instanceof String) {
                        try { n = Integer.parseInt(((String) v).trim()); } catch (Exception ignore) { SxLog.quiet("ApiBridge", ignore); }
                    }
                    if (n == 0 || n == 1) {
                        try { out.put(k, n); } catch (Exception ignore) { SxLog.quiet("ApiBridge", ignore); }
                    }
                    if (v instanceof JSONObject || v instanceof JSONArray) collectCaps(v, out);
                } else if (v instanceof JSONObject || v instanceof JSONArray) {
                    collectCaps(v, out);
                }
            }
        } else if (o instanceof JSONArray) {
            JSONArray a = (JSONArray) o;
            for (int i = 0; i < a.length(); i++) collectCaps(a.opt(i), out);
        }
    }

    private JSONObject status(JSONObject p) throws Exception {
        // 未登录就是未登录：车况页应提示「请先登录」，不能伪装成「正在同步车辆信息」。
        // 只有已登录但 carId 尚未落盘时，才走下面的强制补拉与同步态。
        if (token().isEmpty()) {
            return new JSONObject().put("ok", false).put("needLogin", true)
                    .put("error", "请先登录后查看车况");
        }
        String cid = p.optString("carId", "");
        if (!cid.isEmpty()) { sp.edit().putString("carId", cid).apply(); }
        // 本地没有 carId（例如刚登录、令牌尚未在云端生效）时补拉车辆列表；
        // 仍未拿到也只回「同步中」而非技术报错，界面会自动重试，不让用户看到 carId 字样
        if (!ensureCarId(3, 8000L)) {
            return new JSONObject().put("ok", false).put("pendingCarId", true)
                    .put("error", "正在同步车辆信息，请稍候");
        }
        // 手动刷新 / 指令成功后主动唤醒休眠 T-BOX，给车机一个上报窗口再读，
        // 避免一直读到几小时前的旧快照；自动 60 秒轮询不带 wake，不额外耗电。
        if (p.optBoolean("wake", false)) {
            try {
                request(BASE + "/app2/api/control/pre-wakeup?token=" + enc(token())
                    + "&carId=" + enc(carId()), "POST", "");
                Thread.sleep(1500L);
            } catch (Exception e) {
                SxLog.w(TAG, "status pre-wakeup failed, continue", e);
            }
        }
        String q = "/appserver/api/index/getCarData?carId=" + enc(carId()) +
            "&loading=false&ErrorAutoProjectile=false&token=TOKEN";
        String url = withToken(BASE + q);
        JSONObject r = request(url, "POST", "");
        Object node = r.opt("data");
        // 接口手册：data 为空时改 GET 重试一次，避免车况卡在旧值
        if (emptyNode(node) && !r.optBoolean("authExpired", false)) {
            JSONObject retry = request(url, "GET", null);
            if (okResp(retry) || !okResp(r)) { r = retry; node = retry.opt("data"); }
        }
        JSONObject out = new JSONObject();
        out.put("code", r.opt("code"));
        out.put("msg", r.opt("msg"));
        if (r.has("success")) out.put("success", r.optBoolean("success", false));
        if (r.optBoolean("encrypted", false)) out.put("encrypted", true);
        JSONObject car = carNode(node);
        out.put("carStatus", car);
        // App 前台拉到车况后同步到桌面卡片缓存并刷新，保证桌面与 App 内数据一致
        if (car.length() > 0) {
            // 车况里带 carName（用户自定义昵称，每人不同），同步给桌面卡片标题
            String nick = firstNonEmpty(car, "carName", "nickName", "nickname");
            if (!nick.isEmpty() && !nick.equals(sp.getString("carName", "")))
                sp.edit().putString("carName", nick).apply();
            try { WidgetProvider.syncFromApp(ctx, car); } catch (Exception ignore) { SxLog.quiet("ApiBridge", ignore); }
        }
        return out;
    }

    /** 车况是否已落锁：统一委托 CarState.locked，避免多处实现漂移。 */
    private static boolean carLocked(JSONObject car) {
        return com.changan.carctrl.CarState.locked(car);
    }

    private static String firstNonEmpty(JSONObject o, String... keys) {
        for (String k : keys) {
            Object v = o.opt(k);
            if (v != null && v != JSONObject.NULL) {
                String s = String.valueOf(v).trim();
                if (!s.isEmpty() && !"null".equalsIgnoreCase(s)) return s;
            }
        }
        return "";
    }

    private JSONObject capabilities() throws Exception {
        JSONObject out = new JSONObject();
        // 无硬件预览：本机存了一份别的车的车辆功能配置时，直接用它的 #能力位 渲染按钮，
        // 不读网络、不看当前车，方便没有对应硬件的账号验证按钮是否会出现。
        String preview = sp.getString("cfg_preview", "");
        if (!preview.isEmpty()) {
            JSONObject caps = capsOf(preview);
            out.put("code", 0).put("msg", "preview").put("preview", true)
               .put("cmds", new JSONArray()).put("caps", caps);
            SxLog.i(TAG, "capabilities(preview) => caps=" + caps.length() + " cfgLen=" + preview.length());
            return out;
        }
        if (token().isEmpty() || carId().isEmpty()) { out.put("cmds", new JSONArray()); out.put("caps", new JSONObject()); return out; }
        JSONObject f = new JSONObject().put("token", token()).put("carId", carId()).put("isNev", "0");
        JSONObject r = request(BASE + "/api/car/getControlInfo", "POST", form(f));
        final JSONArray cmds = new JSONArray();
        // 该接口 data 可能是 JSON 对象/数组，也可能是 JSON 字符串（与 getCarData 一致），统一解析后再遍历
        Object d = r.opt("data");
        if (d instanceof String) {
            String ds = ((String) d).trim();
            if (ds.startsWith("[")) {
                try { d = new JSONArray(ds); } catch (Exception ignore) { SxLog.quiet("ApiBridge", ignore); }
            } else if (ds.startsWith("{")) {
                try { d = new JSONObject(ds); } catch (Exception ignore) { SxLog.quiet("ApiBridge", ignore); }
            }
        }
        walk(d, cmds);
        // 指令有效性：同一条返回里 valid=false 的指令（未开通/不适用）单独收一份，界面置灰而不是直接藏掉
        Set<String> invalid = new java.util.HashSet<>();
        walkInvalid(d, invalid);
        // 车辆功能配置（#能力位 0/1）：优先当前车缓存，缺失时按 VIN 取；仍为空则从车辆列表补一次
        String cfg = sp.getString("cfg", "");
        if (cfg.isEmpty()) {
            String vin = sp.getString("vin", "");
            if (!vin.isEmpty()) cfg = sp.getString("cfg_" + vin, "");
        }
        if (cfg.isEmpty()) {
            try {
                cars();
                cfg = sp.getString("cfg", "");
                if (cfg.isEmpty()) {
                    String vin = sp.getString("vin", "");
                    if (!vin.isEmpty()) cfg = sp.getString("cfg_" + vin, "");
                }
            } catch (Exception ignore) { SxLog.quiet("ApiBridge", ignore); }
        }
        out.put("code", r.opt("code"));
        out.put("msg", r.opt("msg"));
        out.put("cmds", cmds);
        out.put("invalid", new JSONArray(invalid));
        // 车辆归属：自有车可下发，他人/共享车（belong=other）只读，避免替车主控车
        String belong = sp.getString("belong", "");
        if (belong.isEmpty()) {
            String vin = sp.getString("vin", "");
            if (!vin.isEmpty()) belong = sp.getString("belong_" + vin, "");
        }
        boolean shared = "other".equalsIgnoreCase(belong.trim());
        out.put("belong", belong);
        out.put("perm", shared ? "shared" : "owner");
        JSONObject caps = capsOf(cfg);
        out.put("caps", caps);
        SxLog.i(TAG, "capabilities => cmds=" + cmds.length() + " caps=" + caps.length()
                + " invalid=" + invalid.size() + " belong=" + belong + " cfgLen=" + cfg.length());
        return out;
    }

    /**
     * 收集「看得见但点不了」的指令：同一层里带 cmd/command/action 字段且 valid 显式为假。
     * 只认显式 valid，缺失 valid 的条目视为有效，避免把正常指令误置灰。
     */
    private static void walkInvalid(Object o, Set<String> bad) {
        if (o instanceof JSONObject) {
            JSONObject j = (JSONObject) o;
            String cmd = "";
            Iterator<String> it = j.keys();
            while (it.hasNext()) {
                String k = it.next();
                if (k.startsWith("#")) continue;
                if (k.toLowerCase().matches(".*(cmd|command|action).*") && j.opt(k) instanceof String && cmd.isEmpty()) {
                    cmd = ((String) j.opt(k)).trim();
                }
            }
            if (!cmd.isEmpty() && j.has("valid")) {
                Object v = j.opt("valid");
                boolean ok = v instanceof Boolean ? ((Boolean) v) : "true".equalsIgnoreCase(String.valueOf(v));
                if (!ok) bad.add(cmd);
            }
            Iterator<String> it2 = j.keys();
            while (it2.hasNext()) {
                Object v = j.opt(it2.next());
                if (v instanceof JSONObject || v instanceof JSONArray) walkInvalid(v, bad);
            }
        } else if (o instanceof JSONArray) {
            JSONArray a = (JSONArray) o;
            for (int i = 0; i < a.length(); i++) walkInvalid(a.opt(i), bad);
        }
    }

    /** 解析一段车辆功能配置文本（车辆列表里的 json 字段原文），只回能力位，不落盘 */
    private JSONObject capsParse(JSONObject p) {
        String raw = p.optString("json", "").trim();
        if (raw.isEmpty()) {
            Object v = p.opt("json");
            if (v instanceof JSONObject) raw = v.toString();
        }
        JSONObject caps = capsOf(raw);
        return new JSONObject().put("ok", true).put("len", raw.length()).put("caps", caps);
    }

    /** 存/清无硬件预览用的车辆功能配置：json 传空串即清除 */
    private JSONObject capsPreview(JSONObject p) {
        String raw = p.optString("json", "").trim();
        if (raw.isEmpty()) {
            sp.edit().remove("cfg_preview").apply();
            SxLog.i(TAG, "capsPreview cleared");
            return new JSONObject().put("ok", true).put("preview", false);
        }
        sp.edit().putString("cfg_preview", raw).apply();
        SxLog.i(TAG, "capsPreview saved len=" + raw.length());
        return new JSONObject().put("ok", true).put("preview", true)
            .put("caps", capsOf(raw));
    }

    private static void walk(Object o, JSONArray cmds) {
        if (o instanceof JSONObject) {
            Iterator<String> it = ((JSONObject) o).keys();
            while (it.hasNext()) {
                String k = it.next();
                Object v = ((JSONObject) o).opt(k);
                if (k.toLowerCase().matches(".*(cmd|command|action|code).*") && v instanceof String) {
                    if (!cmds.toString().contains((String) v)) cmds.put(v);
                } else walk(v, cmds);
            }
        } else if (o instanceof JSONArray) {
            JSONArray a = (JSONArray) o;
            for (int i = 0; i < a.length(); i++) walk(a.opt(i), cmds);
        }
    }

    /**
     * 签发通道：认领优先，云端没有就提交申请单领一把新钥匙，再轮询下载。
     * 全程只复用账号登录码，不另起登录；每步返回落盘到 files/provision.json 便于车边取证。
     */
    private JSONObject provisionByIssue(String token, String source) {
        JSONObject o = new JSONObject();
        StringBuilder plog = new StringBuilder();
        try {
            if (token == null || token.isEmpty()) {
                return o.put("ok", false).put("msg", "登录状态无效，请先登录");
            }
            com.changan.carctrl.cloud.CloudKeyProvisioner prov =
                    new com.changan.carctrl.cloud.CloudKeyProvisioner(ctx, line -> {
                        plog.append(line).append('\n');
                        SxLog.i(TAG, "签发 " + line);
                    });
            com.changan.carctrl.cloud.CloudKeyProvisioner.Result r =
                    prov.provision(token, sp.getString("vin", ""));
            SxLog.i(TAG, "签发 结果 src=" + source + " ok=" + r.ok + " msg=" + r.msg
                    + " vk1=" + (r.chanVk1 == null ? 0 : r.chanVk1.length()));
            o.put("src", "issue:" + source).put("ok", r.ok).put("msg", r.msg);
            if (r.ok && r.chanVk1 != null && !r.chanVk1.isEmpty()) {
                try {
                    com.changan.carctrl.key.DigitalKeyMaterial m =
                            new com.changan.carctrl.key.DigitalKeyRepository(ctx)
                                    .importKey(r.chanVk1, "cloud", r.notBefore, r.notAfter);
                    o.put("ok", m != null)
                            .put("msg", m == null ? "钥匙已下发但本地导入失败" : "钥匙已下发并安装");
                } catch (Throwable ti) {
                    SxLog.w(TAG, "签发 导入失败", ti);
                    o.put("ok", false).put("msg", "钥匙导入失败：" + ti);
                }
            }
            o.put("log", plog.toString());
        } catch (Throwable t) {
            try {
                o.put("ok", false).put("msg", "签发通道异常：" + t).put("log", plog.toString());
            } catch (Throwable ignored) { SxLog.quiet(TAG, ignored); }
        }
        return o;
    }

    /** 诊断落盘：把一次调用的完整返回写到外部私有目录 status/provision.json，便于 adb pull 取证。 */
    private void diagDump(String name, String content) {
        try {
            java.io.File dir = ctx.getExternalFilesDir(null);
            if (dir == null) dir = ctx.getFilesDir();
            if (!dir.exists()) dir.mkdirs();
            java.io.File f = new java.io.File(dir, name + ".json");
            java.io.FileOutputStream fo = new java.io.FileOutputStream(f);
            fo.write(content.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            fo.close();
        } catch (Throwable ignored) { SxLog.quiet(TAG, ignored); }
    }

    private JSONObject statusSmart(JSONObject p) throws Exception {
        if (!sp.getString("qr_token", "").isEmpty()) {
            String cid = p.optString("carId", carId());
            if (!cid.isEmpty()) {
                try {
                    JSONObject r = new com.changan.carctrl.cloud.OpenApi(ctx).statusNormalized(cid);
                    JSONObject car = r.optJSONObject("carStatus");
                    if (r.optInt("code", -1) == 0 && car != null && car.length() > 0 && looksLikeCarState(car)) {
                        JSONObject out = new JSONObject()
                            .put("ok", true)
                            .put("code", 0).put("msg", "").put("carStatus", car).put("src", "openapi");
                        String nick = firstNonEmpty(car, "carName", "nickName", "nickname");
                        if (!nick.isEmpty() && !nick.equals(sp.getString("carName", "")))
                            sp.edit().putString("carName", nick).apply();
                        try { WidgetProvider.syncFromApp(ctx, car); } catch (Exception ignore) { SxLog.quiet("ApiBridge", ignore); }
                        return out;
                    }
                    SxLog.i(TAG, "开放平台车况结构未识别，回退 app2");
                } catch (Exception e) {
                    SxLog.w(TAG, "开放平台车况失败，回退 app2：" + e.getMessage());
                }
            }
        }
        JSONObject out = status(p);
        out.put("src", "app2");
        // 车况页以 ok 判定成败，账号态通道这里补齐，避免有数据仍被判失败
        JSONObject car = out.optJSONObject("carStatus");
        if (car != null) diagDump("status", car.toString());
        boolean good = okResp(out) && !out.optBoolean("encrypted", false)
                && car != null && car.length() > 0;
        out.put("ok", good);
        if (!good) {
            String em = out.optString("msg", "");
            if (em.isEmpty()) {
                em = out.optBoolean("encrypted", false) ? "车况响应为密文，当前通道未配置解密器" : "云端未返回车况";
            }
            out.put("error", em);
        }
        SxLog.i(TAG, "statusSmart app2 => code=" + out.opt("code") + " carLen=" + (car == null ? 0 : car.length())
                + " ok=" + good);
        return out;
    }

    /** 开放平台车况里是否含我们认识的锁/发动机/车速/门锁字段：不认识就不切源，避免空白页。 */
    private static boolean looksLikeCarState(JSONObject car) {
        String[] keys = {"lockedStatus", "lockStatus", "doorLockStatus", "centralLockStatus",
                "fireStatus", "engineStatus", "vehicleSpeed", "driverDoorLock",
                "batteryVoltage", "totalMileage"};
        for (String k : keys) {
            if (!com.changan.carctrl.CarState.str(car, k).isEmpty()) return true;
        }
        return false;
    }

    /**
     * 控车统一入口：有扫码授权就走开放平台（不需要控车码、不需要短信 token）；
     * 开放平台没下发成功才回退云端主通道（带控车码那条）。
     * 关键：只要开放平台已返回 taskId（指令已下发），绝不回退，避免同一指令下发两次。
     */
    private JSONObject controlSmart(JSONObject p) throws Exception {
        String cmd = p.optString("cmd", p.optString("type", ""));
        // 通道偏好为蓝牙、且该指令支持 BLE 直连时，先走蓝牙钥匙下发。
        // 失败不静默改走云端（那会让用户在不知情下把指令发到网上），而是把失败原因交回页面，
        // 由用户自己决定要不要切到「云端」通道重试；需要自动降级的调用方显式传 allowCloudFallback=true。
        if ("ble".equalsIgnoreCase(sp.getString("ctrl_mode", "cloud"))
                && com.changan.carctrl.ble.BleEngine.Command.from(cmd) != null) {
            JSONObject br = BleBridge.exec(ctx, cmd);
            br.put("channel", "ble");
            if (br.optBoolean("ok", false)) return br;
            if (!p.optBoolean("allowCloudFallback", false)) {
                br.put("msg", "蓝牙下发未完成：" + br.optString("msg", "车辆未确认")
                        + "（未自动改用云端，可切到「云端」通道后重试）");
                return br;
            }
            SxLog.w(TAG, "蓝牙下发未完成，调用方允许降级走云端：" + br.optString("msg", ""));
        }
        if (!sp.getString("qr_token", "").isEmpty() && !cmd.isEmpty()
                && com.changan.carctrl.cloud.OpenApi.cmdOf(cmd) != null) {
            JSONObject oa = openApiControl(cmd);
            if (oa.optBoolean("ok", false)) return oa.put("channel", "openapi");
            JSONObject resp = oa.optJSONObject("resp");
            boolean dispatched = resp != null && !resp.optString("taskId", "").isEmpty();
            if (dispatched) return oa.put("channel", "openapi");   // 已下发：不二次下发
            SxLog.w(TAG, "开放平台未下发，回退云端主通道：" + oa.optString("error", oa.optString("msg", "")));
        }
        JSONObject out = exec(p);
        out.put("channel", "app2");
        return out;
    }

    /**
     * 设备上报：首次登录后向云端登记本机，云端按账号维度返回一条设备记录。
     * check 返回「尚未上传设备信息」时才 upload；已登记过直接跳过。失败静默，不影响任何功能。
     */
    JSONObject deviceSync() {
        JSONObject out = new JSONObject();
        try {
            String tk = token();
            String cid = carId();
            if (tk.isEmpty() || cid.isEmpty()) return out.put("ok", false).put("msg", "未登录");
            // 云端 check 恒返回「尚未上传设备信息」，不能当判据；本机只上报一次，
            // 避免每次登录都改写云端那条设备记录（upload 会整体重写 extra 字段）。
            if (sp.getBoolean("device_reported", false)) return out.put("ok", true).put("skipped", true);
            JSONObject up = request(BASE + "/app2/api/device/upload?token=" + enc(tk), "POST", "type=0");
            boolean ok = up.optInt("code", -1) == 0;
            if (ok) sp.edit().putBoolean("device_reported", true).apply();
            out.put("uploaded", ok);
            SxLog.i(TAG, "device upload code=" + up.optInt("code", -1));
            out.put("ok", true);
        } catch (Exception e) {
            SxLog.w(TAG, "deviceSync failed", e);
        }
        return out;
    }

    private JSONObject exec(JSONObject p) throws Exception {
        String tk = token();
        String cid = p.optString("carId", "");
        if (cid.trim().isEmpty()) cid = carId();
        if (tk.isEmpty() || cid.isEmpty()) throw new Exception("请先登录并选择车辆");

        // 自动上锁专用安全闸：下发前再读一次实时车况，已落锁则直接跳过，绝不重复下发。
        // 仅当调用方显式传 skipIfLocked=true（离车自动上锁）时生效，不影响手动闭锁与小组件。
        if (p.optBoolean("skipIfLocked", false) && "LockDoor".equals(p.optString("cmd", ""))) {
            try {
                JSONObject st = status(new JSONObject());
                JSONObject car = st.optJSONObject("carStatus");
                if (car != null && carLocked(car)) {
                    SxLog.i(TAG, "skip auto LockDoor: already locked");
                    return new JSONObject().put("ok", true).put("skipped", true)
                        .put("msg", "车辆已落锁，跳过自动上锁下发");
                }
            } catch (Exception e) {
                SxLog.w(TAG, "pre-lock car status check failed, will proceed", e);
            }
        }

        // 0. 控车前唤醒车端 T-BOX：官方下发前先打这一枪，失败不阻断主流程
        try {
            request(BASE + "/app2/api/control/pre-wakeup?token=" + enc(tk) + "&carId=" + enc(cid), "POST", "");
        } catch (Exception e) {
            SxLog.w(TAG, "pre-wakeup failed, continue", e);
        }

        // 1. pinVerifyCode
        JSONObject pv = request(BASE + "/app2/api/control/createPinVerifyCode", "POST",
            form(new JSONObject().put("token", tk)));
        if (pv.optInt("code", -1) != 0) throw new Exception("获取控车码失败：" + pv.optString("msg", "未知"));
        String pinVerifyCode = String.valueOf(pv.opt("data"));

        // 2. RSA 公钥
        JSONObject kr = request(BASE + "/app2/api/v2/security/key?carId=" + enc(cid) +
            "&moblie=&token=" + enc(tk), "GET", null);
        if (kr.optInt("code", -1) != 0) throw new Exception("获取密钥失败：" + kr.optString("msg", "未知"));
        Object kd = kr.opt("data");
        String pubB64;
        if (kd instanceof String) pubB64 = (String) kd;
        else if (kd instanceof JSONObject) {
            JSONObject ko = (JSONObject) kd;
            pubB64 = ko.optString("publicKey", ko.optString("key", ""));
        } else pubB64 = "";

        // 3. 加密（前端 pin 为空时回退到本机保存的控车码）
        String pinInput = p.optString("pin", "").trim();
        if (pinInput.isEmpty()) pinInput = pin().trim();
        JSONObject plain = new JSONObject()
            .put("pinVerifyCode", pinVerifyCode)
            .put("cmd", p.optString("cmd", ""))
            .put("type", p.optString("cmd", ""))
            .put("pin", pinInput)
            .put("wifiPassword", "");
        String s = encryptCmd(plain, pubB64);

        // 4. 执行（空调等指令附带额外参数，云端以 &key=value 拼在 URL 上）
        JSONObject exf = new JSONObject().put("carId", cid).put("token", tk)
            .put("isNev", "0").put("s", s);
        JSONObject extra = p.optJSONObject("params");
        if (extra != null) {
            Iterator<String> eit = extra.keys();
            while (eit.hasNext()) {
                String k = eit.next();
                Object v = extra.opt(k);
                if (v != null && v != JSONObject.NULL && !"".equals(String.valueOf(v))) {
                    exf.put(k, String.valueOf(v));
                }
            }
        }
        String cmd = p.optString("cmd", "");
        boolean photoCmd = "InCarPhoto".equals(cmd) || "photograph".equals(cmd);
        SxLog.i("CarCtrlApi", "exec cmd=" + cmd + " params="
                + (p.optJSONObject("params") == null ? "{}" : p.optJSONObject("params").toString()));
        JSONObject ex = request(BASE + "/app2/api/v3/control/execute?" + form(exf), "POST", "");
        if (photoCmd) SxLog.i("CarCtrlApi", "exec " + cmd + " resp code=" + ex.opt("code")
                + " msg=" + ex.optString("msg", ""));
        if (ex.optInt("code", -1) != 0) throw new Exception("指令下发失败：" + ex.optString("msg", "未知"));
        Object exd = ex.opt("data");
        String taskId = null;
        if (exd instanceof JSONObject) {
            JSONObject eo = (JSONObject) exd;
            taskId = eo.optString("taskId", eo.optString("id", null));
        }

        if (taskId == null) return new JSONObject().put("ok", true).put("msg", "已下发").put("taskId", JSONObject.NULL);

        // 5. 轮询（总预算 25 秒：40 轮 × 500ms 只是上限，不能因为网络慢就无限拖）
        String lastStatus = "";
        long pollDeadline = System.currentTimeMillis() + 25000L;
        for (int i = 0; i < 40 && System.currentTimeMillis() < pollDeadline; i++) {
            Thread.sleep(500);
            JSONObject chk = request(BASE + "/api/car/getControlInfo", "POST",
                form(new JSONObject().put("token", tk).put("carId", cid)
                    .put("id", taskId).put("isNev", "0")));
            Object d = chk.opt("data");
            if (d instanceof JSONObject) {
                JSONObject dd = (JSONObject) d;
                String hs = dd.optString("handleStatus", "");
                lastStatus = hs;
                if ("Completed".equals(hs)) {
                    String desc = dd.optString("handleStatusDesc", "");
                    return new JSONObject().put("ok", true).put("msg", desc.isEmpty() ? "执行成功" : desc).put("desc", desc);
                }
                if ("Failed".equals(hs) || "Timeout".equals(hs)) {
                    String desc = dd.optString("handleStatusDesc", "");
                    throw new Exception(desc.isEmpty() ? ("Timeout".equals(hs) ? "车辆未响应" : "执行失败") : "执行失败：" + desc);
                }
            }
        }
        // 拍照类指令若一直 Initialized，说明车端没有真正执行；不能向 UI 报「已下发」，
        // 否则用户会误以为拍到了照片，且云端会保留这条未完成任务并拦截后续指令（code=999）。
        if (photoCmd && "Initialized".equals(lastStatus)) {
            return new JSONObject().put("ok", false).put("timeout", true)
                .put("msg", ("InCarPhoto".equals(cmd) ? "车内拍照" : "车外拍照")
                    + "已提交云端，但车辆 25 秒内未开始执行；请确认车辆已真实通电（仅远程启动不够）且摄像头就绪，稍等云端任务结束后重试")
                .put("taskId", taskId);
        }
        return new JSONObject().put("ok", true).put("timeout", true)
            .put("msg", "车辆未在 25 秒内响应（可能处于休眠或信号弱）").put("taskId", taskId);
    }

    /** 行驶记录（GET，必须带 startDate；按天汇总里程） */
    private JSONObject driving(JSONObject p) throws Exception {
        if (!ensureCarId(2, 5000L)) throw new Exception("车辆信息同步中，请稍候");
        String sd = p.optString("startDate", "");
        String ed = p.optString("endDate", sd);
        String q = "/app2/api/driving?carId=" + enc(carId()) + "&token=TOKEN&startDate=" + enc(sd) + "&endDate=" + enc(ed);
        JSONObject r = request(withToken(BASE + q), "GET", null);
        JSONArray arr = r.optJSONArray("data");
        // 兼容 data 为 JSON 字符串数组的返回形态
        Object dd = r.opt("data");
        if (arr == null && dd instanceof String && ((String) dd).trim().startsWith("[")) {
            try { arr = new JSONArray((String) dd); } catch (Exception ignore) { SxLog.quiet("ApiBridge", ignore); }
        }
        double km = 0; int cnt = 0;
        if (arr != null) {
            cnt = arr.length();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject t = arr.optJSONObject(i);
                if (t != null) km += t.optDouble("mileage", 0);
            }
        }
        JSONObject out = new JSONObject();
        out.put("code", r.opt("code"));
        out.put("msg", r.opt("msg"));
        out.put("count", cnt);
        out.put("km", Math.round(km * 10) / 10.0);
        out.put("trips", arr == null ? new JSONArray() : arr);
        return out;
    }

    /**
     * 车辆轨迹：行程列表 /appserver/api/cardata/historyTrack（实测可用）；
     * 传 id 时请求逐点轨迹 historyTrackDetail（部分车型返回 code 7 未开放，此时 points 为空由前端画起终点示意）。
     */
    private JSONObject trajectory(JSONObject p) throws Exception {
        if (!ensureCarId(2, 5000L)) throw new Exception("车辆信息同步中，请稍候");
        String tok = token(), cid = carId();
        String id = p.optString("id", "");
        if (!id.isEmpty()) {
            JSONObject d = request(BASE + "/appserver/api/cardata/historyTrackDetail", "POST",
                form(new JSONObject().put("token", tok).put("carId", cid)
                    .put("isNev", 2).put("mapType", "GCJ02").put("drivingHistoryId", id)));
            JSONObject out = new JSONObject();
            out.put("code", d.opt("code"));
            out.put("msg", d.optString("msg", ""));
            out.put("points", extractTrackPoints(d.opt("data")));
            return out;
        }
        JSONObject r = request(BASE + "/appserver/api/cardata/historyTrack", "POST",
            form(new JSONObject().put("token", tok).put("carId", cid)));
        JSONArray arr = r.optJSONArray("data");
        java.util.List<JSONObject> list = new java.util.ArrayList<>();
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject x = arr.optJSONObject(i);
                if (x == null) continue;
                String tid = x.optString("drivingHistoryId", "");
                if (tid.isEmpty()) continue;
                JSONObject o = new JSONObject();
                o.put("id", tid);
                o.put("startTime", x.optString("startTime", ""));
                o.put("endTime", x.optString("endTime", ""));
                putNum(o, "spend", numOrNull(x.opt("spendTime")));
                putNum(o, "km", numOrNull(x.opt("mileage")));
                putNum(o, "avg", numOrNull(x.opt("avrgSpeed")));
                putNum(o, "oil", numOrNull(x.opt("oil")));
                putNum(o, "score", numOrNull(x.opt("score")));
                o.put("startAddr", x.optString("startAddressName", ""));
                o.put("endAddr", x.optString("endAddressName", ""));
                o.put("startPoi", x.optString("startGpsPoi", ""));
                o.put("endPoi", x.optString("endGpsPoi", ""));
                o.put("tuid", x.optString("tuid", ""));
                putNum(o, "speedUp", numOrNull(x.opt("speedUp")));
                putNum(o, "speedDown", numOrNull(x.opt("speedDown")));
                putNum(o, "sharpTurn", numOrNull(x.opt("sharpTurn")));
                putNum(o, "overSpeed", numOrNull(x.opt("overSpeed")));
                putNum(o, "privacy", numOrNull(x.opt("isPrivacyDrvingHistory")));
                list.add(o);
            }
        }
        java.util.Collections.sort(list, (a, b) ->
            b.optString("startTime", "").compareTo(a.optString("startTime", "")));
        JSONArray outList = new JSONArray();
        for (JSONObject o : list) outList.put(o);
        JSONObject out = new JSONObject();
        out.put("code", r.opt("code"));
        out.put("msg", r.optString("msg", ""));
        out.put("total", list.size());
        out.put("list", outList);
        return out;
    }

    /** 从轨迹详情响应中尽力提取 [lng,lat] 点（兼容多种字段命名） */
    private static JSONArray extractTrackPoints(Object data) throws Exception {
        final java.util.List<double[]> pts = new java.util.ArrayList<>();
        final java.util.Set<String> seen = new java.util.HashSet<>();
        extractPointsWalk(data, 0, pts, seen);
        JSONArray out = new JSONArray();
        for (double[] pt : pts) {
            JSONArray a = new JSONArray(); a.put(pt[0]); a.put(pt[1]); out.put(a);
        }
        return out;
    }
    private static void addTrackPoint(double lng, double lat, java.util.List<double[]> pts, java.util.Set<String> seen) {
        if (Double.isNaN(lng) || Double.isNaN(lat) || Double.isInfinite(lng) || Double.isInfinite(lat)) return;
        if (Math.abs(lng) <= 90 && Math.abs(lat) > 90) { double t = lng; lng = lat; lat = t; }
        if (Math.abs(lng) > 180 || Math.abs(lat) > 90) return;
        if (Math.abs(lng) < 1 && Math.abs(lat) < 1) return;
        String k = String.format(java.util.Locale.US, "%.6f,%.6f", lng, lat);
        if (!seen.add(k)) return;
        pts.add(new double[]{lng, lat});
    }
    private static Double optDbl(JSONObject o, String... ks) {
        for (String k : ks) {
            if (o.has(k) && !o.isNull(k)) { Double d = numOrNull(o.opt(k)); if (d != null) return d; }
        }
        return null;
    }
    private static void extractPointsWalk(Object o, int depth, java.util.List<double[]> pts, java.util.Set<String> seen) {
        if (o == null || o == JSONObject.NULL || depth > 6) return;
        if (o instanceof String) {
            java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(-?\\d{1,3}\\.\\d{3,})\\s*[, ]\\s*(-?\\d{1,2}\\.\\d{3,})").matcher((String) o);
            while (m.find()) addTrackPoint(Double.parseDouble(m.group(1)), Double.parseDouble(m.group(2)), pts, seen);
            return;
        }
        if (o instanceof JSONArray) {
            JSONArray a = (JSONArray) o;
            if (a.length() >= 2 && !(a.opt(0) instanceof JSONObject) && !(a.opt(0) instanceof JSONArray)
                && !(a.opt(1) instanceof JSONObject) && !(a.opt(1) instanceof JSONArray)) {
                Double lng = numOrNull(a.opt(0)), lat = numOrNull(a.opt(1));
                if (lng != null && lat != null) { addTrackPoint(lng, lat, pts, seen); return; }
            }
            for (int i = 0; i < a.length(); i++) extractPointsWalk(a.opt(i), depth + 1, pts, seen);
            return;
        }
        if (o instanceof JSONObject) {
            JSONObject jo = (JSONObject) o;
            Double lng = optDbl(jo, "lng", "lon", "longitude", "gcjLng", "gcjLon", "bdLng", "bdLon", "wgsLng", "wgsLon", "x", "aLng");
            Double lat = optDbl(jo, "lat", "latitude", "gcjLat", "bdLat", "wgsLat", "y", "aLat");
            if (lng != null && lat != null) { addTrackPoint(lng, lat, pts, seen); return; }
            Iterator<String> it = jo.keys();
            while (it.hasNext()) {
                String k = it.next();
                if (k.matches("(?i).*(point|track|gps|path|locat|coord|route|line|list|data|pos).*")) {
                    extractPointsWalk(jo.opt(k), depth + 1, pts, seen);
                }
            }
        }
    }

    /** 远程拍照相册（车外 360 全景 + 车内拍照） */
    private JSONObject photos(JSONObject p) throws Exception {
        if (!ensureCarId(2, 5000L)) throw new Exception("车辆信息同步中，请稍候");
        int pi = p.optInt("pageIndex", 0), ps = p.optInt("pageSize", 40);
        String q = "/appserver/api/file/getMediaFilesByUserIdAndCarId?pageIndex=" + pi + "&pageSize=" + ps +
            "&carId=" + enc(carId()) + "&token=TOKEN";
        JSONObject r = request(withToken(BASE + q), "GET", null);
        Object data = r.opt("data");
        JSONArray list = new JSONArray();
        if (data instanceof JSONArray) list = (JSONArray) data;
        else if (data instanceof String) {
            try { list = new JSONArray((String) data); }
            catch (Exception ignore) { SxLog.quiet("ApiBridge", ignore); }
        }
        JSONObject out = new JSONObject();
        out.put("code", r.opt("code"));
        out.put("msg", r.opt("msg"));
        out.put("list", list);
        return out;
    }

    private static Double numOrNull(Object v) {
        if (v == null || v == JSONObject.NULL) return null;
        try { return Double.parseDouble(String.valueOf(v)); }
        catch (Exception e) { return null; }
    }

    /** 智能维保：微应用 micro.cn.com.uni.maintainNew 路由（字段见 web/API.md）
     *  GET m.iov.changan.com.cn/mt/uc/api/maintenance/next    → mileLeft/dayLeft/maintainMile/advices
     *  GET m.iov.changan.com.cn/mt/uc/api/maintenance/history → 维保记录（type=20 为下次计划，剔除）
     *  鉴权：X-VCS-User-Token + vcs-app-id=inCall + Language=zh_CN + Request-Id=UUID，GET 无 body
     */
    private JSONObject maintInfo(JSONObject p) throws Exception {
        if (token().isEmpty()) throw new Exception("请先登录");
        String cid = p.optString("carId", carId());
        if (cid.isEmpty() && !ensureCarId(2, 5000L)) throw new Exception("车辆信息同步中，请稍候");
        if (cid.isEmpty()) cid = carId();
        String tok = enc(token());
        String[][] h = new String[][]{
            {"X-VCS-User-Token", token()},
            {"vcs-app-id", "inCall"},
            {"Language", "zh_CN"},
            {"Accept", "application/json, text/plain, */*"},
            {"Request-Id", java.util.UUID.randomUUID().toString()}
        };
        String qNext = IOV + "/mt/uc/api/maintenance/next?carId=" + enc(cid) +
            "&appVersion=3.2.0&token=" + tok;
        String qHist = IOV + "/mt/uc/api/maintenance/history?currentPage=1&pageSize=50&carId=" +
            enc(cid) + "&token=" + tok;
        JSONObject nxt = request(qNext, "GET", null, h);
        JSONObject hist = request(qHist, "GET", null, h);
        JSONObject d = nxt.optJSONObject("data");
        if (d == null) d = new JSONObject();
        // 零部件健康建议
        JSONArray advices = new JSONArray();
        JSONArray rawAdv = d.optJSONArray("advices");
        if (rawAdv != null) {
            for (int i = 0; i < rawAdv.length(); i++) {
                JSONObject a = rawAdv.optJSONObject(i);
                if (a == null) continue;
                JSONObject o = new JSONObject();
                o.put("code", a.optString("maintenanceCode", ""));
                o.put("name", a.optString("maintenanceName", ""));
                o.put("advise", a.optString("advise", ""));
                o.put("emergency", a.optString("emergencyLevel", ""));
                o.put("mark", a.optString("markedWords", ""));
                putNum(o, "nextMileage", numOrNull(a.opt("nextMileage")));
                putNum(o, "nextTime", numOrNull(a.opt("nextTime")));
                putNum(o, "remainPct", numOrNull(a.opt("remainPercentage")));
                advices.put(o);
            }
        }
        // 维保记录：同 historyId 多项合并；type=20 为系统预测的下次计划，不列入历史
        LinkedHashMap<String, JSONObject> map = new LinkedHashMap<>();
        JSONObject hd = hist.optJSONObject("data");
        JSONArray list = hd == null ? null : hd.optJSONArray("list");
        if (list != null) {
            for (int i = 0; i < list.length(); i++) {
                JSONObject x = list.optJSONObject(i);
                if (x == null) continue;
                int type = (int) x.optDouble("type", -1);
                if (type == 20) continue;
                String rawTime = x.optString("maintainTime", "");
                String key = x.optString("historyId", "");
                if (key.isEmpty()) key = rawTime.isEmpty() ? String.valueOf(i) : rawTime;
                JSONObject m = map.get(key);
                if (m == null) {
                    m = new JSONObject();
                    m.put("time", rawTime.length() >= 10 ? rawTime.substring(0, 10) : rawTime);
                    putNum(m, "mile", numOrNull(x.opt("maintainMile")));
                    m.put("dealer", x.optString("dealerName", ""));
                    m.put("type", type);
                    m.put("items", new JSONArray());
                    map.put(key, m);
                }
                String item = x.optString("maintainItem", "");
                JSONArray items = m.optJSONArray("items");
                if (!item.isEmpty() && items != null && items.toString().indexOf("\"" + item + "\"") < 0) {
                    items.put(item);
                }
                if (m.optString("dealer", "").isEmpty() && !x.optString("dealerName", "").isEmpty()) {
                    m.put("dealer", x.optString("dealerName", ""));
                }
            }
        }
        // 按时间倒序
        java.util.List<JSONObject> recList = new java.util.ArrayList<>(map.values());
        java.util.Collections.sort(recList, (a, b) ->
            b.optString("time", "").compareTo(a.optString("time", "")));
        JSONArray records = new JSONArray();
        Double lastMile = null;
        for (JSONObject r : recList) {
            records.put(r);
            if (lastMile == null && r.optInt("type", -1) == 0) lastMile = numOrNull(r.opt("mile"));
        }
        if (lastMile == null && recList.size() > 0) lastMile = numOrNull(recList.get(0).opt("mile"));

        JSONObject out = new JSONObject();
        out.put("code", nxt.isNull("code") ? JSONObject.NULL : nxt.opt("code"));
        out.put("msg", nxt.optString("msg", ""));
        putNum(out, "totalMile", numOrNull(d.opt("totalMile")));
        putNum(out, "mileLeft", numOrNull(d.opt("mileLeft")));
        putNum(out, "dayLeft", numOrNull(d.opt("dayLeft")));
        putNum(out, "maintainMile", numOrNull(d.opt("maintainMile")));
        out.put("maintainTime", d.optString("maintainTime", ""));
        out.put("updateTime", d.optString("updateTime", ""));
        out.put("historyId", d.optString("historyId", ""));
        putNum(out, "lastMile", lastMile);
        out.put("advices", advices);
        out.put("records", records);
        return out;
    }

    private static void putNum(JSONObject o, String k, Double v) throws Exception {
        if (v == null) o.put(k, JSONObject.NULL); else o.put(k, v);
    }

    /** 车辆体检：仅取页面使用的 getCheckResult + getCheckList（2 个并发请求，替代原先 4 个） */
    private JSONObject carcheck(JSONObject p) throws Exception {
        if (token().isEmpty() || carId().isEmpty()) throw new Exception("请先登录并选择车辆");
        final String f = form(new JSONObject()
            .put("carId", p.optString("carId", carId()))
            .put("token", token()));
        final JSONObject[] holder = new JSONObject[2];
        java.util.concurrent.Future<?> t = SxTask.run("ApiBridge", new Runnable() {
            @Override public void run() {
                try { holder[1] = request(BASE + "/appserver/api/carcheck/getCheckList", "POST", f); }
                catch (Exception ignore) { SxLog.quiet("ApiBridge", ignore); }
            }
        });
        JSONObject result = request(BASE + "/appserver/api/carcheck/getCheckResult", "POST", f);
        try { t.get(26, java.util.concurrent.TimeUnit.SECONDS); } catch (Exception ignore) { SxLog.quiet("ApiBridge", ignore); }
        JSONObject list = holder[1] == null ? new JSONObject() : holder[1];
        JSONObject out = new JSONObject();
        out.put("code", result.opt("code"));
        out.put("msg", result.opt("msg"));
        Object rd = result.opt("data");
        out.put("result", rd == null ? JSONObject.NULL : rd);
        JSONArray la = new JSONArray();
        Object ld = list.opt("data");
        if (ld instanceof JSONArray) la = (JSONArray) ld;
        out.put("list", la);
        return out;
    }

    /** 切换当前车辆，并按 carId / VIN 同步昵称与 funCode 能力缓存。 */
    private JSONObject setCar(JSONObject p) throws Exception {
        String cid = p.optString("carId", carId());
        String targetVin = p.optString("vin", "").trim();
        if (targetVin.isEmpty()) targetVin = sp.getString("vin", "");
        String targetFc = "";
        String targetCfg = "";
        SharedPreferences.Editor ed = sp.edit().putString("carId", cid);
        // 切车后按 carId 从云端车辆列表缓存同步对应昵称 / VIN / funCode（每位用户不同）
        try {
            String cars = sp.getString("cars", "");
            if (!cars.isEmpty() && !cid.isEmpty()) {
                JSONArray arr = new JSONObject(cars).optJSONArray("data");
                if (arr != null) for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    String id = o.optString("carId", o.optString("id", ""));
                    if (cid.equals(id)) {
                        String nick = firstNonEmpty(o, "carName", "nickName", "nickname", "vehicleName");
                        if (!nick.isEmpty()) ed.putString("carName", nick);
                        // 切车同步该车 VIN / funCode（服务端按 VIN/配置码下发）
                        String v = o.optString("vin", "");
                        if (!v.isEmpty()) targetVin = v;
                        String f = funCodeOf(o);
                        if (!f.isEmpty()) targetFc = f;
                        String cf = cfgOf(o);
                        if (!cf.isEmpty()) targetCfg = cf;
                        break;
                    }
                }
            }
        } catch (Exception ignore) { SxLog.quiet("ApiBridge", ignore); }
        // 列表里没带 funCode 时，按“切换后的目标 VIN”取专属缓存（不能用旧车 VIN，否则会串配置）
        if (targetFc.isEmpty() && !targetVin.isEmpty()) {
            targetFc = sp.getString("funCode_" + targetVin, "");
        }
        if (!targetVin.isEmpty()) ed.putString("vin", targetVin);
        if (!targetFc.isEmpty()) ed.putString("funCode", targetFc);
        // 切车同步该车功能配置：优先本次列表里的，其次按目标 VIN 的专属缓存
        if (targetCfg.isEmpty() && !targetVin.isEmpty()) targetCfg = sp.getString("cfg_" + targetVin, "");
        if (!targetCfg.isEmpty()) {
            ed.putString("cfg", targetCfg);
            if (!targetVin.isEmpty()) ed.putString("cfg_" + targetVin, targetCfg);
        }
        ed.apply();
        // 切车即退出「无硬件预览」，否则会把上一台车的配置带到新车界面上
        sp.edit().remove("cfg_preview").apply();
        return new JSONObject().put("ok", true);
    }

    private JSONObject setPin(JSONObject p) throws Exception {
        sp.edit().putString("pinCode", p.optString("pin", "")).apply();
        return new JSONObject().put("ok", true);
    }
}




