package com.changan.carctrl;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** ApiNet 纯逻辑：表单编码、响应判定、节点归一、数值兜底（不依赖真机） */
public class ApiNetTest {

    @Test
    public void formEncodesAndSkipsNull() throws Exception {
        String f = ApiNet.form(new JSONObject()
            .put("a", "x y")
            .put("b", JSONObject.NULL)
            .put("c", 1));
        assertTrue(f.contains("a=x+y"));
        assertTrue(f.contains("c=1"));
        assertFalse(f.contains("b="));
        assertFalse(f.contains("null"));
    }

    @Test
    public void okRespAcceptsCodeOrSuccess() {
        assertTrue(ApiNet.okResp(new JSONObject().put("code", 0)));
        assertTrue(ApiNet.okResp(new JSONObject().put("code", 500).put("success", true)));
        assertFalse(ApiNet.okResp(new JSONObject().put("code", 999)));
        assertFalse(ApiNet.okResp(null));
    }

    @Test
    public void dataArrayNormalizes() {
        JSONObject car = new JSONObject().put("vin", "LS5A");
        JSONArray direct = ApiNet.dataArray(new JSONArray().put(car), 3);
        assertNotNull(direct);
        assertEquals(1, direct.length());

        JSONArray fromString = ApiNet.dataArray("[{\"vin\":\"LS5B\"}]", 3);
        assertNotNull(fromString);
        assertEquals("LS5B", fromString.optJSONObject(0).optString("vin"));

        JSONArray nested = ApiNet.dataArray(new JSONObject()
            .put("data", new JSONObject().put("carList", new JSONArray().put(car))), 3);
        assertNotNull(nested);

        assertNull(ApiNet.dataArray("not-json", 3));
        JSONArray empty = ApiNet.dataArray(new JSONArray(), 3);
        assertNotNull(empty);
        assertEquals(0, empty.length());
    }

    @Test
    public void emptyNodeVariants() {
        assertTrue(ApiNet.emptyNode(null));
        assertTrue(ApiNet.emptyNode("  "));
        assertTrue(ApiNet.emptyNode(new JSONObject()));
        assertTrue(ApiNet.emptyNode(new JSONArray()));
        assertFalse(ApiNet.emptyNode(new JSONObject().put("a", 1)));
    }

    @Test
    public void carNodeGuardsCipherOnly() {
        assertTrue(ApiNet.carNode(new JSONObject().put("cipherText", "x")).length() == 0);
        JSONObject s = ApiNet.carNode("{\"oil\":\"42\"}");
        assertEquals("42", s.optString("oil"));
        assertTrue(ApiNet.carNode(null).length() == 0);
        JSONObject full = new JSONObject().put("cipherText", "x").put("oil", 1).put("km", 2).put("t", 3);
        assertEquals(4, ApiNet.carNode(full).length());
    }

    @Test
    public void numOrNullAndPutNum() throws Exception {
        assertEquals(12.5, ApiNet.numOrNull("12.5"), 0.001);
        assertNull(ApiNet.numOrNull("abc"));
        assertNull(ApiNet.numOrNull(null));
        JSONObject o = new JSONObject();
        ApiNet.putNum(o, "k", 3.0);
        assertEquals(3.0, o.optDouble("k"), 0.001);
        ApiNet.putNum(o, "n", null);
        assertTrue(o.isNull("n"));
    }
}
