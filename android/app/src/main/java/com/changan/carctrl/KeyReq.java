package com.changan.carctrl;

import org.json.JSONObject;

/**
 * 钥匙通道纯逻辑：登录闸门、登录表单、钥匙响应判定。
 * 凭证方向固定为「车况通道 → 钥匙通道」：这里只读账号态，绝不回写账号态。
 */
public final class KeyReq {

    private KeyReq() {}

    /** 钥匙通道登录固定请求头（与原实现逐字一致） */
    public static final String[][] LOGIN_HEADERS = new String[][]{
        {"vcs-app-id", "inCall"},
        {"charset", "utf-8"},
        {"User-Agent", "okhttp/4.12.0"}
    };

    /** 申请/更新钥匙前的闸门：必须已有账号态 token，否则走不到签发 */
    public static String gateReason(String token) {
        return token == null || token.trim().isEmpty() ? "登录已失效：请重新登录后再申请蓝牙钥匙" : "";
    }

    /** 钥匙通道车控登录表单：needToken=false 只换 token，不复用验证码之外的东西 */
    public static JSONObject loginForm(String phone, String code) throws Exception {
        return new JSONObject()
            .put("phone", phone == null ? "" : phone)
            .put("verifyCode", code == null ? "" : code)
            .put("needToken", "false")
            .put("isNev", "0")
            .put("type", "0");
    }

    /** 登录响应是否给出了可用 token */
    public static boolean loginOk(JSONObject r) {
        if (r == null || r.optInt("code", -1) != 0) return false;
        JSONObject d = r.optJSONObject("data");
        return d != null && !d.optString("token", "").isEmpty();
    }

    /** token 有效期：兼容 expiresIn / expires_in 两种写法，缺省 1 小时 */
    public static long expiresInSec(JSONObject r) {
        JSONObject d = r == null ? null : r.optJSONObject("data");
        if (d == null) return 3600L;
        long v = d.optLong("expiresIn", d.optLong("expires_in", 3600L));
        return v > 0 ? v : 3600L;
    }
}
