package com.changan.carctrl;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** 车辆能力位与指令清单解析的回归测试（纯 JVM，不需要真机） */
public class CapsUtilTest {

    private static JSONObject json(String s) throws Exception {
        return new JSONObject(s);
    }

    @Test
    public void capsOf_flattensNestedSections() throws Exception {
        JSONObject cfg = json("{\"carControl\":{\"#door\":1,\"#window\":0},"
                + "\"toolkit\":{\"newService\":{\"#trunk\":\"1\",\"#sunroof\":\"0\"}},"
                + "\"other\":{\"#weird\":\"2\"}}");
        JSONObject caps = CapsUtil.capsOf(cfg.toString());
        assertEquals(1, caps.optInt("#door", -1));
        assertEquals(0, caps.optInt("#window", -1));
        assertEquals(1, caps.optInt("#trunk", -1));
        assertEquals(0, caps.optInt("#sunroof", -1));
        assertFalse("只认 0/1，其它值不进表", caps.has("#weird"));
    }

    @Test
    public void capsOf_emptyAndGarbageAreEmpty() {
        assertEquals(0, CapsUtil.capsOf(null).length());
        assertEquals(0, CapsUtil.capsOf("").length());
        assertEquals(0, CapsUtil.capsOf("not json").length());
    }

    @Test
    public void capsOf_acceptsEscapedJsonBlob() {
        // 从原始响应整段复制过来的形态：内层 json 是字符串，引号被转义
        String raw = "{\"json\":\"{\\\"carControl\\\":{\\\"#door\\\":1}}\"}";
        JSONObject caps = CapsUtil.capsOf(raw);
        assertEquals(1, caps.optInt("#door", -1));
    }

    @Test
    public void walk_collectsAndDedupes() throws Exception {
        JSONObject data = json("{\"list\":[{\"cmd\":\"LockDoor\"},{\"cmd\":\"LockDoor\"},"
                + "{\"command\":\"UnlockDoor\"},{\"action\":\"OpenTrunk\"},{\"code\":\"FindCar\"},"
                + "{\"cmd\":123},{\"note\":\"noop\"}]}");
        JSONArray cmds = new JSONArray();
        CapsUtil.walk(data, cmds);
        assertEquals(4, cmds.length());
        assertTrue(cmds.toString().contains("LockDoor"));
        assertTrue(cmds.toString().contains("UnlockDoor"));
        assertTrue(cmds.toString().contains("OpenTrunk"));
        assertTrue(cmds.toString().contains("FindCar"));
        assertFalse("非字符串的 cmd 不应入表", cmds.toString().contains("123"));
    }

    @Test
    public void walkInvalid_onlyExplicitFalse() throws Exception {
        JSONObject data = json("{\"list\":["
                + "{\"cmd\":\"LockDoor\"},"
                + "{\"cmd\":\"OpenSunroof\",\"valid\":false},"
                + "{\"cmd\":\"SeatHeat\",\"valid\":\"false\"},"
                + "{\"cmd\":\"AirClean\",\"valid\":\"true\"},"
                + "{\"#cmd\":\"WeirdKey\",\"valid\":false},"
                + "{\"nested\":{\"cmd\":\"ChargingGun\",\"valid\":false}}]}");
        Set<String> bad = new HashSet<>();
        CapsUtil.walkInvalid(data, bad);
        assertTrue(bad.contains("OpenSunroof"));
        assertTrue(bad.contains("SeatHeat"));
        assertTrue(bad.contains("ChargingGun"));
        assertFalse("缺 valid 视为有效", bad.contains("LockDoor"));
        assertFalse("valid=true 不入表", bad.contains("AirClean"));
        assertFalse("# 开头的键不当成指令名", bad.contains("WeirdKey"));
    }

    @Test
    public void fields_pickFirstNonEmpty() throws Exception {
        JSONObject o = json("{\"userId\":\"\",\"ownerId\":\"10086\",\"uid\":\"fallback\"}");
        assertEquals("10086", CapsUtil.firstNonEmpty(o, "userId", "ownerId", "uid"));
        assertEquals("", CapsUtil.firstNonEmpty(o, "nothing"));
        assertEquals("", CapsUtil.firstNonEmpty(json("{\"a\":\"null\"}"), "a"));
        assertEquals("{\"k\":1}", CapsUtil.funCodeOf(json("{\"funCode\":{\"k\":1}}")));
        assertEquals("x", CapsUtil.cfgOf(json("{\"json\":\" x \"}")));
        assertEquals("", CapsUtil.cfgOf(null));
    }
}
