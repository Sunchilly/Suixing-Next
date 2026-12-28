package com.changan.carctrl;

import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** KeyReq 纯逻辑：钥匙通道闸门与登录表单（不依赖真机） */
public class KeyReqTest {

    @Test
    public void gateBlocksWhenNoToken() {
        assertTrue(KeyReq.gateReason("").contains("重新登录"));
        assertTrue(KeyReq.gateReason(null).contains("重新登录"));
        assertEquals("", KeyReq.gateReason("tk"));
    }

    @Test
    public void loginFormFixedShape() throws Exception {
        JSONObject f = KeyReq.loginForm("10000000000", "123456");
        assertEquals("10000000000", f.optString("phone"));
        assertEquals("123456", f.optString("verifyCode"));
        assertEquals("false", f.optString("needToken"));
        assertEquals("0", f.optString("isNev"));
        assertEquals("0", f.optString("type"));
        assertEquals(5, f.length());
    }

    @Test
    public void loginOkNeedsCodeZeroAndToken() {
        assertTrue(KeyReq.loginOk(new JSONObject().put("code", 0)
            .put("data", new JSONObject().put("token", "abc"))));
        assertFalse(KeyReq.loginOk(new JSONObject().put("code", 10103)
            .put("data", new JSONObject().put("token", "abc"))));
        assertFalse(KeyReq.loginOk(new JSONObject().put("code", 0)
            .put("data", new JSONObject().put("token", ""))));
        assertFalse(KeyReq.loginOk(null));
    }

    @Test
    public void expiresInFallsBackToOneHour() {
        assertEquals(7200L, KeyReq.expiresInSec(new JSONObject()
            .put("data", new JSONObject().put("expiresIn", 7200))));
        assertEquals(1800L, KeyReq.expiresInSec(new JSONObject()
            .put("data", new JSONObject().put("expires_in", 1800))));
        assertEquals(3600L, KeyReq.expiresInSec(new JSONObject()
            .put("data", new JSONObject())));
        assertEquals(3600L, KeyReq.expiresInSec(null));
    }
}
