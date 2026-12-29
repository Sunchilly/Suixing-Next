package com.suixing.carctrl;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Iterator;
import java.util.Set;

/**
 * 车辆能力位 / 指令清单 / 车辆档案字段的纯解析逻辑。
 * 从 ApiBridge 里拆出来单独成类：不碰网络、不碰 Context，可以直接跑 JVM 单测。
 */
public final class CapsUtil {

    private CapsUtil() {}

    /** 从车辆对象提取 funCode 字符串（服务端可能返回 JSON 字符串或对象） */
    public static String funCodeOf(JSONObject o) {
        if (o == null) return "";
        Object fc = o.opt("funCode");
        if (fc instanceof String) return (String) fc;
        if (fc instanceof JSONObject) return fc.toString();
        return "";
    }

    /** 从车辆对象提取功能配置串（同一条车辆档案响应里的 json 字段，键为 #能力位） */
    public static String cfgOf(JSONObject o) {
        if (o == null) return "";
        Object j = o.opt("json");
        if (j instanceof String) return ((String) j).trim();
        if (j instanceof JSONObject) return j.toString();
        return "";
    }

    /** 按顺序取第一个非空字段，全部为空返回空串 */
    public static String firstNonEmpty(JSONObject o, String... keys) {
        if (o == null) return "";
        for (String k : keys) {
            Object v = o.opt(k);
            if (v != null && v != JSONObject.NULL) {
                String s = String.valueOf(v).trim();
                if (!s.isEmpty() && !"null".equalsIgnoreCase(s)) return s;
            }
        }
        return "";
    }

    /**
     * 把车辆功能配置里散落在各段落（carControl / toolkit/newService / remoteBaseControl / 空调段…）的
     * "#能力位 -> 0|1" 拍平成一张表。缺失的键不落表，由界面按本地默认决定显示。
     */
    public static JSONObject capsOf(String cfgJson) {
        JSONObject out = new JSONObject();
        if (cfgJson == null) return out;
        String s = cfgJson.trim();
        if (s.isEmpty()) return out;
        if (s.startsWith("{")) {
            try { collectCaps(new JSONObject(s), out); } catch (Exception ignore) { SxLog.quiet("CapsUtil", ignore); }
        }
        // 兼容从原始响应里整段复制的情况：内层 json 是字符串，引号被转义，需要先还原再解析
        if (out.length() == 0) {
            String un = s.replace("\\\"", "\"").replace("\\/", "/");
            int a = un.indexOf('{'), b = un.lastIndexOf('}');
            if (a >= 0 && b > a) {
                try { collectCaps(new JSONObject(un.substring(a, b + 1)), out); } catch (Exception ignore) { SxLog.quiet("CapsUtil", ignore); }
            }
        }
        collectFlatCaps(s, out);
        return out;
    }

    public static JSONObject capsOf(Object value) {
        JSONObject out = new JSONObject();
        collectCaps(value, out);
        if (value instanceof String) collectFlatCaps((String) value, out);
        return out;
    }

    /** 合并多来源能力位；后写入的来源优先，便于 funCode 覆盖旧车辆档案缓存。 */
    public static JSONObject mergeCaps(JSONObject base, JSONObject extra) {
        if (base == null) base = new JSONObject();
        if (extra == null) return base;
        Iterator<String> it = extra.keys();
        while (it.hasNext()) {
            String k = it.next();
            try { base.put(k, extra.opt(k)); } catch (Exception ignore) { SxLog.quiet("CapsUtil", ignore); }
        }
        return base;
    }

    /** 兼容 #key=1;#key2=0 这类扁平 funCode 串。 */
    private static void collectFlatCaps(String s, JSONObject out) {
        if (s == null || s.indexOf('#') < 0) return;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("#([A-Za-z0-9_]+)\\s*[:=]\\s*([01])").matcher(s);
        while (m.find()) {
            try { out.put("#" + m.group(1), Integer.parseInt(m.group(2))); }
            catch (Exception ignore) { SxLog.quiet("CapsUtil", ignore); }
        }
    }

    public static void collectCaps(Object o, JSONObject out) {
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
                        try { n = Integer.parseInt(((String) v).trim()); } catch (Exception ignore) { SxLog.quiet("CapsUtil", ignore); }
                    }
                    if (n == 0 || n == 1) {
                        try { out.put(k, n); } catch (Exception ignore) { SxLog.quiet("CapsUtil", ignore); }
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

    /** 收集可用指令名（cmd/command/action/code 字段里的字符串），重复的只留一条 */
    public static void walk(Object o, JSONArray cmds) {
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
     * 收集「看得见但点不了」的指令：同一层里带 cmd/command/action 字段且 valid 显式为假。
     * 只认显式 valid，缺失 valid 的条目视为有效，避免把正常指令误置灰。
     */
    public static void walkInvalid(Object o, Set<String> bad) {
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
}
