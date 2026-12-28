package com.changan.carctrl;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.spec.MGF1ParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import javax.crypto.Cipher;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;

/**
 * 网络层基元：编码、表单拼装、请求头合并、响应判定、响应节点归一、RSA-OAEP 加密、数值兜底。
 * 全是无状态静态方法，不碰 Context / SharedPreferences，可单独跑 JVM 单测。
 * 真正发请求的仍是 {@link Http}；ApiBridge 只在业务方法里调用本类。
 */
public final class ApiNet {

    private ApiNet() {}

    /** 公共请求头（与原实现逐字一致：服务端按 vcs-app-id / response-form 分流） */
    static final String[] HEAD_KEYS = {
        "Accept", "vcs-app-id", "X-Requested-With", "response-form", "User-Agent"
    };
    static final String[] HEAD_VALS = {
        "application/json, text/plain, */*", "inCall", "cn.com.changan." + "cvim", "json", "okhttp/4.12.0"
    };

    public static String enc(String s) throws Exception {
        return URLEncoder.encode(s == null ? "" : s, "UTF-8");
    }

    /** JSONObject → application/x-www-form-urlencoded（null / NULL 跳过，键值都做 URL 编码） */
    public static String form(JSONObject o) throws Exception {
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

    public static String[][] headersWith(String[][] extra) {
        int base = HEAD_KEYS.length;
        int n = base + (extra == null ? 0 : extra.length);
        String[][] all = new String[n][];
        for (int i = 0; i < base; i++) all[i] = new String[]{HEAD_KEYS[i], HEAD_VALS[i]};
        if (extra != null) System.arraycopy(extra, 0, all, base, extra.length);
        return all;
    }

    public static String header(Map<String, List<String>> headers, String name) {
        if (headers == null) return "";
        for (Map.Entry<String, List<String>> e : headers.entrySet()) {
            if (name.equalsIgnoreCase(e.getKey()) && e.getValue() != null && !e.getValue().isEmpty()) {
                String v = e.getValue().get(0);
                return v == null ? "" : v.trim();
            }
        }
        return "";
    }

    /** 统一响应成功判定：兼容 {code:0} 与 {success:true}（按接口契约两者任一即可表示成功）。 */
    public static boolean okResp(JSONObject r) {
        if (r == null) return false;
        return r.optInt("code", -1) == 0 || r.optBoolean("success", false);
    }

    /** 把响应 data 归一成车辆数组：兼容 JSONArray、数组字符串、对象及对象字符串。 */
    public static JSONArray dataArray(Object d, int depth) {
        if (depth <= 0 || d == null || d == JSONObject.NULL) return null;
        if (d instanceof JSONArray) return (JSONArray) d;
        if (d instanceof String) {
            String s = ((String) d).trim();
            if (s.startsWith("[")) {
                try { return new JSONArray(s); }
                catch (Exception e) { SxLog.quiet("ApiNet", e); return null; }
            }
            if (!s.startsWith("{")) return null;
            try { d = new JSONObject(s); }
            catch (Exception e) { SxLog.quiet("ApiNet", e); return null; }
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

    public static boolean emptyNode(Object node) {
        if (node == null || node == JSONObject.NULL) return true;
        if (node instanceof String) return ((String) node).trim().isEmpty();
        if (node instanceof JSONObject) return ((JSONObject) node).length() == 0;
        if (node instanceof JSONArray) return ((JSONArray) node).length() == 0;
        return false;
    }

    /** 车况节点归一：data 可能是字符串；加密响应的 cipherText 不能当车况字段回填。 */
    public static JSONObject carNode(Object node) {
        if (node instanceof JSONObject) {
            JSONObject o = (JSONObject) node;
            if (o.has("cipherText") && o.length() <= 3) return new JSONObject();
            return o;
        }
        if (node instanceof String) {
            String s = ((String) node).trim();
            if (s.startsWith("{")) {
                try { return new JSONObject(s); }
                catch (Exception e) { SxLog.quiet("ApiNet", e); }
            }
        }
        return new JSONObject();
    }

    // ---------- RSA-OAEP(SHA-256, MGF1-SHA256) ----------
    public static String encryptText(String plain, String publicKeyBase64) throws Exception {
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

    public static String encryptCmd(JSONObject plain, String publicKeyBase64) throws Exception {
        return encryptText(plain.toString(), publicKeyBase64);
    }

    public static Double numOrNull(Object v) {
        if (v == null || v == JSONObject.NULL) return null;
        try { return Double.parseDouble(String.valueOf(v)); }
        catch (Exception e) { return null; }
    }

    public static void putNum(JSONObject o, String k, Double v) throws Exception {
        if (v == null) o.put(k, JSONObject.NULL); else o.put(k, v);
    }
}
