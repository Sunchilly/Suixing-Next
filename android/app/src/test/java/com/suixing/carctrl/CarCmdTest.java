package com.suixing.carctrl;

import org.json.JSONObject;
import org.junit.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** CarCmd 纯逻辑：下发体拼装、闸门与轮询结论（不依赖真机） */
public class CarCmdTest {

    @Test
    public void isPhotoMatchesOnlyPhotoCmds() {
        assertTrue(CarCmd.isPhoto("InCarPhoto"));
        assertTrue(CarCmd.isPhoto("photograph"));
        assertFalse(CarCmd.isPhoto("LockDoor"));
        assertFalse(CarCmd.isPhoto(null));
    }

    @Test
    public void resolvePinPrefersInputThenStored() {
        assertEquals("1234", CarCmd.resolvePin("1234", "9999"));
        assertEquals("9999", CarCmd.resolvePin("  ", "9999"));
        assertEquals("", CarCmd.resolvePin(null, null));
    }

    @Test
    public void buildPlainCarriesCmdAndEmptyWifi() throws Exception {
        JSONObject p = CarCmd.buildPlain("pvc", "OpenDormer", "1234");
        assertEquals("pvc", p.optString("pinVerifyCode"));
        assertEquals("OpenDormer", p.optString("cmd"));
        assertEquals("OpenDormer", p.optString("type"));
        assertEquals("1234", p.optString("pin"));
        assertEquals("", p.optString("wifiPassword"));
    }

    @Test
    public void buildExecFormDropsEmptyParams() throws Exception {
        JSONObject params = new JSONObject()
            .put("temperature", "24")
            .put("mode", "")
            .put("speed", JSONObject.NULL);
        JSONObject f = CarCmd.buildExecForm("car-1", "tk-1", "S", params);
        assertEquals("car-1", f.optString("carId"));
        assertEquals("tk-1", f.optString("token"));
        assertEquals("0", f.optString("isNev"));
        assertEquals("S", f.optString("s"));
        assertEquals("24", f.optString("temperature"));
        assertFalse(f.has("mode"));
        assertFalse(f.has("speed"));

        JSONObject bare = CarCmd.buildExecForm("c", "t", "s", null);
        assertEquals(4, bare.length());
    }

    @Test
    public void blockReasonCoversSharedAndInvalid() {
        Set<String> invalid = new HashSet<>();
        invalid.add("OpenDormer");
        assertEquals("共享车辆不可控车", CarCmd.blockReason("LockDoor", true, invalid));
        assertEquals("OpenDormer未开通", CarCmd.blockReason("OpenDormer", false, invalid));
        assertEquals("", CarCmd.blockReason("LockDoor", false, invalid));
    }

    @Test
    public void verdictAndFailText() {
        assertEquals("done", CarCmd.verdict("Completed"));
        assertEquals("fail", CarCmd.verdict("Failed"));
        assertEquals("fail", CarCmd.verdict("Timeout"));
        assertEquals("wait", CarCmd.verdict("Initialized"));
        assertEquals("执行失败：车门未关", CarCmd.failText("Failed", "车门未关"));
        assertEquals("车辆未响应", CarCmd.failText("Timeout", ""));
        assertEquals("执行失败", CarCmd.failText("Failed", null));
    }
}
