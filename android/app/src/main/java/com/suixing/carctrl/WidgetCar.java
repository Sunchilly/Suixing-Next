package com.suixing.carctrl;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import java.io.InputStream;

/**
 * 小组件里的车辆图片图：直接复用 App 内车况页那套透明底 webp（assets/status/<车型>.webp），
 * 保证桌面看到的车和 App 里是同一台、同一涂装。
 *
 * 车型代号取自与界面同一个偏好文件，用户在我的页换车辆图片后，下一次刷新卡片就跟着换。
 * 解码结果按代号缓存一张，避免每次刷新（15 分钟一跳）都重新解 PNG。
 */
final class WidgetCar {

    private static final String SP = "sx_native_ui";
    private static final String K_MODEL = "car_model";
    private static final String FALLBACK = "C281";

    private static String cachedCode = "";
    private static Bitmap cachedBmp;

    private WidgetCar() {}

    /** 当前应该显示哪台车 */
    static String modelCode(Context ctx) {
        try {
            SharedPreferences sp = ctx.getSharedPreferences(SP, Context.MODE_PRIVATE);
            String c = sp.getString(K_MODEL, "");
            if (c != null && !c.trim().isEmpty()) return c.trim().toUpperCase(java.util.Locale.ROOT);
        } catch (Throwable ignored) { SxLog.quiet("WidgetCar", ignored); }
        return FALLBACK;
    }

    /** 透明底车辆图片；资源缺失时退回默认车型，再失败返回 null（卡片留白，不崩） */
    static synchronized Bitmap bitmap(Context ctx) {
        String code = modelCode(ctx);
        if (code.equals(cachedCode) && cachedBmp != null) return cachedBmp;
        Bitmap b = decode(ctx, code);
        if (b == null && !FALLBACK.equals(code)) b = decode(ctx, FALLBACK);
        if (b != null) {
            cachedCode = code;
            cachedBmp = b;
        }
        return b;
    }

    /** 车辆图片在卡片上最多 186dp 宽，这里按 420px 上限出图：既够清晰，又不会让 RemoteViews 跨进程传输超限 */
    private static final int MAX_W = 420;

    private static Bitmap decode(Context ctx, String code) {
        String path = "status/" + code + ".webp";
        int sample = 1;
        try (InputStream probeIn = ctx.getAssets().open(path)) {
            BitmapFactory.Options probe = new BitmapFactory.Options();
            probe.inJustDecodeBounds = true;
            BitmapFactory.decodeStream(probeIn, null, probe);
            int w = probe.outWidth;
            while (w > 0 && w / (sample * 2) >= MAX_W) sample *= 2;
        } catch (Throwable ignored) {
            SxLog.quiet("WidgetCar", ignored);
            return null;
        }
        try (InputStream in = ctx.getAssets().open(path)) {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inPreferredConfig = Bitmap.Config.ARGB_8888;
            o.inSampleSize = sample;
            Bitmap b = BitmapFactory.decodeStream(in, null, o);
            if (b == null) return null;
            if (b.getWidth() > MAX_W) {
                int h = (int) Math.max(1, b.getHeight() * (MAX_W / (float) b.getWidth()));
                Bitmap small = Bitmap.createScaledBitmap(b, MAX_W, h, true);
                if (small != b) b.recycle();
                b = small;
            }
            return b;
        } catch (Throwable ignored) {
            SxLog.quiet("WidgetCar", ignored);
            return null;
        }
    }
}
