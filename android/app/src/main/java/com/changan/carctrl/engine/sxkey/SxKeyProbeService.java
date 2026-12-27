package com.changan.carctrl.engine.sxkey;

import android.app.Service;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.IBinder;

import com.com.forpro.guard.handlers.CYWALLController;

/**
 * 原生初始化探针，运行在独立进程 :engine。
 *
 * 引擎代码在 x86/houdini 转译环境会 SIGSEGV；若在主进程直接调用
 * CYWALLWrapperInit 会导致整个 App 崩溃。这里先在子进程试跑：
 * 成功后写 sxkey_probe/ok=true，主进程后续启用 native；
 * 失败（子进程被信号杀死）时 ok 保持 false，主进程走纯 Java 引擎。
 */
public final class SxKeyProbeService extends Service {
    public static final String PREFS = "sxkey_probe";
    public static final String KEY_STARTED = "started";
    public static final String KEY_OK = "ok";

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
        sp.edit().putLong(KEY_STARTED, System.currentTimeMillis()).putBoolean(KEY_OK, false).apply();
        try {
            int rc = new CYWALLController().CYWALLWrapperInit(
                    getFilesDir().getAbsolutePath(),
                    new ContextWrapper(this),
                    "license-prod.cywall");
            sp.edit().putBoolean(KEY_OK, rc == 0).apply();
            android.util.Log.i("SxKeyProbe", "init rc=" + rc + " ok=" + (rc == 0)
                    + " load=" + CYWALLController.isLoaded() + " err=" + CYWALLController.loadError());
        } catch (Throwable t) {
            sp.edit().putBoolean(KEY_OK, false).apply();
            android.util.Log.e("SxKeyProbe", "init 异常: " + t, t);
        }
        stopSelf(startId);
        return START_NOT_STICKY;
    }
}
