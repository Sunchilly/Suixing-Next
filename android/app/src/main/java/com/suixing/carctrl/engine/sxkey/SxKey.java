package com.suixing.carctrl.engine.sxkey;

import com.suixing.carctrl.SxLog;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.util.Log;

import com.com.forpro.guard.handlers.CYWALLController;
import com.gieseckedeverient.vkeyapp.vkeytools.impl.SecureStorageImpl;

/**
 * SxKey 门面：优先使用我们自己的 JNI 类（直接绑定 libcywall_wrapper.so，
 * 不再依赖外部 dex），native 不可用时降级到纯 Java 实现。
 */
public final class SxKey {
    private static final String TAG = "SxKey";
    private static volatile SxKey instance;

    private final Context ctx;
    private final JavaSxKey java;
    private final CYWALLController nativeCy = new CYWALLController();
    private boolean nativeMode;
    private final boolean nativeCandidate;
    private final Object initLock = new Object();
    private int initRc = -99;
    private String initLog = "";
    private boolean initialized;

    private SxKey(Context context) {
        this.ctx = context.getApplicationContext();
        // native 库的 storageWrite/storageRead 会 JNI 反调此类；必须先 attach。
        SecureStorageImpl.attach(this.ctx);
        this.java = new JavaSxKey(this.ctx);
        // 仅在原生 ARM64 主 ABI 上启用钥匙引擎库；x86/houdini 转译环境
        // 会在 __init 的 VM 跳板处 SIGSEGV，此时自动走纯 Java 引擎。
        String primaryAbi = android.os.Build.SUPPORTED_ABIS != null
                && android.os.Build.SUPPORTED_ABIS.length > 0
                ? android.os.Build.SUPPORTED_ABIS[0] : "";
        boolean hasX86Abi = false;
        if (android.os.Build.SUPPORTED_ABIS != null) {
            for (String abi : android.os.Build.SUPPORTED_ABIS) {
                if (abi != null && abi.startsWith("x86")) {
                    hasX86Abi = true;
                    break;
                }
            }
        }
        this.nativeCandidate = CYWALLController.isLoaded() && primaryAbi.startsWith("arm") && !hasX86Abi;
        // 真机 arm64 直接走原生引擎；初始化失败（rc!=0 或异常）时 init() 会回退 Java。
        this.nativeMode = nativeCandidate;
        startNativeProbe();
    }

    /** 是否启用子进程探针（默认关闭：多进程共用原生引擎会互相干扰）。 */
    private static final boolean NO_SUBPROCESS_PROBE = true;

    private void startNativeProbe() {
        // 探针子进程与主进程同时持有同一套原生引擎（同一 store.db）会让初始化返回错误码，
        // 因此默认不再起子进程，改为在使用方进程内直接初始化。
        if (NO_SUBPROCESS_PROBE) {
            return;
        }
        if (!nativeCandidate) {
            return;
        }
        try {
            SharedPreferences probe = ctx.getSharedPreferences(SxKeyProbeService.PREFS, Context.MODE_PRIVATE);
            long started = probe.getLong(SxKeyProbeService.KEY_STARTED, 0);
            if (started > 0 && System.currentTimeMillis() - started < 120000) {
                return;
            }
            ctx.startService(new Intent(ctx, SxKeyProbeService.class));
        } catch (Throwable ignored) { SxLog.quiet("SxKey", ignored); }
    }

    /** 等待最多 1.6 秒让子进程探针给出结论，避免阻塞调用线程。 */
    private boolean awaitProbe(StringBuilder log) {
        startNativeProbe();
        SharedPreferences probe = ctx.getSharedPreferences(SxKeyProbeService.PREFS, Context.MODE_PRIVATE);
        for (int i = 0; i < 8; i++) {
            if (probe.getBoolean(SxKeyProbeService.KEY_OK, false)) {
                log.append(" SxKey 原生探针通过;");
                return true;
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        log.append(" SxKey 原生探针未通过，使用 Java 引擎;");
        return false;
    }

    public static SxKey get(Context context) {
        if (instance == null) {
            synchronized (SxKey.class) {
                if (instance == null) {
                    instance = new SxKey(context);
                }
            }
        }
        return instance;
    }

    public boolean isNative() {
        return nativeMode;
    }

    public String backend() {
        return nativeMode ? "SXKey native (libcywall_wrapper.so)" : "SxKey Java fallback";
    }

    public String lastError() {
        return nativeMode ? CYWALLController.loadError() : java.lastError();
    }

    /** 复制 license、初始化安全引擎；返回 0 表示就绪。 */
    public int init(DigitalKeySeed seed, StringBuilder log) {
        synchronized (initLock) {
            if (initialized && !nativeMode && nativeCandidate) {
                // 之前可能因为探针没就绪退到了 Java；云端链路跑通 native 后会把 sxkey_probe 置 ok，
                // 这里重新判定一次，让它升级到 native，避免两条链路用两套引擎、钥匙材料互不认。
                SharedPreferences probe = ctx.getSharedPreferences(SxKeyProbeService.PREFS, Context.MODE_PRIVATE);
                if (probe.getBoolean(SxKeyProbeService.KEY_OK, false)) {
                    initialized = false;
                    nativeMode = true;
                    log.append("SxKey 探针已就绪，切换 native;");
                }
            }
            if (initialized) {
                log.append("SxKey 已初始化，复用 ").append(nativeMode ? "native" : "java").append(';');
                return 0;
            }
            String dir = ctx.getFilesDir().getAbsolutePath();
            String license = seed == null ? "license-prod.cywall" : seed.licenseName();
            try {
                if (nativeCandidate && !nativeMode && awaitProbe(log)) {
                    nativeMode = true;
                }
                if (nativeMode) {
                    int rc = nativeCy.CYWALLWrapperInit(dir, new android.content.ContextWrapper(ctx), license);
                    log.append("CYWALLWrapperInit rc=0x").append(Integer.toHexString(rc)).append(';');
                    if (rc != 0) {
                        // native 初始化失败（例如 x86 模拟器无 ARM VM），切 Java 路径
                        nativeMode = false;
                        log.append(" native 初始化失败，切换 Java 引擎;");
                    } else {
                        initRc = rc;
                        initialized = true;
                        return rc;
                    }
                }
                initRc = java.init(dir, null, license);
                if (initRc == 0) initialized = true;
                log.append("JavaSxKey init rc=").append(initRc).append(';');
                return initRc;
            } catch (Throwable t) {
                log.append(" SxKey init 异常: ").append(t).append(';');
                initRc = -1;
                return initRc;
            }
        }
    }

    public int initRc() {
        return initRc;
    }

    public String initLog() {
        return initLog;
    }

    public int saveWrappedKey(byte[] key, int len) {
        return nativeMode ? nativeCy.saveWrappedKey(key, len) : java.saveWrappedKey(key, len);
    }

    public int savePrivateKey(byte[] key, int len) {
        return nativeMode ? nativeCy.savePrivateKey(key, len) : java.savePrivateKey(key, len);
    }

    public int saveKcom(byte[] key, int len, int krIndex) {
        return nativeMode ? nativeCy.saveKcom(key, len, krIndex) : java.saveKcom(key, len, krIndex);
    }

    public boolean sessionKeyGenerate(int krIndex, byte[] random8, byte[] sga) {
        return nativeMode
                ? nativeCy.nativeSessionKeyGenerateLogic(krIndex, random8, sga)
                : java.nativeSessionKeyGenerateLogic(krIndex, random8, sga);
    }

    /** key=密钥材料, keyLen=其有效长度, data=明文, dataLen=明文长度, krIndex。 */
    public byte[] aesEncrypt(byte[] key, int keyLen, byte[] data, int dataLen, int krIndex) {
        return nativeMode
                ? nativeCy.aesEncrypt(key, keyLen, data, dataLen, krIndex)
                : java.aesEncrypt(key, keyLen, data, dataLen, krIndex);
    }

    public byte[] cipherInMemory(boolean encrypt, int krIndex, int mode,
                                 byte[] data, int dataLen, byte[] iv, int ivLen) {
        return nativeMode
                ? nativeCy.nativeSessionKeyCbcNoPadding_cipherInMemory(
                        encrypt, krIndex, mode, data, dataLen, iv, ivLen)
                : java.cipherInMemory(encrypt, krIndex, mode, data, dataLen, iv, ivLen);
    }

    public void releaseSession() {
        if (nativeMode) {
            nativeCy.nativeSessionKeyRelease();
        } else {
            java.nativeSessionKeyRelease();
        }
    }

    public byte[] rsaSign(byte[] data, int len) {
        return nativeMode ? nativeCy.rsaSign(data, len) : java.rsaSign(data, len);
    }

    public String storageRead(String name) {
        return nativeMode ? nativeCy.storageRead(name) : java.storageRead(name);
    }

    public void storageWrite(String name, String value) {
        if (nativeMode) {
            nativeCy.storageWrite(name, value);
        } else {
            java.storageWrite(name, value);
        }
    }

    public String getVersion() {
        if (nativeMode) {
            try {
                return nativeCy.CYWALLWrapperGetVersion();
            } catch (Throwable ignored) { SxLog.quiet("SxKey", ignored); }
        }
        return "java-1.0";
    }

    /** 钥匙材料中的 license 名称。 */
    public interface DigitalKeySeed {
        String licenseName();
    }
}
