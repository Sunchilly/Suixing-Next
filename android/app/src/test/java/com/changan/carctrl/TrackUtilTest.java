package com.changan.carctrl;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** 轨迹点提取的回归测试（纯 JVM） */
public class TrackUtilTest {

    private static String pts(JSONArray a) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < a.length(); i++) {
            JSONArray p = a.optJSONArray(i);
            if (p == null) continue;
            if (sb.length() > 0) sb.append(';');
            sb.append(p.optDouble(0)).append(',').append(p.optDouble(1));
        }
        return sb.toString();
    }

    @Test
    public void extractsObjectAndArrayShapes() throws Exception {
        JSONObject data = new JSONObject("{\"data\":{\"points\":[{\"lng\":120.1,\"lat\":30.2},[120.3,30.4]]}}");
        String got = pts(TrackUtil.extractTrackPoints(data));
        assertTrue(got, got.startsWith("120.1,30.2"));
        assertTrue(got, got.contains("120.3,30.4"));
    }

    @Test
    public void swapsSwappedAxesAndDropsInvalid() throws Exception {
        // 纬度超过 90 且经度不像经度：判定为写反了
        JSONObject swapped = new JSONObject("{\"track\":[{\"lng\":30.5,\"lat\":120.25}]}");
        assertEquals("120.25,30.5", pts(TrackUtil.extractTrackPoints(swapped)));
        // 越界点直接丢
        JSONObject bad = new JSONObject("{\"track\":[{\"lng\":200.1,\"lat\":30.2},{\"lng\":120.1,\"lat\":95.2}]}");
        assertEquals(0, TrackUtil.extractTrackPoints(bad).length());
        // (0,0) 附近的占位值丢掉
        JSONObject zero = new JSONObject("{\"track\":[{\"lng\":0.0,\"lat\":0.0},{\"lng\":0.2,\"lat\":0.3}]}");
        assertEquals(0, TrackUtil.extractTrackPoints(zero).length());
    }

    @Test
    public void parsesPairsOutOfTextAndDedupes() throws Exception {
        JSONObject data = new JSONObject("{\"polyline\":\"120.123,30.456;120.123,30.456;120.789,30.654\"}");
        String got = pts(TrackUtil.extractTrackPoints(data));
        assertEquals("120.123,30.456;120.789,30.654", got);
    }

    @Test
    public void ignoresDeeplyNestedNoise() throws Exception {
        JSONObject data = new JSONObject("{\"a\":{\"b\":{\"c\":{\"d\":{\"e\":{\"f\":{\"g\":{\"h\":\"120.111,30.222\"}}}}}}}}");
        assertEquals(0, TrackUtil.extractTrackPoints(data).length());
    }
}
