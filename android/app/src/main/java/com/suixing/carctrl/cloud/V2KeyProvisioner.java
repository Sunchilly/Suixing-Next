package com.suixing.carctrl.ble.v2;

import com.suixing.carctrl.BuildConfig;
import com.suixing.carctrl.SxLog;
import com.suixing.carctrl.keytls.nativebridge.CyWallStrings;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.provider.Settings;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * V2 车钥匙云端下发（/app2/api/dk 系列）。
 *
 * 流程：
 *   1. 本机生成/复用 RSA-2048 密钥对（PKCS8 + X509）
 *   2. GET  /app2/api/v2/security/key        取服务端 RSA 公钥
 *   3. POST /app2/api/dk/key/register        登记本机公钥，拿 publicKeyId
 *   4. POST /app2/api/dk/key/query-key       查该车可用钥匙（找车主钥匙）
 *   5. POST /app2/api/dk/key/download        下载车主钥匙（服务端用本机公钥加密）
 *   6. 本机私钥解密 cardInfoEnc / dkeyEnc → V2KeyMaterial
 *
 * 所有请求：token + s=encode(addSign(params))。
 */
public final class V2KeyProvisioner {
    private static final String TAG = "V2Key";
    public static final String HOST = "https://m.iov.changan.com.cn";
    /** 服务端白名单内的应用标识：取自原生字符串表，源码不留字面量。 */
    public static String appId() {
        String v = CyWallStrings.str(44);
        return v == null ? "" : v;
    }
    private static final String PREF = "v2key";
    private static final String PREF_CAR = "carctrl";

    private final Context ctx;
    private final SharedPreferences sp;

    public V2KeyProvisioner(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        this.sp = this.ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    // ---------------------------------------------------------------- public

    /** 一步到位：注册公钥 → 查钥匙 → 下载 → 解密 → 落库。返回诊断 JSON。 */
    public JSONObject provision() {
        JSONObject out = new JSONObject();
        try {
            // 只复用账号登录时拿到的 token：申请钥匙不另起一次登录，也不去读钥匙通道的登录状态
            String token = carPrefs().getString("token", "");
            String tokenSrc = "account";
            String carId = carPrefs().getString("carId", "");
            String vin = carPrefs().getString("vin", "");
            SxLog.i(TAG, "设备标识=" + deviceId());
            SxLog.i(TAG, "tokenLen=" + token.length() + " kcLen=" + carPrefs().getString("kc_token", "").length());
            SxLog.i(TAG, "provision 开始 tokenSrc=" + tokenSrc
                    + " carId=" + (carId.isEmpty() ? "空" : "有")
                    + " vin=" + (vin.isEmpty() ? "空" : "有"));
            if (token.isEmpty()) throw new IllegalStateException("未登录，请先登录长安账号");
            if (carId.isEmpty()) carId = refreshCarId(token);
            if (carId.isEmpty()) throw new IllegalStateException("车辆信息同步中，请稍候重试");

            try {
                V2KeyMaterial mm = material(ctx);
                SxLog.i(TAG, "现有材料=" + (mm == null ? "无" : summarizeKey(mm).toString()));
            } catch (Throwable ig2) { SxLog.w(TAG, "材料读取失败", ig2); }            String userId = resolveUserId(token);
            out.put("userId", mask(userId));
            // userId 拿不到时不再直接中断：先按“不带 userId”提交，把服务端的真实报错（缺哪个参数）暴露出来
            if (userId.isEmpty()) SxLog.w(TAG, "userId 未取到，按不带 userId 继续试探服务端");

            KeyPair kp = keyPair();
            String publicB64 = Base64.getEncoder().encodeToString(kp.getPublic().getEncoded());
            String serverKeyB64 = getServerPublicKey(token);
            PublicKey serverKey = parsePublicKey(serverKeyB64);
            out.put("securityKey", "ok");

            // 钥匙协议类型：云端按车辆返回字符串（本车 tlv），但 download/query 只接受「私有钥匙 / 华为钥匙」
            // 两个取值，传 tlv 会被判 40006，所以这里只把云端值留档，实际按私有钥匙（1）走。
            String ptRaw = "1";
            try {
                org.json.JSONObject ptBody = new org.json.JSONObject();
                ptBody.put("carId", carId);
                JSONObject ptResp = jsonPostRaw("/app-apigw/vot-api-server/api/product/getProtocolTypeByCarId",
                        token, carId, ptBody);
                JSONObject ptd = ptResp.optJSONObject("data");
                String pv = ptd == null ? "" : ptd.optString("protocolType", "");
                if (!pv.isEmpty()) carPrefs().edit().putString("protocolTypeCloud", pv).apply();
                SxLog.i(TAG, "protocolType 云端=" + pv + " 实际用=" + ptRaw);
                out.put("protocolTypeCloud", pv);
            } catch (Throwable t) {
                SxLog.w(TAG, "protocolType 查询失败", t);
            }

            // 账号档案里通常带 userId（GET，且必须带 carId）
            if (userId.isEmpty()) {
                try {
                    JSONObject prof = http("GET", HOST + "/app2/api/user-profile/get-profile?carId="
                            + URLEncoder.encode(carId, "UTF-8") + "&token=" + URLEncoder.encode(token, "UTF-8"), null);
                    SxLog.i(TAG, "profile resp=" + trunc(prof.toString()));
                    userId = deepFindUserId(prof);
                    if (!userId.isEmpty()) {
                        carPrefs().edit().putString("userId", userId).apply();
                        out.put("userId", mask(userId));
                        SxLog.i(TAG, "userId resolved from profile");
                    }
                } catch (Throwable t) {
                    SxLog.w(TAG, "profile query failed", t);
                }
            }
            // 车辆列表兜底：POST 版本（GET 不被支持）
            if (userId.isEmpty()) {
                try {
                    JSONObject cars2 = http("POST", HOST + "/app2/api/user/cars?type=0&token="
                            + URLEncoder.encode(token, "UTF-8"), "");
                    SxLog.i(TAG, "cars(POST) keys=" + keySet(cars2));
                    userId = deepFindUserId(cars2);
                } catch (Throwable t) {
                    SxLog.w(TAG, "cars POST query failed", t);
                }
            }
            if (userId.isEmpty()) SxLog.w(TAG, "userId 仍为空：query-key 会返回空列表");


            // 云端支持哪些钥匙能力（是否允许点火 LAUNCH / ENGINE）：走加密信封（服务端要求 s 非空）
            try {
                TreeMap<String, Object> ff = params("deviceInfo", deviceInfoJson());
                if (!userId.isEmpty()) ff.put("userId", userId);
                ff.put("carId", carId);
                JSONObject feat = post("/app2/api/dk/key/query-supported-featured", token, serverKey, ff);
                SxLog.i(TAG, "supported-featured resp=" + trunc(feat.toString()));
            } catch (Throwable t) {
                SxLog.w(TAG, "supported-featured failed", t);
            }

            // 云端会话 ID（签发/激活钥匙前一般要先申请）
            try {
                String selfApp = ctx.getPackageName();
                outer:
                for (String appId : new String[]{appId(), selfApp}) {
                    for (int kt : new int[]{0, 1}) {
                        org.json.JSONObject body = new org.json.JSONObject();
                        body.put("carId", carId);
                        if (!userId.isEmpty()) body.put("userId", userId);
                        body.put("keyType", kt);
                        body.put("appId", appId);
                        body.put("deviceId", deviceId());
                        // 服务端按自己的字段清单校验（缺 phoneType 直接 40006），
                        // 因此不能照 SDK 方法签名精简，phoneType 必须带
                        body.put("phoneType", phoneType());
                        JSONObject sess = jsonPostRaw("/app2/api/dk/session/apply-for-session-id",
                                token, carId, body, appId);
                        SxLog.i(TAG, "session appId=" + appId + " keyType=" + kt
                                + " resp=" + trunc(sess.toString()));
                        adoptCloudVehicleId(sess);
                        if (ok(sess)) break outer;
                    }
                }
            } catch (Throwable t) {
                SxLog.w(TAG, "session failed", t);
            }


            String publicKeyId = sp.getString("publicKeyId", "");
            // 每次签发前重新登记本机公钥：缓存值可能来自另一份密钥对，服务端拿旧公钥验签就会一直「签名不正确」
            if (true) {
                TreeMap<String, Object> rf = params(
                        "appId", appId(),
                        "publicKey", publicB64,
                        "algorithm", "RSA",
                        "deviceId", deviceId());
                if (!userId.isEmpty()) rf.put("userId", userId);
                JSONObject reg = post("/app2/api/dk/key/register", token, serverKey, rf);
                SxLog.i(TAG, "register resp=" + trunc(reg.toString()));
                // 云端把 publicKeyId 直接放在 data 里（标量字符串），不是对象
                Object rd = reg.opt("data");
                if (rd instanceof JSONObject) {
                    publicKeyId = firstNonEmpty((JSONObject) rd, "publicKeyId", "id", "keyId");
                } else if (rd instanceof String || rd instanceof Number) {
                    String s = String.valueOf(rd).trim();
                    if (!s.isEmpty() && !"null".equals(s)) publicKeyId = s;
                }
                if (publicKeyId.isEmpty()) publicKeyId = firstNonEmpty(reg, "publicKeyId", "keyId");
                if (publicKeyId.isEmpty()) throw new IllegalStateException("注册公钥未返回 publicKeyId: " + reg);
                SxLog.i(TAG, "publicKeyId=" + publicKeyId);
                sp.edit().putString("publicKeyId", publicKeyId).apply();
            }
            out.put("publicKeyId", publicKeyId);

            JSONObject query = null;
            JSONArray keys = null;
            // 先按云端真值（tlv）试，再退回历史数字口径
            java.util.List<String> ptList = new java.util.ArrayList<>();
            ptList.add(ptRaw);
            if (!"1".equals(ptRaw)) ptList.add("1");
            if (!"2".equals(ptRaw) && !"1".equals(ptRaw)) ptList.add("2");
            int variant = 0;
            outerQ:
            for (String pt : ptList) {
                for (boolean withDev : new boolean[]{true, false}) {
                    TreeMap<String, Object> qf = params(
                            "appId", appId(),
                            "carId", carId,
                            "protocolType", pt);
                    if (withDev) qf.put("deviceId", deviceId());
                    if (!userId.isEmpty()) qf.put("userId", userId);
                    variant++;
                    SxLog.i(TAG, "query-key v=" + variant + " pt=" + pt + " withDev=" + withDev
                            + " keys=" + qf.keySet());
                    query = post("/app2/api/dk/key/query-key", token, serverKey, qf);
                    SxLog.i(TAG, "query-key(v=" + variant + ") resp=" + trunc(query.toString()));
                    keys = asArray(query);
                    if (keys != null && keys.length() > 0) break outerQ;
                }
            }
            if (query != null && !ok(query)) throw new IllegalStateException("查询钥匙失败: " + query);

            if (keys == null || keys.length() == 0) {
                // 本地没有密钥记录时，先让云端把该账号名下的钥匙同步下来再查一次
                try {
                    TreeMap<String, Object> syf = params("appId", appId(), "carId", carId);
                    if (!userId.isEmpty()) syf.put("userId", userId);
                    String syncMac = macWithColons();
                    JSONObject sync = syncMac.isEmpty()
                            ? post("/app2/api/dk/key/sync-key", token, serverKey, syf)
                            : postDkDownload("/app2/api/dk/key/sync-key", token, serverKey, syf, syncMac);
                    SxLog.i(TAG, "sync-key resp=" + trunc(sync.toString()));
                    for (int pt : new int[]{1, 2}) {
                        TreeMap<String, Object> qf = params(
                                "appId", appId(),
                                "carId", carId,
                                "deviceId", deviceId(),
                                "protocolType", String.valueOf(pt));
                        if (!userId.isEmpty()) qf.put("userId", userId);
                        query = post("/app2/api/dk/key/query-key", token, serverKey, qf);
                        SxLog.i(TAG, "query-key(after sync pt=" + pt + ") resp=" + trunc(query.toString()));
                        keys = asArray(query);
                        if (keys != null && keys.length() > 0) break;
                    }
                } catch (Throwable t) {
                    SxLog.w(TAG, "sync-key failed", t);
                }
            }
            out.put("keyCount", keys == null ? 0 : keys.length());
            JSONObject picked = pickOwnerKey(keys);
            if (picked == null) {
                // 云端还没有钥匙记录：先申请一个标准车钥匙实例（这条就是「直接让服务器签发一把新钥匙」），
                // 拿到记录再走 download；申请不成就退回按 publicKeyId 直下。
                try {
                    TreeMap<String, Object> af = params(
                            "appId", appId(),
                            "carId", carId,
                            "publicKeyId", publicKeyId,
                            "deviceId", deviceId(),
                            "protocolType", "1");
                    if (!userId.isEmpty()) af.put("userId", userId);
                    JSONObject add = post("/app2/api/dk/key/add-stdCarKey-instance", token, serverKey, af);
                    SxLog.i(TAG, "add-stdCarKey resp=" + trunc(add.toString()));
                    out.put("addStdKey", trunc(add.toString()));
                    if (ok(add)) {
                        JSONObject ad = dataOf(add);
                        String rid = firstNonEmpty(ad, "recordId", "keyId", "id", "instanceId");
                        JSONObject np = new JSONObject();
                        np.put("owner", true).put("protocolType", "1");
                        if (!rid.isEmpty()) np.put("recordId", rid);
                        picked = np;
                    }
                } catch (Throwable t) {
                    SxLog.w(TAG, "add-stdCarKey 失败", t);
                }
            }
            if (picked == null) {
                // 首次签发：云端还没有钥匙记录，直接用 publicKeyId 走车主下载签发
                picked = new JSONObject();
                picked.put("owner", true);
                picked.put("protocolType", ptRaw);
                SxLog.i(TAG, "云端无钥匙记录，按首次签发送发（publicKeyId 直下）");
            }
            out.put("picked", picked);

            // download 的 protocolType 用云端协议类型（本车 tlv）；钥匙记录里带值就照记录
            String pickPt = picked.optString("protocolType", "");
            String protocolType = (!pickPt.isEmpty() && !"0".equals(pickPt)) ? pickPt : ptRaw;
            String recordId = picked.optString("recordId", "");
            boolean owner = picked.optInt("cardType", 0) == 0 || recordId.isEmpty();
            // 优先账号 token，仅回退旧版 kc_token 兼容历史数据
            String kcTk = carPrefs().getString("kc_token", "");
            String dlTk = (token == null || token.isEmpty()) ? kcTk : token;
            String dlSrc = (dlTk.equals(token)) ? "acct" : "kc";
            // 外层只带 nonce 与 privateKeySign；mac 本就不是 download 的入参（它是响应产出），
            // 第一轮按无 mac 提交，被「mac 为空/错误」拒绝后再用本地已填的车机地址兜底一次。
            String dlMac0 = macWithColons();
            JSONObject dl = new JSONObject();
            int macReject = 0;
            for (int attempt = 0; attempt < 8; attempt++) {
                TreeMap<String, Object> df = params(
                        "carId", carId,
                        "publicKeyId", publicKeyId,
                        "protocolType", protocolType);
                if (!owner) df.put("recordId", recordId);
                if (!userId.isEmpty()) df.put("userId", userId);
                String macTry = attempt == 0 ? "" : dlMac0;
                dl = postDkDownload(owner ? "/app2/api/dk/key/download" : "/app2/api/dk/key/download-share-key",
                        dlTk, serverKey, df, macTry);
                SxLog.i(TAG, "download pt=" + protocolType + " src=" + dlSrc + " try=" + attempt
                        + " resp=" + trunc(dl.toString()));
                if (ok(dl)) break;
                String dmsg = String.valueOf(dl.opt("msg"));
                if (dmsg.contains("验签") || dmsg.contains("协议格式") || dmsg.contains("token为空")) break;
                // 40012 是服务端拿登记的车机标识比对后判「mac 不对或为空」；连试三次仍被拒就停，
                // 不再空转，直接把结论交回界面。
                if (dmsg.contains("mac")) {
                    if (++macReject >= 3) break;
                } else {
                    macReject = 0;
                    // 「下载中」表示服务端正在出材料：先 sync-key 推进一次，再等下一轮取。
                    try {
                        TreeMap<String, Object> sf = params(
                                "carId", carId,
                                "publicKeyId", publicKeyId,
                                "protocolType", protocolType);
                        if (!userId.isEmpty()) sf.put("userId", userId);
                        JSONObject sync = postDkDownload("/app2/api/dk/key/sync-key", dlTk, serverKey, sf, dlMac0);
                        SxLog.i(TAG, "sync(下载中) resp=" + trunc(sync.toString()));
                    } catch (Throwable ig3) { SxLog.w(TAG, "sync(下载中) 失败", ig3); }
                }
                if (attempt < 7) {
                    try { Thread.sleep(8000); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                }
            }
            if (!ok(dl)) {
                String msg = String.valueOf(dl.opt("msg"));
                if (msg.contains("mac")) {
                    throw new IllegalStateException("车机蓝牙标识与云端登记不一致：" + msg);
                }
                throw new IllegalStateException("下载钥匙失败: " + dl);
            }
            SxLog.i(TAG, "download resp keys=" + keySet(dl) + " dataKeys=" + keySet(dataOf(dl)));
            JSONObject d = dataOf(dl);
            out.put("download", summarize(d));

            String cardInfoEnc = firstNonEmpty(d, "cardInfoEnc", "cardInfo");
            String dkeyEnc = firstNonEmpty(d, "dkeyEnc", "dKeyEnc", "dKey");
            if (cardInfoEnc.isEmpty() || dkeyEnc.isEmpty()) throw new IllegalStateException("下载数据缺少 cardInfoEnc/dkeyEnc");

            byte[] cardPlain = rsaDecrypt(kp.getPrivate(), cardInfoEnc);
            byte[] dkeyPlain = rsaDecrypt(kp.getPrivate(), dkeyEnc);

            V2KeyMaterial m = new V2KeyMaterial();
            m.cardSeid = cardSeid();
            String[] card = pickCard(picked, cardPlain);
            m.cardId = card[0];
            m.cardInfo = card[1];
            m.dKey = pickDKey(dkeyPlain);
            m.bleMac = firstNonEmpty(d, "bleMac", "mac");
            m.keyId = firstNonEmpty(d, "keyId");
            if (m.keyId.isEmpty()) m.keyId = picked.optString("keyId", "");
            m.carId = carId;
            m.protocolType = "2".equals(protocolType) ? 2 : 1;
            m.updatedAt = System.currentTimeMillis();
            m.cardAtc = sp.getInt("cardAtc", 0);
            if (!m.isComplete()) {
                throw new IllegalStateException("钥匙材料解析不完整: cardId=" + m.cardId
                        + " cardInfo=" + (m.cardInfo == null ? 0 : m.cardInfo.length())
                        + " dKey=" + m.dKey);
            }
            save(m);
            if (!vin.isEmpty()) sp.edit().putString("vin", vin).apply();
            out.put("ok", true);
            out.put("key", summarizeKey(m));
            SxLog.i(TAG, "provision ok keyId=" + m.keyId + " cardId=" + m.cardId);
        } catch (Throwable t) {
            SxLog.e(TAG, "provision failed", t);
            try {
                out.put("ok", false);
                out.put("error", t.getClass().getSimpleName() + ": " + t.getMessage());
            } catch (Exception ignored) { SxLog.quiet("V2KeyProvisioner", ignored); }
        }
        return out;
    }

    /**
     * 申请端点矩阵探测：把官方清单里不依赖原生库的候选口逐个打一遍，
     * 每口只读不写（不落任何钥匙材料），结果交给界面落盘对照。
     */
    public static JSONObject probe(Context ctx) {
        return new V2KeyProvisioner(ctx).probeEndpoints();
    }

    private JSONObject probeEndpoints() {
        JSONObject res = new JSONObject();
        try {
            String token = carPrefs().getString("token", "");
            String kc = carPrefs().getString("kc_token", "");
            String carId = carPrefs().getString("carId", "");
            String vin = carPrefs().getString("vin", "");
            String userId = "";
            try { userId = resolveUserId(token); } catch (Throwable t) { SxLog.quiet(TAG, t); }
            res.put("ctx", "carId=" + !carId.isEmpty() + " vin=" + !vin.isEmpty()
                    + " userId=" + !userId.isEmpty() + " kc=" + !kc.isEmpty());
            String tk = token;
            p(res, "协议类型appgw", "/app-apigw/vot-api-server/api/product/getProtocolTypeByCarId",
                    tk, carId, "carId", carId);
            p(res, "鉴权票据appgw", "/app-apigw/vot-connect-auth-center/api/auth/getAuthTokenByUserId",
                    tk, carId, "userId", userId, "carId", carId);
            p(res, "后装绑定状态", "/app2/api/rear-bluetooth/get-bind-status",
                    tk, carId, "userId", userId, "carId", carId);
            p(res, "后装密钥", "/app2/api/rear-bluetooth/get-secret-key",
                    tk, carId, "carId", carId);
            p(res, "旧通道getSN", "/appService/btKey/getSN", tk, carId, "vin", vin, "carId", carId);
            p(res, "旧通道syncUser", "/appService/btKey/syncUser", tk, carId, "carId", carId, "userId", userId);
            p(res, "功能位注册", "/app-apigw/shserver/api/v2/sysaccount/featureId-register-vk",
                    tk, carId, "carId", carId);
            p(res, "标定协议类型", "/app2/api/dk/query-calibration/protocol-type",
                    tk, carId, "carId", carId);
            p(res, "蓝牙标定", "/app2/api/dk/bluetooth/queryCalibration",
                    tk, carId, "carId", carId, "seriesCode", carPrefs().getString("seriesCode", ""));
        } catch (Throwable t) {
            try { res.put("error", String.valueOf(t)); } catch (Throwable ignored) { SxLog.quiet(TAG, ignored); }
        }
        return res;
    }

    /** 单口探测：明文 JSON 提交，只把 code / msg 记下来，不改任何状态。 */
    private void p(JSONObject res, String name, String path, String token, String carId, String... kv) {
        try {
            org.json.JSONObject b = new org.json.JSONObject();
            for (int i = 0; i + 1 < kv.length; i += 2) {
                if (kv[i + 1] != null && !kv[i + 1].isEmpty()) b.put(kv[i], kv[i + 1]);
            }
            JSONObject r = jsonPostRaw(path, token, carId, b);
            res.put(name, "code=" + r.optInt("code", -999) + " msg=" + trunc(String.valueOf(r.opt("msg")))
                    + " " + trunc(r.toString()));
        } catch (Throwable t) {
            try {
                res.put(name, "ERR " + t.getClass().getSimpleName() + ":" + t.getMessage());
            } catch (Throwable ignored) { SxLog.quiet(TAG, ignored); }
        }
    }

    public void clear() {
        sp.edit().clear().apply();
    }

    private void save(V2KeyMaterial m) {
        saveMaterial(ctx, m);
        sp.edit().putInt("cardAtc", m.cardAtc).apply();
    }

    public static V2KeyMaterial material(Context ctx) {
        String raw = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString("material", "");
        return raw.isEmpty() ? null : V2KeyMaterial.fromJson(raw);
    }

    public static void saveMaterial(Context ctx, V2KeyMaterial m) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                .putString("material", m.toJson()).apply();
    }


    /** 12 位无分隔 hex 转 6 段冒号大写，供绑定车机地址用。 */
    private static String macWithColonsOf(String m12) {
        StringBuilder sb = new StringBuilder(17);
        for (int i = 0; i < 12; i += 2) {
            if (i > 0) sb.append(':');
            sb.append(m12.charAt(i)).append(m12.charAt(i + 1));
        }
        return sb.toString().toUpperCase(Locale.ROOT);
    }

    public static void bumpAtc(Context ctx, int atc) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putInt("cardAtc", atc).apply();
    }

    public static int atc(Context ctx) {
        return ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getInt("cardAtc", 0);
    }

    // ---------------------------------------------------------------- steps

    private String getServerPublicKey(String token) throws Exception {
        String url = HOST + "/app2/api/v2/security/key?token=" + URLEncoder.encode(token, "UTF-8");
        JSONObject r = http("GET", url, null);
        if (!ok(r)) throw new IllegalStateException("获取服务端公钥失败: " + r);
        Object d = r.opt("data");
        String key;
        if (d instanceof String) key = (String) d;
        else if (d instanceof JSONObject) key = firstNonEmpty((JSONObject) d, "publicKey", "key", "value");
        else key = "";
        key = key.replace("-----BEGIN PUBLIC KEY-----", "")
                 .replace("-----END PUBLIC KEY-----", "")
                 .replaceAll("\\s", "");
        if (key.isEmpty()) throw new IllegalStateException("服务端公钥为空: " + r);
        return key;
    }
    private JSONObject post(String path, String token, PublicKey serverKey, TreeMap<String, Object> raw) throws Exception {
        TreeMap<String, Object> params = new TreeMap<>(raw);
        params.put("nonce", V2Protocol.createNonce());
        String sign = V2Protocol.privateKeySign(params, keyPair().getPrivate());
        params.put("privateKeySign", sign);
        String s = V2Protocol.encodeEnvelope(params, serverKey);
        // 与表单提交规范一致：token 与 carId 走 URL query，body 只有加密信封 s
        String carId = carPrefs().getString("carId", "");
        StringBuilder u = new StringBuilder(HOST + path).append("?").append("&token=")
                .append(URLEncoder.encode(token, "UTF-8"));
        if (carId != null && !carId.isEmpty()) {
            u.append("&carId=").append(URLEncoder.encode(carId, "UTF-8"));
        }
        String body = "s=" + URLEncoder.encode(s, "UTF-8");
        JSONObject r = http("POST", u.toString(), body);
        int code = r.optInt("code", -1);
        if (code == 1 || code == -1000) {
            // 接口语义：1 与 -1000 表示服务端公钥已失效，清掉缓存公钥后重取并重发一次
            try {
                PublicKey fresh = parsePublicKey(getServerPublicKey(token));
                TreeMap<String, Object> again = new TreeMap<>(raw);
                again.put("nonce", V2Protocol.createNonce());
                again.put("privateKeySign", V2Protocol.privateKeySign(again, keyPair().getPrivate()));
                String s2 = V2Protocol.encodeEnvelope(again, fresh);
                r = http("POST", u.toString(), "s=" + URLEncoder.encode(s2, "UTF-8"));
                code = r.optInt("code", -1);
                SxLog.w(TAG, "服务端公钥失效，已重取重发 " + path + " code=" + code);
            } catch (Exception e) {
                SxLog.w(TAG, "公钥重试失败 " + path, e);
            }
        }
        if (code == 401 || r.optInt("status_code", 0) == 401) {
            throw new IllegalStateException("登录态失效，请重新登录");
        }
        return r;
    }

    /**
     * 下载/同步钥匙专用提交：外层表单除 token、s 之外还必须带 nonce、privateKeySign、mac。
     * 信封里也带 mac，但 mac 不进签名（进了会被判「验签失败」）。
     */
    private JSONObject postDkDownload(String path, String token, PublicKey serverKey,
                                      TreeMap<String, Object> raw, String mac) throws Exception {
        TreeMap<String, Object> params = new TreeMap<>(raw);
        String nonce = V2Protocol.createNonce();
        params.put("nonce", nonce);
        TreeMap<String, Object> forSign = new TreeMap<>();
        for (java.util.Map.Entry<String, Object> e : params.entrySet()) {
            if (!"mac".equals(e.getKey())) forSign.put(e.getKey(), e.getValue());
        }
        String sign = V2Protocol.privateKeySign(forSign, keyPair().getPrivate());
        params.put("privateKeySign", sign);
        // mac 不是必填：官方 download 入参只有 userId/carId/publicKeyId/protocolType，
        // 车机地址是响应产出。只有本地已知地址时才顺带带上，供服务端在缺记录时兜底比对。
        if (mac != null && !mac.isEmpty()) params.put("mac", mac);
        String plain = V2Protocol.gsonLikeJson(params);
        String s = V2Protocol.encodeEnvelope(params, serverKey);
        SxLog.i(TAG, "dk form path=" + path + " keys=" + params.keySet() + " plainLen=" + plain.length()
                + " mac=" + maskMac(mac) + " nonceLen=" + nonce.length()
                + " sLen=" + s.length() + " signLen=" + sign.length());
        String body = "token=" + URLEncoder.encode(token, "UTF-8")
                + "&s=" + URLEncoder.encode(s, "UTF-8")
                + "&nonce=" + URLEncoder.encode(nonce, "UTF-8")
                + "&privateKeySign=" + URLEncoder.encode(sign, "UTF-8");
        return http("POST", HOST + path, body);
    }

    /** 车机蓝牙地址规范成 6 段冒号小写（服务端按小写比对，大写会被判「mac 地址为空」）；未填写时返回空串。 */
    private String macWithColons() {
        String m = vehicleMac();
        if (m == null || m.length() != 12) return "";
        StringBuilder sb = new StringBuilder(17);
        for (int i = 0; i < 12; i += 2) {
            if (i > 0) sb.append(':');
            sb.append(m.charAt(i)).append(m.charAt(i + 1));
        }
        return sb.toString().toLowerCase(java.util.Locale.ROOT);
    }

    /**
     * 明文 JSON 提交：token 与 carId 走 URL query，body 为 application/json。
     * 会话申请这类接口不接受加密信封，必须走这条通道。
     */
    /**
     * 请求头。服务端按 appId/deviceId/Authorization 这组头做设备与通讯密钥校验，
     * 缺任一项会直接回「蓝牙设备通讯密钥不匹配」。token 为 null 时从车辆偏好里取。
     */
    private void addApiHeaders(HttpURLConnection c, String token) {
        addApiHeaders(c, token, appId());
    }

    private void addApiHeaders(HttpURLConnection c, String token, String appIdOverride) {
        String tk = token;
        if (tk == null || tk.isEmpty()) {
            try {
                tk = carPrefs().getString("token", "");
            } catch (Throwable ignore) {
                tk = "";
            }
        }
        try {
            c.setRequestProperty("appId", appIdOverride == null ? appId() : appIdOverride);
            c.setRequestProperty("vcs-app-id", "inCall");
            c.setRequestProperty("appVersion", "V3.3.0");
            c.setRequestProperty("language", "zh_CN");
            c.setRequestProperty("appType", "Android");
            c.setRequestProperty("deviceType", deviceTypeHeader());
            c.setRequestProperty("deviceId", deviceId());
            if (tk != null && !tk.isEmpty()) {
                c.setRequestProperty("Authorization", tk);
                // 官方取钥链路用这个头带账号令牌（URL 上的 token 只作兜底）
                c.setRequestProperty("x-vcs-user-token", tk);
            }
        } catch (Throwable t) {
            SxLog.w(TAG, "请求头写入失败", t);
        }
    }

    private JSONObject jsonPostRaw(String path, String token, String carId, org.json.JSONObject body) throws Exception {
        return jsonPostRaw(path, token, carId, body, null);
    }

    private JSONObject jsonPostRaw(String path, String token, String carId, org.json.JSONObject body,
                                   String appIdOverride) throws Exception {
        String url = HOST + path
                + "?token=" + java.net.URLEncoder.encode(token, "UTF-8")
                + "&carId=" + java.net.URLEncoder.encode(carId, "UTF-8");
        java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
        try {
            c.setRequestMethod("POST");
            c.setConnectTimeout(15000);
            c.setReadTimeout(20000);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            addApiHeaders(c, token, appIdOverride);
            byte[] raw = body.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            c.setFixedLengthStreamingMode(raw.length);
            try (java.io.OutputStream os = c.getOutputStream()) {
                os.write(raw);
            }
            int code = c.getResponseCode();
            java.io.InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            if (is != null) {
                byte[] buf = new byte[4096];
                int n;
                while ((n = is.read(buf)) > 0) bo.write(buf, 0, n);
                is.close();
            }
            String text = bo.toString("UTF-8");
            JSONObject out;
            try {
                out = new JSONObject(text);
            } catch (Exception e) {
                out = new JSONObject();
                out.put("code", code);
                out.put("raw", trunc(text));
            }
            if (code == 401) throw new IllegalStateException("登录态失效，请重新登录");
            return out;
        } finally {
            c.disconnect();
        }
    }

    // ---------------------------------------------------------------- keys

    private KeyPair cachedKp;

    private KeyPair keyPair() throws Exception {
        if (cachedKp != null) return cachedKp;
        String priv = sp.getString("priv", "");
        String pub = sp.getString("pub", "");
        if (!priv.isEmpty() && !pub.isEmpty()) {
            try {
                KeyFactory kf = KeyFactory.getInstance("RSA");
                PrivateKey p = kf.generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(priv)));
                PublicKey q = kf.generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(pub)));
                cachedKp = new KeyPair(q, p);
                return cachedKp;
            } catch (Exception e) {
                SxLog.w(TAG, "stored keypair broken, regenerating", e);
            }
        }
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(2048, new SecureRandom());
        KeyPair kp = g.generateKeyPair();
        sp.edit()
                .putString("priv", Base64.getEncoder().encodeToString(kp.getPrivate().getEncoded()))
                .putString("pub", Base64.getEncoder().encodeToString(kp.getPublic().getEncoded()))
                .remove("publicKeyId")
                .apply();
        cachedKp = kp;
        return kp;
    }

    private static PublicKey parsePublicKey(String b64) throws Exception {
        byte[] der = Base64.getDecoder().decode(b64);
        return KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(der));
    }

    private static byte[] rsaDecrypt(PrivateKey key, String b64) throws Exception {
        String s = b64.replaceAll("\\s", "");
        byte[] all;
        try {
            all = Base64.getDecoder().decode(s);
        } catch (Exception e) {
            // 少数环境返回 hex
            all = V2Crypto.hexToBytes(s);
        }
        Cipher c;
        try {
            c = Cipher.getInstance("RSA/None/PKCS1Padding");
        } catch (Exception e) {
            c = Cipher.getInstance("RSA/ECB/PKCS1Padding");
        }
        c.init(Cipher.DECRYPT_MODE, key);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int block = 256; // RSA-2048
        if (all.length <= block) {
            out.write(c.doFinal(all));
        } else {
            for (int off = 0; off < all.length; off += block) {
                out.write(c.doFinal(all, off, Math.min(block, all.length - off)));
            }
        }
        return out.toByteArray();
    }

    // ---------------------------------------------------------------- user

    /** 车辆列表补拉：POST 表单信封，data 兼容数组 / JSON 字符串，取首个 carId 落盘。 */
    private String refreshCarId(String token) {
        try {
            JSONObject r = http("POST", HOST + "/app2/api/user/cars?type=0&token="
                    + URLEncoder.encode(token, "UTF-8"), "");
            Object d = r.opt("data");
            if (d instanceof String) {
                try { d = new JSONArray((String) d); }
                catch (Exception e) { SxLog.quiet(TAG, e); }
            }
            JSONArray arr = d instanceof JSONArray ? (JSONArray) d
                    : (d instanceof JSONObject ? ((JSONObject) d).optJSONArray("list") : null);
            if (arr != null && arr.length() > 0) {
                JSONObject first = arr.optJSONObject(0);
                String id = first == null ? "" : firstNonEmpty(first, "carId", "id");
                if (!id.isEmpty()) {
                    carPrefs().edit().putString("carId", id).apply();
                    SxLog.i(TAG, "车辆列表补拉已写入 carId");
                    return id;
                }
            }
        } catch (Exception e) { SxLog.w(TAG, "车辆列表补拉失败", e); }
        return "";
    }

    /** userId 优先取本地缓存；否则从车辆列表接口抓取（大小写/嵌套位置自适应）。 */
    private String resolveUserId(String token) {
        String uid = carPrefs().getString("userId", "");
        if (!uid.isEmpty()) return uid;
        try {
            JSONObject cars = http("POST", HOST + "/app2/api/user/cars?type=0&token="
                    + URLEncoder.encode(token, "UTF-8"), "");
            SxLog.i(TAG, "cars code=" + cars.opt("code") + " status=" + cars.opt("status_code")
                    + " topKeys=" + keySet(cars));
            Object d = cars.opt("data");
            if (d instanceof JSONArray) {
                JSONArray arr = (JSONArray) d;
                SxLog.i(TAG, "cars data size=" + arr.length());
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    SxLog.i(TAG, "cars[" + i + "] keys=" + keySet(o));
                    String u = deepFindUserId(o);
                    if (!u.isEmpty()) {
                        carPrefs().edit().putString("userId", u).apply();
                        SxLog.i(TAG, "userId resolved from cars[" + i + "]");
                        return u;
                    }
                }
            } else if (d instanceof JSONObject) {
                SxLog.i(TAG, "cars data keys=" + keySet((JSONObject) d));
                String u = deepFindUserId((JSONObject) d);
                if (!u.isEmpty()) {
                    carPrefs().edit().putString("userId", u).apply();
                    SxLog.i(TAG, "userId resolved from cars.data");
                    return u;
                }
            } else {
                SxLog.i(TAG, "cars data=" + (d == null ? "null" : d.getClass().getSimpleName()));
            }
            String u = deepFindUserId(cars);
            if (!u.isEmpty()) {
                carPrefs().edit().putString("userId", u).apply();
                SxLog.i(TAG, "userId resolved from cars root");
                return u;
            }
        } catch (Exception e) {
            SxLog.w(TAG, "resolve userId failed", e);
        }
        return "";
    }

    private String phoneType() {
        return (Build.MANUFACTURER + "," + Build.MODEL).toUpperCase(java.util.Locale.ROOT);
    }

    /** 请求头的设备型号位：服务端只接受厂商名原样，不做大写、不带机型。 */
    private String deviceTypeHeader() {
        String mf = Build.MANUFACTURER;
        return mf == null ? "" : mf;
    }

    /** 本应用版本名（作为 clientVersion 提交） */
    private String appVersion() {
        try {
            String v = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).versionName;
            return v == null ? "" : v;
        } catch (Throwable t) {
            return "";
        }
    }

    /** 设备信息：按 DeviceInfo 字段名组装，服务端只校验关键项 */
    private String deviceInfoJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("terminal", phoneType());
            o.put("romVersion", Build.DISPLAY == null ? ("Android " + Build.VERSION.RELEASE) : Build.DISPLAY);
            o.put("clientVersion", appVersion());
            o.put("walletManufacturer", "CHANGAN");
        } catch (Exception ignored) { SxLog.quiet("V2KeyProvisioner", ignored); }
        return o.toString();
    }

    /** 日志用：截断超长响应，避免把大段密文刷进 logcat */
    private static String trunc(String s) {
        if (s == null) return "null";
        return s.length() <= 600 ? s : s.substring(0, 600) + "…(" + s.length() + ")";
    }

    private static String keySet(JSONObject o) {        if (o == null) return "[]";
        StringBuilder sb = new StringBuilder("[");
        Iterator<String> it = o.keys();
        while (it.hasNext()) {
            sb.append(it.next()).append(',');
        }
        return sb.append(']').toString();
    }

    /** 递归找形如 userId / user_id / ownerId 的字段（跳过签名与公钥类字段）。 */
    private static String deepFindUserId(Object node) {
        if (node instanceof JSONObject) {
            JSONObject o = (JSONObject) node;
            Iterator<String> it = o.keys();
            while (it.hasNext()) {
                String k = it.next();
                String lk = k.toLowerCase().replace("_", "");
                if ((lk.equals("userid") || lk.equals("ownerid") || lk.equals("memberid")
                        || lk.equals("accountid") || lk.equals("uid"))) {
                    String v = o.optString(k, "");
                    if (!v.isEmpty() && !"null".equals(v) && !"0".equals(v)) return v;
                }
            }
            it = o.keys();
            while (it.hasNext()) {
                String v = deepFindUserId(o.opt(it.next()));
                if (!v.isEmpty()) return v;
            }
        } else if (node instanceof JSONArray) {
            JSONArray a = (JSONArray) node;
            for (int i = 0; i < a.length(); i++) {
                String v = deepFindUserId(a.opt(i));
                if (!v.isEmpty()) return v;
            }
        }
        return "";
    }

    // ---------------------------------------------------------------- parse key

    private static int protocolTypeOf(JSONObject k) {
        // 服务端仅受理私有钥匙与钱包钥匙两种协议标识，缺省按私有钥匙处理
        return 1;
    }

    /**
     * 选车主钥匙。不按协议标识做白名单过滤——服务端返回什么就用什么，
     * 过滤会导致真实记录被整条跳过，最终误报「没有可用车主钥匙」。
     */
    private static JSONObject pickOwnerKey(JSONArray keys) {
        if (keys == null) return null;
        JSONObject fallback = null;
        for (int i = 0; i < keys.length(); i++) {
            JSONObject k = keys.optJSONObject(i);
            if (k == null) continue;
            int protocol = k.optInt("protocolType", protocolTypeOf(k));
            int cardType = k.optInt("cardType", -1);
            SxLog.i(TAG, "钥匙记录[" + i + "] protocolType=" + protocol + " cardType=" + cardType
                    + " recordId=" + k.optString("recordId", ""));
            if (cardType == 0) return k; // 车主钥匙
            if (fallback == null) fallback = k;
        }
        return fallback;
    }

    /** 返回 [cardId, cardInfo]，两者都来自 cardInfoEnc 解密结果（cardId 缺失时回退云端字段）。 */
    private static String[] pickCard(JSONObject picked, byte[] plain) {
        String text = new String(plain, StandardCharsets.UTF_8).trim();
        String id = "", info = "";
        try {
            JSONObject o = new JSONObject(text);
            id = firstNonEmpty(o, "cardID", "cardId", "id");
            info = firstNonEmpty(o, "value", "cardInfo", "cardInfoValue");
        } catch (Exception ignored) { SxLog.quiet("V2KeyProvisioner", ignored); }
        if (info.isEmpty()) {
            for (String sep : new String[]{":", "|", ",", ";"}) {
                int i = text.indexOf(sep);
                if (i > 0 && i < text.length() - 1) {
                    String left = text.substring(0, i).trim();
                    String right = text.substring(i + 1).trim();
                    if (isHex(right)) {
                        if (id.isEmpty() && isHex(left)) id = left;
                        info = right;
                        break;
                    }
                }
            }
        }
        if (info.isEmpty() && isHex(text)) info = text;
        if (id.isEmpty()) id = firstNonEmpty(picked, "cardId", "cardID");
        if (info.isEmpty()) info = V2Crypto.bytesToHex(plain, false);
        return new String[]{normalizeHex(id), normalizeHex(info)};
    }
    private static String pickDKey(byte[] plain) {
        String text = new String(plain, StandardCharsets.UTF_8).trim();
        if (isHex(text) && text.length() >= 32) return text.substring(0, 32).toLowerCase();
        try {
            JSONObject o = new JSONObject(text);
            String v = firstNonEmpty(o, "dKey", "dkey", "value");
            if (isHex(v)) return normalizeHex(v);
        } catch (Exception ignored) { SxLog.quiet("V2KeyProvisioner", ignored); }
        if (plain.length >= 16) {
            byte[] k = new byte[16];
            System.arraycopy(plain, 0, k, 0, 16);
            return V2Crypto.bytesToHex(k, false);
        }
        return "";
    }
    private JSONObject http(String method, String url, String form) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(15000);
        c.setReadTimeout(20000);
        c.setRequestProperty("User-Agent", "okhttp/4.12.0");
        c.setRequestProperty("Accept", "application/json");
        addApiHeaders(c, null);
        if (form != null) {
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            byte[] b = form.getBytes(StandardCharsets.UTF_8);
            c.setRequestProperty("Content-Length", String.valueOf(b.length));
            OutputStream os = c.getOutputStream();
            os.write(b);
            os.flush();
            os.close();
        }
        int code = c.getResponseCode();
        String encHeader = c.getHeaderField("X-Content-Encrypted");
        InputStream in = code >= 200 && code < 400 ? c.getInputStream() : c.getErrorStream();
        String data = "";
        if (in != null) {
            BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
            br.close();
            data = sb.toString();
        }
        c.disconnect();
        try {
            JSONObject o = new JSONObject(data);
            if (encHeader != null) {
                o.put("_enc", encHeader);
                applyEnvelopeDecode(o, encHeader);
            }
            return o;
        } catch (Exception e) {
            JSONObject o = new JSONObject().put("raw", data).put("http", code);
            if (encHeader != null) {
                o.put("_enc", encHeader);
                applyEnvelopeDecode(o, encHeader);
            }
            return o;
        }
    }

    /**
     * 云端对个别响应做了内容加密：响应头给出密钥，正文 data.cipherText 是密文，
     * 解密后的明文再回填到 data 里。不解这一层，成功响应会被当成空数据丢掉。
     * 解密实现本身在受保护模块内，这里按 AES 常见组合逐个试，能解析成 JSON 才算解对。
     */
    private static void applyEnvelopeDecode(JSONObject o, String header) {
        try {
            JSONObject d = o.optJSONObject("data");
            String ct = d == null ? "" : d.optString("cipherText", "");
            if (ct.isEmpty()) return;
            String plain = tryDecodeCipher(header, ct);
            if (plain == null) {
                o.put("_encFail", true);
                SxLog.w(TAG, "响应为密文但未解出明文 ct=" + ct.length() + " key=" + header.length());
                return;
            }
            o.put("_encOk", true);
            String t = plain.trim();
            if (t.startsWith("{")) o.put("data", new JSONObject(t));
            else if (t.startsWith("[")) o.put("data", new JSONArray(t));
            else o.put("data", t);
        } catch (Exception e) {
            SxLog.quiet(TAG, e);
        }
    }

    private static String tryDecodeCipher(String header, String cipherText) {
        byte[] ct = b64(cipherText);
        if (ct == null || ct.length == 0) return null;
        java.util.List<byte[]> keys = new java.util.ArrayList<>();
        byte[] hb = b64(header);
        if (hb != null) {
            keys.add(hb);
            if (hb.length > 16) keys.add(Arrays.copyOfRange(hb, 0, 16));
        }
        byte[] hu = header.getBytes(StandardCharsets.UTF_8);
        keys.add(hu);
        if (hu.length > 16) keys.add(Arrays.copyOfRange(hu, 0, 16));
        try {
            keys.add(MessageDigest.getInstance("MD5").digest(hu));
        } catch (Exception e) {
            SxLog.quiet(TAG, e);
        }
        byte[] zero = new byte[16];
        for (byte[] k : keys) {
            if (k == null || (k.length != 16 && k.length != 24 && k.length != 32)) continue;
            String p = aesTry("AES/ECB/PKCS5Padding", k, null, ct);
            if (p != null) return p;
            byte[] ivK = Arrays.copyOf(k, 16);
            for (String m : new String[]{"AES/CBC/PKCS5Padding", "AES/CBC/NoPadding"}) {
                p = aesTry(m, k, zero, ct);
                if (p != null) return p;
                p = aesTry(m, k, ivK, ct);
                if (p != null) return p;
            }
        }
        return null;
    }

    private static String aesTry(String mode, byte[] key, byte[] iv, byte[] data) {
        try {
            Cipher c = Cipher.getInstance(mode);
            SecretKeySpec ks = new SecretKeySpec(key, "AES");
            if (iv == null) c.init(Cipher.DECRYPT_MODE, ks);
            else c.init(Cipher.DECRYPT_MODE, ks, new IvParameterSpec(iv));
            byte[] out = c.doFinal(data);
            if (out == null || out.length == 0) return null;
            String s = new String(out, StandardCharsets.UTF_8).trim();
            if (s.isEmpty()) return null;
            char c0 = s.charAt(0);
            if (c0 == '{') {
                new JSONObject(s);
                return s;
            }
            if (c0 == '[') {
                new JSONArray(s);
                return s;
            }
        } catch (Exception e) {
            SxLog.quiet(TAG, e);
        }
        return null;
    }

    private static byte[] b64(String s) {
        if (s == null || s.isEmpty()) return null;
        try {
            return Base64.getDecoder().decode(s);
        } catch (Exception e) {
            try {
                return Base64.getMimeDecoder().decode(s);
            } catch (Exception ignored) {
                SxLog.quiet(TAG, ignored);
                return null;
            }
        }
    }

    private static boolean ok(JSONObject r) {
        if (r == null) return false;
        if (r.optBoolean("success", false)) return true;
        if (r.has("code") && r.optInt("code", -1) == 0) return true;
        if (r.has("status_code") && "0".equals(r.optString("status_code"))) return true;
        return false;
    }

    private static JSONObject dataOf(JSONObject r) {
        Object d = r == null ? null : r.opt("data");
        if (d instanceof JSONObject) return (JSONObject) d;
        if (d instanceof String) {
            try { return new JSONObject((String) d); } catch (Exception ignored) { SxLog.quiet("V2KeyProvisioner", ignored); }
        }
        return new JSONObject();
    }

    private static JSONArray asArray(JSONObject r) {
        if (r == null) return null;
        Object d = r.opt("data");
        if (d instanceof String) {
            String s = ((String) d).trim();
            if (s.startsWith("[")) {
                try { return new JSONArray(s); } catch (Exception ignored) { SxLog.quiet("V2KeyProvisioner", ignored); }
            } else if (s.startsWith("{")) {
                try { d = new JSONObject(s); } catch (Exception ignored) { SxLog.quiet("V2KeyProvisioner", ignored); }
            }
        }
        if (d instanceof JSONArray) return (JSONArray) d;
        JSONObject o = d instanceof JSONObject ? (JSONObject) d : r;
        JSONArray a = o.optJSONArray("list");
        if (a != null) return a;
        a = o.optJSONArray("keys");
        if (a != null) return a;
        a = o.optJSONArray("records");
        return a;
    }

    private static TreeMap<String, Object> params(String... kv) {
        TreeMap<String, Object> m = new TreeMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }

    /**
     * 云端设备标识。按设备标识同源规则生成：md5hex(android_id)，服务端按该值索引本机钥匙记录。
     * 调试期可用注入值做同源对照；未注入时按本机 ANDROID_ID 现算。
     */
    private String deviceId() {
        String ov = BuildConfig.DEVICE_ID_OVERRIDE;
        if (ov != null) {
            ov = ov.trim().toLowerCase(Locale.ROOT);
            if (ov.matches("[0-9a-f]{32}")) {
                SxLog.i(TAG, "deviceId=注入值");
                return ov;
            }
        }
        return cardSeid();
    }

    /**
     * 卡内 SE 标识（GPD 的 5A 字段）。与云端设备标识解耦：
     * 云端标识被注入时，这里仍按本机 ANDROID_ID 现算，避免把已通过的认证带偏。
     */
    private String cardSeid() {
        // 必须以本机 ANDROID_ID 现算：早期若读不到就退化成随机 UUID 并落了缓存，
        // 服务端会认定成另一台设备，导致车机蓝牙标识（mac）对不上、下载恒报「mac 地址为空」。
        String raw = null;
        try {
            raw = Settings.Secure.getString(ctx.getContentResolver(), Settings.Secure.ANDROID_ID);
        } catch (Throwable t) {
            SxLog.w(TAG, "读取 android_id 失败", t);
        }
        String id;
        if (raw == null || raw.isEmpty() || "null".equalsIgnoreCase(raw)) {
            id = sp.getString("deviceId", "");
            if (id.length() != 32) id = md5Hex(UUID.randomUUID().toString());
        } else {
            id = md5Hex(raw);
        }
        sp.edit().putString("deviceId", id).putBoolean("deviceIdSeeded", true).apply();
        SxLog.i(TAG, "cardSeid=" + id.substring(0, Math.min(4, id.length())) + "… len=" + id.length());
        return id;
    }

    /** MD5 摘要转 32 位小写 hex，与既有实现的字节转 hex 输出格式一致。 */
    private static String md5Hex(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) sb.append(String.format(Locale.US, "%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return UUID.randomUUID().toString().replace("-", "");
        }
    }

    /** 已绑定车机的蓝牙标识（大写，无分隔符；为空则跳过相关变体）。 */
    private String vehicleMac() {
        try {
            SharedPreferences sp = ctx.getSharedPreferences("dk_vkey", Context.MODE_PRIVATE);
            String m = sp.getString("vehicle_mac", "");
            if (m == null) return "";
            m = m.trim().toUpperCase(java.util.Locale.ROOT).replace(":", "").replace("-", "");
            return m.length() == 12 ? m : "";
        } catch (Throwable t) {
            return "";
        }
    }

    /**
     * 云端下发的车机标识落到本地，作为后续连接与绑定的依据。
     * 只接受 12 位十六进制（蓝牙地址形态），其余形态一律不落库，避免把会话号写成车机地址。
     */
    private void adoptCloudVehicleId(JSONObject sess) {
        try {
            if (sess == null) return;
            String v = "";
            JSONObject d = sess.optJSONObject("data");
            if (d != null) {
                v = firstNonEmpty(d, "vehicleId", "blueId", "mac", "bleMac", "deviceMac", "vehicleMac");
                if (v.isEmpty()) {
                    Object o = d.opt("data");
                    if (o instanceof JSONObject) {
                        v = firstNonEmpty((JSONObject) o, "vehicleId", "blueId", "mac", "bleMac");
                    }
                }
            }
            if (v.isEmpty()) v = firstNonEmpty(sess, "vehicleId", "blueId", "mac", "bleMac");
            if (v.isEmpty()) return;
            String norm = v.trim().toUpperCase(java.util.Locale.ROOT)
                    .replace(":", "").replace("-", "").replace(" ", "");
            if (norm.length() != 12 || !isHex(norm)) {
                SxLog.i(TAG, "云端车机标识非地址形态，忽略 len=" + norm.length());
                return;
            }
            SharedPreferences sp = ctx.getSharedPreferences("dk_vkey", Context.MODE_PRIVATE);
            String old = sp.getString("vehicle_mac", "");
            if (norm.equalsIgnoreCase(old == null ? "" : old)) {
                SxLog.i(TAG, "云端车机标识与本地一致 " + maskMac(norm));
                return;
            }
            sp.edit().putString("vehicle_mac", norm).apply();
            SxLog.i(TAG, "云端车机标识已落库 " + maskMac(norm) + " 原=" + maskMac(old));
        } catch (Throwable t) {
            SxLog.w(TAG, "adoptCloudVehicleId failed", t);
        }
    }

    private static String maskMac(String mac) {
        if (mac == null) return "-";
        String s = mac.replace(":", "").replace("-", "");
        if (s.length() != 12) return "-";
        return s.substring(0, 6) + "****" + s.substring(10);
    }

    private SharedPreferences carPrefs() {
        return ctx.getSharedPreferences(PREF_CAR, Context.MODE_PRIVATE);
    }

    private static String firstNonEmpty(JSONObject o, String... keys) {
        if (o == null) return "";
        for (String k : keys) {
            String v = o.optString(k, "");
            if (!v.isEmpty() && !"null".equals(v)) return v;
        }
        return "";
    }

    private static String normalizeHex(String s) {
        return s.replaceAll("[^0-9a-fA-F]", "").toLowerCase();
    }

    private static boolean isHex(String s) {
        if (s == null || s.isEmpty()) return false;
        String t = s.trim();
        return t.matches("[0-9a-fA-F]+") && (t.length() % 2 == 0);
    }

    private static String mask(String s) {
        if (s == null || s.length() <= 4) return "****";
        return s.substring(0, 2) + "****" + s.substring(s.length() - 2);
    }

    private static JSONObject summarize(JSONObject d) {
        JSONObject o = new JSONObject();
        try {
            o.put("keyId", d.optString("keyId", ""));
            o.put("protocolType", d.optInt("protocolType", 0));
            o.put("cardInfoEncLen", d.optString("cardInfoEnc", "").length());
            o.put("dkeyEncLen", d.optString("dkeyEnc", "").length());
            o.put("bleMac", d.optString("bleMac", ""));
        } catch (Exception ignored) { SxLog.quiet("V2KeyProvisioner", ignored); }
        return o;
    }

    private static JSONObject summarizeKey(V2KeyMaterial m) {
        JSONObject o = new JSONObject();
        try {
            o.put("cardSeidLen", m.cardSeid.length());
            o.put("cardId", m.cardId);
            o.put("cardInfoLen", m.cardInfo.length());
            o.put("dKeyLen", m.dKey.length());
            o.put("bleMac", m.bleMac == null ? "" : m.bleMac);
            o.put("protocolType", m.protocolType);
        } catch (Exception ignored) { SxLog.quiet("V2KeyProvisioner", ignored); }
        return o;
    }
}
