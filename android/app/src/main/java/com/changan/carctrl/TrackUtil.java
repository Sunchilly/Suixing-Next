package com.changan.carctrl;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 轨迹点提取：从各家命名不一的响应里捞出 [lng,lat]。
 * 纯字符串 / JSON 处理，不依赖网络与 Context，可单独跑 JVM 单测。
 */
public final class TrackUtil {

    private TrackUtil() {}

    private static final Pattern PAIR = Pattern.compile("(-?\\d{1,3}\\.\\d{3,})\\s*[, ]\\s*(-?\\d{1,2}\\.\\d{3,})");

    /** 从轨迹详情响应中尽力提取 [lng,lat] 点（兼容多种字段命名） */
    public static JSONArray extractTrackPoints(Object data) throws Exception {
        final List<double[]> pts = new ArrayList<>();
        final Set<String> seen = new HashSet<>();
        extractPointsWalk(data, 0, pts, seen);
        JSONArray out = new JSONArray();
        for (double[] pt : pts) {
            JSONArray a = new JSONArray();
            a.put(pt[0]);
            a.put(pt[1]);
            out.put(a);
        }
        return out;
    }

    /** 归一化并去重：经纬颠倒的自动交换，越界与 (0,0) 附近的占位值丢弃 */
    public static void addTrackPoint(double lng, double lat, List<double[]> pts, Set<String> seen) {
        if (Double.isNaN(lng) || Double.isNaN(lat) || Double.isInfinite(lng) || Double.isInfinite(lat)) return;
        if (Math.abs(lng) <= 90 && Math.abs(lat) > 90) { double t = lng; lng = lat; lat = t; }
        if (Math.abs(lng) > 180 || Math.abs(lat) > 90) return;
        if (Math.abs(lng) < 1 && Math.abs(lat) < 1) return;
        String k = String.format(Locale.US, "%.6f,%.6f", lng, lat);
        if (!seen.add(k)) return;
        pts.add(new double[]{lng, lat});
    }

    public static void extractPointsWalk(Object o, int depth, List<double[]> pts, Set<String> seen) {
        if (o == null || o == JSONObject.NULL || depth > 6) return;
        if (o instanceof String) {
            Matcher m = PAIR.matcher((String) o);
            while (m.find()) addTrackPoint(Double.parseDouble(m.group(1)), Double.parseDouble(m.group(2)), pts, seen);
            return;
        }
        if (o instanceof JSONArray) {
            JSONArray a = (JSONArray) o;
            if (a.length() >= 2 && !(a.opt(0) instanceof JSONObject) && !(a.opt(0) instanceof JSONArray)
                && !(a.opt(1) instanceof JSONObject) && !(a.opt(1) instanceof JSONArray)) {
                Double lng = num(a.opt(0)), lat = num(a.opt(1));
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

    private static Double optDbl(JSONObject o, String... ks) {
        for (String k : ks) {
            if (o.has(k) && !o.isNull(k)) { Double d = num(o.opt(k)); if (d != null) return d; }
        }
        return null;
    }

    private static Double num(Object v) {
        if (v == null || v == JSONObject.NULL) return null;
        try { return Double.parseDouble(String.valueOf(v).trim()); }
        catch (Exception e) { return null; }
    }
}
