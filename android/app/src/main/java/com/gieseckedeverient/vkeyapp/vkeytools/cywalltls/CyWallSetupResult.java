/**
 * SxKey TLS 门面：按原生库 RegisterNatives 约定的全限定类名与签名做 JNI 绑定声明。
 * ------------------------------------------------------------
 * 本类只承载 JNI 方法签名与少量值对象；TLS 握手、密钥协商与证书校验全部在
 * libcywall_wrapper.so 内完成，本仓库不包含该原生库。
 * 类名与包名由原生侧按全限定名绑定，改动会导致运行期绑定失败，请勿重命名。
 */
package com.gieseckedeverient.vkeyapp.vkeytools.cywalltls;

public final class CyWallSetupResult {
    private final String sxkeyId;
    private final Integer error;
    private final CyWallSetupReturnCode returnCode;
    private final boolean rootStatus;

    public CyWallSetupResult(CyWallSetupReturnCode sxKeySetupReturnCode, boolean z, String str, Integer num) {
        this.returnCode = sxKeySetupReturnCode;
        this.rootStatus = z;
        this.sxkeyId = str;
        this.error = num;
    }

    public String getSxKeyId() {
        return this.sxkeyId;
    }

    public Integer getError() {
        return this.error;
    }

    public CyWallSetupReturnCode getReturnCode() {
        return this.returnCode;
    }

    public boolean getRootStatus() {
        return this.rootStatus;
    }

    public String toString() {
        // 设备标识不进日志：只留状态位与错误码
        return "CyWallSetupResult(rc=" + this.returnCode + ", root=" + this.rootStatus + ", err=" + this.error + ")";
    }
}
