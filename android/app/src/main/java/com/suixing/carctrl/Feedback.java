package com.suixing.carctrl;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Build;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.net.URLEncoder;

/**
 * 意见反馈：把用户写的内容 + 脱敏后的运行环境拼成一条反馈，提交到仓库的 Issues。
 *
 * 两条通道：
 *   ① 匿名通道（首选）：提交到仓库配套的反馈中转地址，由中转带着仓库凭据建单，用户不需要注册或登录。
 *      地址在构建时注入（local/signing/keystore.properties 的 feedback.endpoint 或环境变量
 *      SX_FEEDBACK_ENDPOINT），不写死在源码里；没配就自动走通道 ②。
 *   ② 浏览器通道（兜底）：打开新建 Issue 页并把标题、正文预填好，用户登录 GitHub 后一键提交。
 *
 * 两条通道都只带机型、系统版本、应用版本三类信息，不带账号、车牌、蓝牙地址、位置等内容。
 */
public final class Feedback {
    private static final String TAG = "Feedback";
    /** 仓库新建 Issue 页（预填标题与正文，仅通道 ② 使用）。 */
    private static final String ISSUE_NEW = "https://github.com/Sunchilly/Suixing-Next/issues/new";
    private static final int MAX_TITLE = 80;
    private static final int MAX_BODY = 6000;

    private Feedback() {}

    /** 构建时注入的中转地址；空串表示未配置，走直连或浏览器通道。 */
    public static String endpoint() {
        try {
            String v = BuildConfig.FEEDBACK_ENDPOINT;
            return v == null ? "" : v.trim();
        } catch (Throwable t) {
            return "";
        }
    }

    /** 构建时注入的仓库接口凭据（仅 Issues 写权限）；空串表示未内置。 */
    private static String token() {
        try {
            String v = BuildConfig.FEEDBACK_TOKEN;
            return v == null ? "" : v.trim();
        } catch (Throwable t) {
            return "";
        }
    }

    private static String repo() {
        try {
            String v = BuildConfig.FEEDBACK_REPO;
            return v == null || v.trim().isEmpty() ? "Sunchilly/Suixing-Next" : v.trim();
        } catch (Throwable t) {
            return "Sunchilly/Suixing-Next";
        }
    }

    /** 能匿名提交：配了中转，或内置了仓库凭据。 */
    public static boolean anonymousReady() {
        return !endpoint().isEmpty() || !token().isEmpty();
    }

    /** 应用版本串，例如 5.3.0 (315)。 */
    public static String appVersion(Context ctx) {
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            long code = Build.VERSION.SDK_INT >= 28 ? pi.getLongVersionCode() : pi.versionCode;
            return pi.versionName + " (" + code + ")";
        } catch (Throwable t) {
            return "";
        }
    }

    /** 脱敏环境信息：只保留机型、系统版本、应用版本，用于复现问题。 */
    private static String env(Context ctx) {
        return "- 机型：" + Build.MANUFACTURER + " " + Build.MODEL + "\n"
                + "- 系统：Android " + Build.VERSION.RELEASE + "（API " + Build.VERSION.SDK_INT + "）\n"
                + "- 应用：" + appVersion(ctx) + "\n";
    }

    /** 组装成 Issue 正文（Markdown）。 */
    public static String body(Context ctx, String userText) {
        String text = userText == null ? "" : userText.trim();
        if (text.length() > MAX_BODY) text = text.substring(0, MAX_BODY) + "\n…（内容过长已截断）";
        return "### 反馈内容\n\n" + (text.isEmpty() ? "（未填写）" : text) + "\n\n"
                + "### 运行环境\n\n" + env(ctx) + "\n"
                + "> 由应用内反馈入口提交，不含账号、车牌、位置与设备地址。\n";
    }

    /** 浏览器通道用的预填链接。 */
    public static String webUrl(Context ctx, String title) {
        String t = title == null ? "" : title.trim();
        if (t.length() > MAX_TITLE) t = t.substring(0, MAX_TITLE);
        try {
            return ISSUE_NEW + "?title=" + URLEncoder.encode("[反馈] " + t, "UTF-8")
                    + "&body=" + URLEncoder.encode(body(ctx, t), "UTF-8")
                    + "&labels=feedback";
        } catch (Throwable e) {
            return ISSUE_NEW;
        }
    }

    /**
     * 提交反馈。返回 ok=true 表示已匿名提交成功（带 issue 链接）；
     * ok=false 且 needWeb=true 表示匿名通道未配置或失败，可改用浏览器预填提交。
     */
    public static JSONObject submit(Context ctx, String title, String text) {
        JSONObject out = new JSONObject();
        String t = title == null ? "" : title.trim();
        if (t.isEmpty()) t = "应用反馈";
        if (t.length() > MAX_TITLE) t = t.substring(0, MAX_TITLE);
        String content = text == null ? "" : text.trim();
        try {
            out.put("ok", false).put("title", t);
            String url = endpoint();
            if (!url.isEmpty()) return post(ctx, url, t, content, null);
            String tk = token();
            if (!tk.isEmpty()) {
                return post(ctx, "https://api.github.com/repos/" + repo() + "/issues", t, content, tk);
            }
            return out.put("needWeb", true).put("webUrl", webUrl(ctx, t))
                    .put("msg", "未配置匿名提交通道，已准备好预填内容，可在浏览器里提交");
        } catch (Throwable e) {
            SxLog.w(TAG, "反馈提交异常", e);
            try {
                return out.put("ok", false).put("needWeb", true).put("webUrl", webUrl(ctx, t))
                        .put("msg", "提交失败：" + e.getMessage());
            } catch (Throwable ignored) {
                return out;
            }
        }
    }

    /**
     * 发一条反馈到目标接口。bearer 为空表示走中转（中转自带凭据），非空表示直连仓库接口。
     */
    private static JSONObject post(Context ctx, String url, String title, String content, String bearer)
            throws Exception {
        JSONObject out = new JSONObject().put("ok", false).put("title", title);
        JSONObject payload = new JSONObject()
                .put("title", "[反馈] " + title)
                .put("body", body(ctx, content));
        if (bearer != null) {
            org.json.JSONArray labels = new org.json.JSONArray();
            labels.put("feedback");
            payload.put("labels", labels);
        }
        java.util.List<String[]> hdrs = new java.util.ArrayList<>();
        hdrs.add(new String[]{"Accept", "application/vnd.github+json"});
        hdrs.add(new String[]{"User-Agent", "Suixing/" + appVersion(ctx)});
        if (bearer != null) {
            hdrs.add(new String[]{"Authorization", "Bearer " + bearer});
            hdrs.add(new String[]{"X-GitHub-Api-Version", "2022-11-28"});
        }
        Http.Res r = Http.send(url, "POST", "application/json",
                payload.toString().getBytes(StandardCharsets.UTF_8),
                hdrs.toArray(new String[0][]), 20000);
        JSONObject j;
        try {
            j = new JSONObject(r.body == null ? "{}" : r.body);
        } catch (Throwable e) {
            j = new JSONObject();
        }
        boolean ok = r.code >= 200 && r.code < 300
                && (j.optInt("number", 0) > 0 || j.optBoolean("ok", false));
        if (ok) {
            return out.put("ok", true).put("number", j.optInt("number", 0))
                    .put("issueUrl", j.optString("html_url", j.optString("url", "")))
                    .put("msg", "反馈已提交，感谢");
        }
        String why = j.optString("message", "");
        if (why.isEmpty()) why = j.optString("msg", "");
        if (why.isEmpty()) why = "HTTP " + r.code;
        return out.put("needWeb", true).put("webUrl", webUrl(ctx, title))
                .put("msg", "提交失败（" + why + "），可改用浏览器提交");
    }
}

