package com.suixing.carctrl;

import org.json.JSONObject;

import java.util.Iterator;
import java.util.Set;

/**
 * 车控层纯逻辑：下发前的参数拼装与轮询结论判定。
 * 不含网络与存储，ApiBridge 只负责把结果交给 Http 和界面；可单独跑 JVM 单测。
 */
public final class CarCmd {

    private CarCmd() {}

    /** 拍照类指令：车端执行慢，超时判据与普通控车不同 */
    public static boolean isPhoto(String cmd) {
        return "InCarPhoto".equals(cmd) || "photograph".equals(cmd);
    }

    /** 界面没传 pin 时用本机保存的控车码兜底 */
    public static String resolvePin(String input, String stored) {
        String s = input == null ? "" : input.trim();
        if (!s.isEmpty()) return s;
        return stored == null ? "" : stored.trim();
    }

    /** 下发体：pinVerifyCode + cmd/type + pin，云端按此字段解密校验 */
    public static JSONObject buildPlain(String pinVerifyCode, String cmd, String pin) throws Exception {
        return new JSONObject()
            .put("pinVerifyCode", pinVerifyCode == null ? "" : pinVerifyCode)
            .put("cmd", cmd == null ? "" : cmd)
            .put("type", cmd == null ? "" : cmd)
            .put("pin", pin == null ? "" : pin)
            .put("wifiPassword", "");
    }

    /**
     * 执行表单：基础四件套 + 调用方附加参数。
     * 附加参数只放非空值（空调温度、风量这类按指令带），空串会让云端当成非法值。
     */
    public static JSONObject buildExecForm(String carId, String token, String s, JSONObject params) throws Exception {
        JSONObject f = new JSONObject()
            .put("carId", carId == null ? "" : carId)
            .put("token", token == null ? "" : token)
            .put("isNev", "0")
            .put("s", s == null ? "" : s);
        if (params != null) {
            Iterator<String> it = params.keys();
            while (it.hasNext()) {
                String k = it.next();
                Object v = params.opt(k);
                if (v != null && v != JSONObject.NULL && !"".equals(String.valueOf(v))) {
                    f.put(k, String.valueOf(v));
                }
            }
        }
        return f;
    }

    /** 下发前的统一闸门：共享车只读、未开通指令置灰。返回空串表示允许下发。 */
    public static String blockReason(String cmd, boolean shared, Set<String> invalid) {
        if (shared) return "共享车辆不可控车";
        if (invalid != null && cmd != null && invalid.contains(cmd)) return cmd + "未开通";
        return "";
    }

    /** 轮询状态到结论：done / fail / wait（拍照类一直 Initialized 另算超时未执行） */
    public static String verdict(String handleStatus) {
        if ("Completed".equals(handleStatus)) return "done";
        if ("Failed".equals(handleStatus) || "Timeout".equals(handleStatus)) return "fail";
        return "wait";
    }

    /** 轮询失败/超时的用户可读文案 */
    public static String failText(String handleStatus, String desc) {
        if (desc != null && !desc.trim().isEmpty()) return "执行失败：" + desc.trim();
        return "Timeout".equals(handleStatus) ? "车辆未响应" : "执行失败";
    }
}
