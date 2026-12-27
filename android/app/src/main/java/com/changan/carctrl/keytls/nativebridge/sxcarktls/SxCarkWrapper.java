/**
 * SxKey TLS 门面：按原生库 RegisterNatives 约定的全限定类名与签名做 JNI 绑定声明。
 * ------------------------------------------------------------
 * 本类只承载 JNI 方法签名与少量值对象；TLS 握手、密钥协商与证书校验全部在
 * libsxcark_wrapper.so 内完成，本仓库不包含该原生库。
 * 类名与包名由原生侧按全限定名绑定，改动会导致运行期绑定失败，请勿重命名。
 */
package com.changan.carctrl.keytls.nativebridge.sxcarktls;

import android.content.Context;
import android.content.ContextWrapper;
import com.changan.carctrl.keytls.nativebridge.sxcarktls.tls.ConnectionInfoObject;

public final class SxCarkWrapper {
    public static final int SXKey_SUCCESS = 0;
    private static final SxCarkWrapper mInstance = new SxCarkWrapper();

    public static synchronized SxCarkWrapper getInstance() {
        SxCarkWrapper sxKeyWrapper;
        synchronized (SxCarkWrapper.class) {
            sxKeyWrapper = mInstance;
        }
        return sxKeyWrapper;
    }

    public native String[] getSupportedTlsCipherSuites();

    public native String getTlsConnectionCipherSuite(int i);

    public native String getTlsConnectionProtocol(int i);

    public int initSxKey(Context context, String str) {
        return initialize(new ContextWrapper(context), context.getFilesDir().getAbsolutePath(), str);
    }

    public native int initialize(ContextWrapper contextWrapper, String str, String str2);

    public boolean isTLSClosed() {
        return tlsUsing() == 0;
    }

    public native int release();

    public native int reset();

    public native SxCarkSetupResult setup();

    public native int tlsClose(int i);

    public native ConnectionInfoObject tlsConnect(String str, int i, int i2);

    public native boolean tlsIsClosed(int i);

    public native byte[] tlsRead(int i, int i2);

    public native int tlsUsing();

    public native int tlsWrite(int i, byte[] bArr);

    public void waitTLSAvalible() {
        long currentTimeMillis = System.currentTimeMillis() + 12000;
        while (System.currentTimeMillis() < currentTimeMillis && tlsUsing() == 0) {
            try {
                Thread.sleep(50L);
            } catch (InterruptedException unused) {
                return;
            }
        }
    }
}
