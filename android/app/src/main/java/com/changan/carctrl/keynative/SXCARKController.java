package com.changan.carctrl.keynative;

import android.content.ContextWrapper;

/**
 * 本类是我们自己实现的 SxKey JNI 门面：类名/方法签名与钥匙引擎库的
 * RegisterNatives 表严格一致，因此不再需要外部 dex。
 *
 * 所有应用侧调用统一经 com.changan.carctrl.engine.sxkey.SxKey 转发；
 * SxKey 会在 native 库不可用时自动切到纯 Java 实现。
 */
public final class SXCARKController {
    private static boolean loaded;
    private static String loadError;

    static {
        try {
            System.loadLibrary("sxcark_wrapper");
            loaded = true;
            android.util.Log.i("SXCARKController", "sxcark_wrapper loaded");
        } catch (Throwable t) {
            loadError = String.valueOf(t);
            loaded = false;
            android.util.Log.e("SXCARKController", "load sxcark_wrapper failed: " + loadError);
        }
    }

    public SXCARKController() {
    }

    public static boolean isLoaded() {
        return loaded;
    }

    public static String loadError() {
        return loadError;
    }

    public native int SXCARKWrapperInit(String str, ContextWrapper contextWrapper, String str2);

    public native String SXCARKWrapperGetVersion();

    public native String SXCARKWrapperGetBuildVersion();

    public native String SXCARKWrapperGetSXCARKId();

    public native boolean SXCARKWrapperIsRegistered();

    public native boolean SXCARKWrapperGetRootStatus();

    public native int SXCARKWrapperCheckIntegrity(String str);

    public native int SXCARKWrapperRegister(String str);

    public native int SXCARKWrapperReset();

    public native int SXCARKWrapperDestroy();

    public native byte[] SXCARKWrapperGetNonce();

    public native byte[] SXCARKWrapperEncryptBuffer(byte[] bArr);

    public native byte[] SXCARKWrapperDecryptBuffer(byte[] bArr);

    public native int SXCARKWrapperStorageCreate(String str);

    public native int SXCARKWrapperStorageDelete(String str);

    public native int SXCARKWrapperStorageDeleteEntry(String str, String str2);

    public native byte[] SXCARKWrapperStorageRead(String str, String str2);

    public native int SXCARKWrapperStorageWrite(String str, String str2, byte[] bArr);

    /**
     * 与原生签名一致：bArr=密钥材料，i=密钥长度，bArr2=明文，i2=明文长度，i3=krIndex。
     * 原生实现使用 mbedTLS 的 AES（参见 PROTOCOL_SPEC.md 的 SxKey 章节）。
     */
    public native byte[] aesEncrypt(byte[] bArr, int i, byte[] bArr2, int i2, int i3);

    public native boolean nativeIsValidPackageName(String str);

    public native boolean nativeSessionKeyGenerateLogic(int i, byte[] bArr, byte[] bArr2);

    public native byte[] nativeSessionKeyCbcNoPadding_cipherInMemory(
            boolean z, int i, int i2, byte[] bArr, int i3, byte[] bArr2, int i4);

    public native void nativeSessionKeyRelease();

    public native String primeGetVersion();

    public native int saveKcom(byte[] bArr, int i, int i2);

    public native int removeKcom(int i);

    public native int savePrivateKey(byte[] bArr, int i);

    public native int saveWrappedKey(byte[] bArr, int i);

    public native byte[] rsaSign(byte[] bArr, int i);

    public native String storageRead(String str);

    public native void storageWrite(String str, String str2);
}
