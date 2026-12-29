package com.suixing.carctrl.ble;

import com.suixing.carctrl.SxLog;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

import com.suixing.carctrl.BleBridge;
import com.suixing.carctrl.R;
import com.suixing.carctrl.WidgetLogic;
import com.suixing.carctrl.key.DigitalKeyMaterial;
import com.suixing.carctrl.key.DigitalKeyRepository;

import org.json.JSONObject;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 近车自动解锁 + 离车自动上锁（蓝牙长效连接模式）：
 *  - 车机广播的是未解析地址（01:00:00:xx），能拿到 RSSI 但连不上，所以「在场/距离」用广播 RSSI、
 *    按已记住的车机地址直连（autoConnect=false），连上即证明人在车旁；
 *  - 连上后保持链路：2 秒读一次 RSSI 判距离（同时探活），会话 5 分钟到期就地续期，
 *    断开则按 3→5→8→12→18→25→30 秒退避重连，绝不长时间失联；
 *  - RSSI ≥ -65 dBm 且持续 3 秒才解锁（防止只是路过），成功后 3 分钟冷却；
 *  - 断开超过 90 秒视为离车，再由云端确认「熄火 + 未落锁」才自动上锁；
 *  - 从未绑定过车机地址时，才用扫描发现一次，认证成功即入地址池，之后永久走直连。
 * 两个开关互不联动、关闭即彻底停止后台。状态写入 SharedPreferences("dk_vkey") 供页面展示。
 */
public final class NearUnlockService extends Service {
    private static final String TAG = "NearUnlock";
    private static final String CHANNEL = "near_unlock";
    private static final int NOTIF_ID = 43;
    /** 后台扫描间隔（秒）：默认 60，可由用户在「控车 → 蓝牙钥匙 → 高级选项」自定义。 */
    public static final String PREF_INTERVAL_SEC = "auto_interval_sec";
    public static final long DEFAULT_INTERVAL_SEC = 60;
    private static final long UNLOCK_COOLDOWN_MS = 180_000L; // 已自动解锁后 3 分钟内不重复发

    public static final String ACTION_START = "com.suixing.carctrl.action.NEAR_UNLOCK_START";
    public static final String ACTION_STOP = "com.suixing.carctrl.action.NEAR_UNLOCK_STOP";

    public static final String PREF_ENABLED = "auto_near_unlock";
    public static final String PREF_AT = "auto_at";
    public static final String PREF_RSSI = "auto_rssi";
    public static final String PREF_DIST = "auto_dist";
    public static final String PREF_MSG = "auto_msg";
    public static final String PREF_LAST_UNLOCK = "auto_last_unlock";
    /**
     * 车辆锁状态缓存：1=已上锁，0=已解锁，-1=未知。
     * 下发指令前先看它，杜绝「车已解锁、人坐车里还每 3 分钟刷一次解锁」这类重复下发。
     */
    public static final String PREF_LOCK_STATE = "lock_state_cached";
    public static final String PREF_LOCK_STATE_AT = "lock_state_cached_at";
    /** 连续因「车辆已解锁」跳过解锁的次数：次数越多判定越稳，轮询间隔自动拉长到 10 分钟，省电也省唤醒。 */
    public static final String PREF_UNLOCK_SKIP = "auto_unlock_skip_count";
    /** 锁状态缓存有效期：期间不再重复请求云端车况。 */
    private static final long LOCK_STATE_TTL_MS = 120_000L;
    /** 已解锁状态下的解锁冷却（比正常 3 分钟长，避免人在车里被反复唤醒车机）。 */
    private static final long UNLOCK_SKIP_COOLDOWN_MS = 10 * 60 * 1000L;
    /** 链路期间最近一次观察到的锁态（1/0/-1）：用来识别「0→1」= 用户手动锁车。 */
    public static final String PREF_LOCK_SEEN = "near_lock_seen";
    /** 近处手动上锁的时间戳：静默期内绝不再自动下发解锁。 */
    public static final String PREF_MANUAL_LOCK = "near_manual_lock_at";
    /** 手动上锁静默时长：覆盖「坐车里锁门休息 → 冷却到期被解锁」这类场景。 */
    private static final long MANUAL_LOCK_SILENCE_MS = 30 * 60 * 1000L;
    // 离车自动上锁
    public static final String PREF_AUTO_LOCK = "auto_lock_enabled";
    public static final String PREF_LAST_AUTO_LOCK = "auto_last_lock";
    public static final String PREF_AUTO_LOCK_AT = "auto_lock_at";
    public static final String PREF_AUTO_LOCK_MSG = "auto_lock_msg";
    private static final long AUTO_LOCK_COOLDOWN_MS = 10 * 60 * 1000L; // 10 分钟内不重复下发
    /** 自动关窗冷却：车端车窗状态回报有延迟，同一组车窗 10 分钟内不重复下发关窗。 */
    private static final long AUTO_WINDOW_COOLDOWN_MS = 10 * 60 * 1000L;
    /** 关窗失败后的短重试间隔（与上锁失败同口径）。 */
    private static final long AUTO_WINDOW_RETRY_MS = 60_000L;
    /** 连续关窗失败达到该次数后转为长冷却，避免车端关不动时每两分钟反复唤醒车机。 */
    private static final int AUTO_WINDOW_MAX_RETRY = 3;
    /** 只开「自动关窗」时的慢轮询间隔：没有上锁周期帮着刷新车况，靠自己每 15 分钟读一次。 */
    private static final long WINDOW_ONLY_RECHECK_MS = 15 * 60 * 1000L;
    public static final String PREF_LAST_AUTO_WINDOW = "auto_last_window_at";
    public static final String PREF_AUTO_WINDOW_FAIL = "auto_window_fail_count";
    /**
     * 离车自动关窗的独立开关：与自动上锁解耦。
     * 关掉它 = 只上锁不关窗；关掉上锁但留着它 = 只关窗不锁车。
     * 用户从没拨过这个开关时**跟随自动上锁**：开着上锁就顺带关窗（旧版行为），
     * 两个开关都关掉的存量用户不会因为升级而突然常驻后台读车况。
     */
    public static final String PREF_AUTO_WINDOW = "auto_window_enabled";
    /** 只开自动关窗时的状态位（与上锁状态分开记，诊断时不会把关窗事件读成一次上锁）。 */
    public static final String PREF_AUTO_WINDOW_AT = "auto_window_at";
    public static final String PREF_AUTO_WINDOW_MSG = "auto_window_msg";

    /** 自动关窗是否开启：显式设置过就按设置值，否则跟随自动上锁开关。 */
    public static boolean autoWindowOn(android.content.SharedPreferences sp) {
        if (sp.contains(PREF_AUTO_WINDOW)) return sp.getBoolean(PREF_AUTO_WINDOW, false);
        return sp.getBoolean(PREF_AUTO_LOCK, false);
    }
    /** 最近一次确认上锁成功的时刻：云端车况若比它更早，说明快照没刷新，不再重复下发上锁。 */
    public static final String PREF_LOCK_CONFIRMED = "auto_lock_confirmed_at";
    /** 上锁成功后的「信自己」窗口：这段时间内只要车况快照早于上锁时刻，就跳过重复上锁。 */
    private static final long AUTO_LOCK_CONFIRM_HOLD_MS = 30 * 60 * 1000L;
    /**
     * 云端时间戳与本机时间偏差超过 6 小时，就当它不可比（云端不带时区，可能给的是 UTC）。
     * 这时整段「旧快照豁免」不生效：宁可多下一次幂等上锁，也不能因为算错时区漏锁。
     */
    private static final long STALE_SNAPSHOT_MAX_SKEW_MS = 6 * 60 * 60 * 1000L;
    /** 判定用的车况快照足够新（≤20 秒）时才交给 safety-gate 复用，否则让它自己回读一次实时车况。 */
    private static final long AUTO_LOCK_PREFETCH_FRESH_MS = 20_000L;
    /** 车况快照缓存（锁态 / 发动机 / 车窗共用一份，TTL 内不重复请求云端）。 */
    public static final String PREF_CAR_SNAP = "car_snapshot";
    public static final String PREF_CAR_SNAP_AT = "car_snapshot_at";
    /**
     * 解锁待发标志：车况里出现过「不在解锁距离内」，下一轮才允许自动解锁。
     * 只有「重新接近」这个上升沿才解锁，人一直待在车边（含车内手动锁车静默期到期）不再触发。
     */
    public static final String PREF_UNLOCK_ARMED = "auto_unlock_armed";

    private ScheduledExecutorService exec;
    /** 当前已排定的检测间隔（秒）：间隔变化时才重排定时器，避免被扫描唤醒反复重启打断在途链路。 */
    private volatile long loopIntervalSec = 0;
    /** 显式 ACTION_STOP 停止：onDestroy 不得再自启恢复。 */
    private volatile boolean stopRequested = false;
    /** 合并扫描命中触发的即时复核（最多排队一个）。 */
    private final java.util.concurrent.atomic.AtomicBoolean checkQueued =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    /** 决定「暂不上锁」后的复核节流（避免车远离后每轮都请求云端车况）。 */
    private static final long AUTO_LOCK_RECHECK_MS = 120_000L;
    public static final String PREF_AUTO_LOCK_SKIP = "auto_lock_skip_at";
    /** 上锁失败后的短重试间隔：绝不沿用成功场景的长冷却，否则一次失败等于一段时间内彻底不锁。 */
    private static final long AUTO_LOCK_RETRY_MS = 60_000L;
    /** 发动机状态缓存（1 运行 / 0 熄火 / -1 未知）：运行中一律不下发解锁与上锁。 */
    public static final String PREF_ENGINE_STATE = "engine_state_cached";
    public static final String PREF_ENGINE_STATE_AT = "engine_state_cached_at";
    /** 最后一次「确认车在场」的时间戳：离车判定不能只挂 GATT 断开，链路假死时靠它兜底。 */
    public static final String PREF_LAST_SEEN = "near_last_seen_at";
    /** 后台唤醒被 Android 12+ 限制时的记录（诊断页展示 + 兜底链已启用的证据）。 */
    public static final String PREF_WAKE_BLOCKED_AT = "auto_wake_blocked_at";
    public static final String PREF_WAKE_BLOCKED_MSG = "auto_wake_blocked_msg";
    /** 系统静默扫描命中时间/信号强度：Receiver 写入，checkOnce 快路径直接用来判定距离（免去 2.2s 扫描）。 */
    public static final String PREF_BG_HIT_AT = "bg_hit_at";
    public static final String PREF_BG_HIT_RSSI = "bg_hit_rssi";
    /** 守护闹钟最近一次注册时间（诊断用）。 */
    public static final String PREF_GUARD_AT = "guard_at";
    /** 守护闹钟动作：每 15 分钟自检一次服务是否存活（被系统回收/划掉后自动恢复）。 */
    public static final String ACTION_GUARD = "com.suixing.carctrl.action.NEAR_UNLOCK_GUARD";
    /** 离车复核动作：最后一次收到车广播 90 秒后触发一次检测（未发现车则走离车自动上锁判定）。 */
    public static final String ACTION_AWAY = "com.suixing.carctrl.action.NEAR_UNLOCK_AWAY";
    /** 守护闹钟周期。 */
    private static final long GUARD_INTERVAL_MS = 15 * 60 * 1000L;
    /** 离车复核延迟（最后一次收到车广播后）。 */
    public static final long AWAY_RECHECK_MS = 90 * 1000L;

    /**
     * 启动近车服务。返回 false 表示 Android 12+ 后台启动前台服务被系统拒绝
     * （ForegroundServiceStartNotAllowedException），调用方应转 wakeFallback()。
     */
    public static boolean start(Context ctx) {
        try {
            Intent it = new Intent(ctx, NearUnlockService.class).setAction(ACTION_START);
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(it);
            else ctx.startService(it);
            return true;
        } catch (Throwable t) {
            SxLog.e(TAG, "start failed", t);
            return false;
        }
    }

    /**
     * 后台唤醒兜底已停用（回退应用直连模式，不再使用系统托管 GATT / 精确闹钟 / 通知拉起）。
     * 保留方法仅用于兼容旧调用。
     */
    public static void wakeFallback(Context ctx) {
        SxLog.i(TAG, "wakeFallback 已停用：当前为应用直连模式，由前台服务按间隔主动扫描");
    }

    private static int piFlags() {
        return Build.VERSION.SDK_INT >= 23
                ? (PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE)
                : PendingIntent.FLAG_UPDATE_CURRENT;
    }

    /**
     * 安排一次自启恢复：延迟 delayMs 后用 AlarmManager 拉起前台服务。
     * 应用已加入电池白名单时属于 Android 12+ 后台启动 FGS 的豁免场景；
     * 同时静默扫描（系统蓝牙栈托管）与 START_STICKY 也会各自尝试拉起，多重保险。
     */
    /** 自启恢复闹钟已停用（回退应用直连模式）。保留方法仅用于兼容旧调用。 */
    public static void scheduleRevive(Context ctx, long delayMs) {
        SxLog.i(TAG, "scheduleRevive 已停用（应用直连模式）");
    }

    /**
     * 离车复核：每次收到车辆广播后重置为「最后一次命中 + 90 秒」。
     * 人带手机离开、广播消失后到点触发一次检测：若此时未发现车辆 → 走 maybeAutoLock（熄火且未落锁才锁）。
     */
    /** 离车复核闹钟已停用（回退应用直连模式）。保留方法仅用于兼容旧调用。 */
    public static void scheduleAwayCheck(Context ctx, long delayMs) {
        SxLog.i(TAG, "scheduleAwayCheck 已停用（应用直连模式）");
    }

    /**
     * 守护闹钟：每 15 分钟自检一次服务是否存活，被系统回收/被划掉后由它重新拉起。
     * 这是「后台一直存活」的最后一道保险。用 setAndAllowWhileIdle（非精确）——
     * 不走精确闹钟通道，不需要 SCHEDULE_EXACT_ALARM 特殊权限，Doze 下同样能唤醒。
     */
    public static void scheduleGuard(Context ctx) {
        try {
            AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            PendingIntent g = PendingIntent.getForegroundService(ctx, 4312,
                    new Intent(ctx, NearUnlockService.class).setAction(ACTION_GUARD), piFlags());
            long at = System.currentTimeMillis() + GUARD_INTERVAL_MS;
            if (Build.VERSION.SDK_INT >= 23) am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, g);
            else am.set(AlarmManager.RTC_WAKEUP, at, g);
            ctx.getSharedPreferences("dk_vkey", Context.MODE_PRIVATE).edit()
                    .putLong(PREF_GUARD_AT, at).apply();
            SxLog.i(TAG, "守护闹钟已排定：" + (GUARD_INTERVAL_MS / 60000) + " 分钟后自检");
        } catch (Throwable t) {
            SxLog.w(TAG, "scheduleGuard failed: " + t);
        }
    }

    /** 开关全部关闭时撤销所有后台闹钟，确保「关闭即彻底停止后台」。 */
    public static void cancelAlarms(Context ctx) {
        try {
            AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            PendingIntent g = PendingIntent.getForegroundService(ctx, 4312,
                    new Intent(ctx, NearUnlockService.class).setAction(ACTION_GUARD), piFlags());
            am.cancel(g);
            PendingIntent a = PendingIntent.getForegroundService(ctx, 4311,
                    new Intent(ctx, NearUnlockService.class).setAction(ACTION_AWAY), piFlags());
            am.cancel(a);
            PendingIntent r = PendingIntent.getForegroundService(ctx, 4310,
                    new Intent(ctx, NearUnlockService.class).setAction(ACTION_START), piFlags());
            am.cancel(r);
            ctx.getSharedPreferences("dk_vkey", Context.MODE_PRIVATE).edit()
                    .remove(PREF_GUARD_AT).remove(PREF_BG_HIT_AT).apply();
        } catch (Throwable ignored) { SxLog.quiet("NearUnlockService", ignored); }
    }

    public static void stop(Context ctx) {
        try {
            // 只停服务，不改任何开关偏好——两个开关互不联动
            ctx.stopService(new Intent(ctx, NearUnlockService.class));
        } catch (Throwable ignored) { SxLog.quiet("NearUnlockService", ignored); }
    }

    /** 用户可自定义的后台扫描间隔（15s~24h），默认 60s。 */
    public static long intervalSec(Context ctx) {
        try {
            long v = ctx.getSharedPreferences("dk_vkey", Context.MODE_PRIVATE)
                    .getLong(PREF_INTERVAL_SEC, DEFAULT_INTERVAL_SEC);
            return v < 15 ? 15 : Math.min(v, 86400L);
        } catch (Throwable t) {
            return DEFAULT_INTERVAL_SEC;
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null && Build.VERSION.SDK_INT >= 26) {
                NotificationChannel ch = new NotificationChannel(CHANNEL, "近车自动解锁",
                        NotificationManager.IMPORTANCE_LOW);
                ch.setShowBadge(false);
                nm.createNotificationChannel(ch);
            }
        } catch (Throwable ignored) { SxLog.quiet("NearUnlockService", ignored); }
        // 启动即把已知车机地址交给系统做后台定向扫描，进程被清理也能在车机出现时被拉起
        try {
            java.util.List<String> macs = BleScanner.knownMacs(this);
            if (macs != null && !macs.isEmpty()) NearbyScanService.register(this, macs.get(0));
        } catch (Throwable ignored) { SxLog.quiet("NearUnlockService", ignored); }
        // 解锁待发标志恢复：进程重启本身不算一次「到达」，否则人在车里锁着门、进程被系统重启后
        // 会补一次自动解锁；只有真正走远 / 链路断开重连后才重新允许。
        // 首次安装（没有这个键）按允许处理，保证第一次靠近就能解锁。
        try {
            SharedPreferences sp0 = prefs();
            unlockArmed = !sp0.contains(PREF_UNLOCK_ARMED);
            sp0.edit().putBoolean(PREF_UNLOCK_ARMED, unlockArmed).apply();
            trackedLockState = sp0.getInt(PREF_LOCK_SEEN, -2);
        } catch (Throwable ignored) { SxLog.quiet("NearUnlockService", ignored); }
        // 冷启动宽限：进程刚起来时内存里没有任何「刚在场」的证据，PREF_LAST_SEEN 可能是几小时前，
        // 直接走 awayGate 会把人正坐着的车当成「已离车」而上锁。首轮先记一次在场，争取一个观察窗口。
        try {
            long seen = prefs().getLong(PREF_LAST_SEEN, 0L);
            long now = System.currentTimeMillis();
            if (seen <= 0L || now - seen > LINK_AWAY_MS) noteSeen(now);
        } catch (Throwable ignored) { SxLog.quiet("NearUnlockService", ignored); }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            // 绝不在这里改开关偏好：两个开关互不联动，用户关掉的开关不能被服务重新打开
            stopRequested = true;
            loopIntervalSec = 0;
            shutdown();
            BleBackgroundScan.stop(this);
            cancelAlarms(this);
            try { stopForeground(true); } catch (Throwable ignored) { SxLog.quiet("NearUnlockService", ignored); }
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_GUARD.equals(action)) {
            // 守护自检：先排下一次，再判断循环是否还活着
            scheduleGuard(this);
            if (exec != null && !exec.isShutdown()) {
                SxLog.i(TAG, "守护自检：服务存活，循环在跑");
                return START_STICKY;
            }
            SxLog.w(TAG, "守护自检：循环已停，重新拉起");
            // 不 return，往下走正常启动流程
        }
        boolean near = prefs().getBoolean(PREF_ENABLED, false);
        boolean lock = prefs().getBoolean(PREF_AUTO_LOCK, false);
        boolean win = autoWindowOn(prefs());
        // 三个开关都关闭：立即结束服务，后台完全停止，绝不自动运行
        if (!near && !lock && !win) {
            loopIntervalSec = 0;
            shutdown();
            BleBackgroundScan.stop(this);
            cancelAlarms(this);
            try { stopForeground(true); } catch (Throwable ignored) { SxLog.quiet("NearUnlockService", ignored); }
            stopSelf();
            return START_NOT_STICKY;
        }
        try {
            String title;
            if (near && lock && win) title = "近车解锁 · 离车上锁 · 离车关窗";
            else if (near && lock) title = "近车解锁 · 离车上锁";
            else if (lock) title = win ? "离车自动上锁 · 关窗运行中" : "离车自动上锁运行中";
            else if (near) title = win ? "近车自动解锁 · 离车关窗" : "近车自动解锁运行中";
            else title = "离车自动关窗运行中";
            String text;
            if (near) {
                text = "熄火时：约 1~2 米自动解锁"
                        + (lock && win ? "，离开 90 秒未落锁自动上锁并关窗"
                        : lock ? "，离开 90 秒未落锁自动上锁（不关窗）"
                        : win ? "，离开 90 秒自动关窗（不上锁）" : "")
                        + "；发动机运行中不动作";
            } else if (lock && win) {
                text = "熄火且离开车辆 90 秒未落锁时自动上锁并关窗；发动机运行中不动作";
            } else if (lock) {
                text = "熄火且离开车辆 90 秒未落锁时自动上锁（不关窗）；发动机运行中不动作";
            } else {
                text = "熄火且离开车辆 90 秒后，有窗开着自动关窗（不上锁）；发动机运行中不动作";
            }
            Notification n = buildNotification(title, text);
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            } else {
                startForeground(NOTIF_ID, n);
            }
        } catch (Throwable t) {
            SxLog.w(TAG, "startForeground failed: " + t);
        }
        long sec = intervalSec(this);
        SxLog.i(TAG, "onStartCommand（应用直连模式） action=" + action + " near=" + near + " lock=" + lock + " sec=" + sec);
        // 清理旧版本遗留的系统级静默扫描注册；守护闹钟改为排定而非取消（后台必须能自己回来）
        try { BleBackgroundScan.stop(this); } catch (Throwable ignored) { SxLog.quiet("NearUnlockService", ignored); }
        scheduleGuard(this);
        // 服务已在运行（小组件触发 / 通知点击 / 用户回前台）：不重置定时器、不打断在途蓝牙链路，
        // 只补排一次即时探测（合并排队），否则用户点了「开启」要等下一轮 30 秒才见动静。
        if (exec != null && !exec.isShutdown() && loopIntervalSec == sec) {
            scheduleImmediateCheck();
            // START_STICKY：进程被系统回收后由系统重建服务，长效连接不至于静默消失
            return START_STICKY;
        }
        startLoop();
        return START_STICKY;
    }

    private Notification buildNotification(String title, String text) {
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) b = new Notification.Builder(this, CHANNEL);
        else b = new Notification.Builder(this);
        return b.setContentTitle(title)
                .setContentText(text)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setOngoing(true)
                .build();
    }

    private SharedPreferences prefs() {
        return getSharedPreferences("dk_vkey", Context.MODE_PRIVATE);
    }

    private synchronized void startLoop() {
        shutdown();
        long sec = intervalSec(this);
        loopIntervalSec = sec;
        ScheduledThreadPoolExecutor s = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, "near-unlock");
            t.setDaemon(true);
            return t;
        });
        s.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        exec = s;
        // 改为「自续期」循环：长效连接时 1~2 秒一轮，探测失败按退避拉长，
        // 不能再用固定 60 秒间隔（那样链路断了要等一分钟才知道）。
        probeBackoffIdx = 0;
        final long gen = ++loopGen;
        s.schedule(() -> linkTick(gen), 0, TimeUnit.MILLISECONDS);
    }

    private void scheduleNext(long delayMs, long gen) {
        final ScheduledExecutorService e = exec;
        if (e == null || e.isShutdown() || gen != loopGen) return;
        try {
            e.schedule(() -> linkTick(gen), Math.max(300L, delayMs), TimeUnit.MILLISECONDS);
        } catch (Throwable ignored) { SxLog.quiet("NearUnlockService", ignored); }
    }

    /** 立即补一次探测（不参与自续期，避免服务被重复启动时多出一条并行轮询链）。 */
    private void scheduleImmediateCheck() {
        final ScheduledExecutorService e = exec;
        if (e == null || e.isShutdown()) return;
        if (!checkQueued.compareAndSet(false, true)) return;
        try {
            probeBackoffIdx = 0; // 立即补一次直连探测，并从最短退避重新计数
            e.schedule(() -> {
                checkQueued.set(false);
                if (loopGen <= 0) return;
                try {
                    linkTickInner();
                } catch (Throwable t) {
                    SxLog.w(TAG, "immediate check failed", t);
                }
            }, 0, TimeUnit.MILLISECONDS);
        } catch (Throwable t) {
            checkQueued.set(false);
        }
    }

    private synchronized void shutdown() {
        loopGen++; // 让在途的自续期链失效，防止重启后两条链并存
        if (exec != null) {
            try {
                exec.shutdownNow();
            } catch (Throwable ignored) { SxLog.quiet("NearUnlockService", ignored); }
            exec = null;
        }
    }

    // ==================== 长效连接（广播 RSSI 判在场 + 绑定地址直连） ====================
    /** 长效连接状态：linked 已连接 / probing 探测中 / paused 权限或蓝牙不可用。 */
    public static final String PREF_LINK_STATE = "link_state";
    public static final String PREF_LINK_AT = "link_at";
    public static final String PREF_LINK_RSSI = "link_rssi";
    public static final String PREF_LINK_MSG = "link_msg";
    public static final String PREF_LINK_SINCE = "link_since";
    public static final String PREF_LINK_CONNECTS = "link_connects";
    public static final String PREF_LINK_DROPS = "link_drops";
    public static final String PREF_LINK_EVENTS = "link_events";

    /** 链路已建立时的 RSSI 轮询间隔（顺带探活，几乎不耗电）。 */
    private static final long LINK_POLL_MS = 2000L;
    /** 单次直连预算：超时即认为不在场。 */
    private static final long LINK_CONNECT_BUDGET_MS = 7000L;
    /** 近距离需持续这么久才解锁，避免只是从车旁走过。 */
    private static final long LINK_NEAR_HOLD_MS = 3000L;
    /** 断开后的探测退避序列（毫秒），到顶后固定 30 秒一轮。 */
    private static final long[] PROBE_BACKOFF_MS = {3000L, 5000L, 8000L, 12000L, 18000L, 25000L, 30000L};
    /** 断开多久判定为离车，触发自动上锁判定。 */
    private static final long LINK_AWAY_MS = 90_000L;
    /**
     * 链路断开多久才算「真的离开」并重新允许自动解锁。
     * 车里信号抖动 3~5 秒就断一次的链路不算到达事件，否则人坐在锁着的车里会被反复解锁。
     */
    private static final long LINK_ARM_MIN_AWAY_MS = 60_000L;
    /** 弱信号阈值：链路还挂着但信号低于它，视为「已不在车旁」——防 GATT 假死（没断、人已走）。 */
    private static final int LINK_WEAK_RSSI = -88;
    /** WiFi 强信号（在家里/公司固定点）时不主动探测，省掉无意义的车机唤醒。 */
    private static final int WIFI_HOME_RSSI = -70;
    /** WiFi 信号弱于此值即认为「要出门了」，立刻恢复正常探测。 */
    private static final int WIFI_LEAVE_RSSI = -77;
    /** 暂停探测期间，若车就在旁边（车库等）仍维持链路，保证自动解锁可用。 */
    private static final int WIFI_KEEP_LINK_RSSI = -80;

    private boolean wifiHome = false;
    private int wifiRssi = Integer.MIN_VALUE;
    private int lastLinkRssi = Integer.MIN_VALUE;

    /**
     * 采样 WiFi：连着一个信号不错的 WiFi 就暂停探测；信号变弱（准备出门）或断开 WiFi 立即恢复。
     * 读不到 RSSI（无定位权限等）时不介入，避免误把所有场景都当成「在家」而失去自动解锁。
     */
    private void sampleWifi() {
        try {
            android.net.wifi.WifiManager wm =
                    (android.net.wifi.WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm == null) { wifiHome = false; wifiRssi = Integer.MIN_VALUE; return; }
            android.net.wifi.WifiInfo info = wm.getConnectionInfo();
            if (info == null || info.getNetworkId() < 0) {
                wifiHome = false;
                wifiRssi = Integer.MIN_VALUE;
                return;
            }
            int r = info.getRssi();
            if (r == 0 || r <= -120) { // 读不到有效值：不介入
                wifiHome = false;
                wifiRssi = Integer.MIN_VALUE;
                return;
            }
            wifiRssi = r;
            // 迟滞：已判定在家要弱到 WIFI_LEAVE_RSSI 才解除；未判定在家要强到 WIFI_HOME_RSSI 才进入
            if (wifiHome) {
                if (r < WIFI_LEAVE_RSSI) wifiHome = false;
            } else if (r >= WIFI_HOME_RSSI) {
                wifiHome = true;
            }
        } catch (Throwable ignored) {
            wifiHome = false;
            wifiRssi = Integer.MIN_VALUE;
        }
    }

    /** 自适应轮询：越近越快（解锁灵敏），越远越慢（省电）；信号明显变强说明正在靠近，立即提速。 */
    private long pollIntervalFor(int rssi) {
        long base;
        if (rssi >= -75) base = 2000L;
        else if (rssi >= -85) base = 4000L;
        else base = 10_000L;
        boolean approaching = lastLinkRssi != Integer.MIN_VALUE && rssi >= lastLinkRssi + 5;
        lastLinkRssi = rssi;
        if (approaching && base > 2000L) return 2000L;
        return base;
    }

    private int probeBackoffIdx = 0;
    /** 连续认证被拒次数：连续失败说明钥匙/证书在车机侧已失效，需重下发并放慢重试，避免车机反复报「蓝牙钥匙异常」。 */
    private int authFailStreak = 0;
    private long lastReprovisionAt = 0L;
    /** 上一次「按广播地址试连」的时间：尚无绑定地址时用来节流，避免每轮都发连接请求。 */
    private long lastRadioProbeAt = 0L;
    /** 自续期链的代数：每次 startLoop/shutdown 递增，旧链跑完发现自己已过期就不再续期，避免出现两条并行轮询。 */
    private long loopGen = 0L;
    private long linkUpAt = 0L;
    private long linkLostAt = 0L;
    private long nearSince = 0L;
    private String lastNotifText = "";
    private String lastNotifTitle = "";
    private long lastNotifAt = 0L;
    /** 通知最小重建间隔：距离文案 1 米级抖动不重建通知（状态变化不受此限）。 */
    private static final long NOTIF_MIN_INTERVAL_MS = 10_000L;
    /** 自动上锁流程是否在跑：整段判定 + 下发放在独立线程，避免阻塞 2 秒一轮的 RSSI 轮询。 */
    private volatile boolean autoLockRunning = false;
    /** 解锁待发标志的内存镜像（默认允许一次）：只在状态翻转时落盘，不每轮读 prefs。 */
    private boolean unlockArmed = true;
    /** 状态 / 链路落盘的节流记录：文案没变、信号没明显变化就不写盘，省掉每 2 秒一轮的 SharedPreferences 写。 */
    private long lastStateWriteAt = 0L;
    private int lastStateRssi = Integer.MIN_VALUE;
    private String lastStateMsg = "";
    private long lastLinkWriteAt = 0L;
    private int lastLinkRssiSaved = Integer.MIN_VALUE;
    private String lastLinkMsg = "";
    private String lastLinkStateName = "";
    /** 最近观察到的锁态（内存镜像，用于判断「0→1 手动上锁」这类跳变，避免每轮写盘）。 */
    private int trackedLockState = -2;
    /** 「已解锁不再下发」计数节流：每 60 秒最多自增一次。 */
    private long lastSkipCountAt = 0L;

    /** 自续期循环：跑完一轮再决定下一轮的间隔，长效连接 2 秒一轮，探测失败按退避拉长。 */
    private void linkTick(long gen) {
        if (gen != loopGen) return; // 旧链：已被 startLoop/shutdown 作废
        long next = 5000L;
        try {
            next = linkTickInner();
        } catch (Throwable t) {
            SxLog.w(TAG, "linkTick failed", t);
            appendLinkEvent("检测异常 " + t);
            next = 8000L;
        } finally {
            scheduleNext(next, gen);
        }
    }

    private long linkTickInner() {
        final SharedPreferences sp = prefs();
        final boolean nearEnabled = sp.getBoolean(PREF_ENABLED, false);
        final boolean lockEnabled = sp.getBoolean(PREF_AUTO_LOCK, false);
        final boolean windowEnabled = autoWindowOn(sp);
        if (!nearEnabled && !lockEnabled && !windowEnabled) {
            loopIntervalSec = 0;
            shutdown();
            BleBackgroundScan.stop(this);
            cancelAlarms(this);
            try { stopForeground(true); } catch (Throwable ignored) { SxLog.quiet("NearUnlockService", ignored); }
            stopSelf();
            return 60_000L;
        }
        long now = System.currentTimeMillis();
        if (!BlePermissions.hasAll(this) || !BlePermissions.adapterEnabled(this)) {
            try { BleBridge.sharedEngine(this).release(); } catch (Throwable ignored) { SxLog.quiet("NearUnlockService", ignored); }
            saveLinkState("paused", 0, "权限或蓝牙未就绪");
            // 关掉蓝牙/收回权限不等于人已离车：必须和链路断开一样先过 90 秒离车判定
            maybeAutoLockIfAway(now, "权限或蓝牙未就绪");
            return 10_000L;
        }
        BleEngine engine = BleBridge.sharedEngine(this);
        // 离车兜底：先判一次再让路。后面任何分支（让路、未解锁、WiFi 省电、权限停顿）提前 return，
        // 都不会漏掉上锁判定——这是「链路假死也不至于永不落锁」的唯一保险。
        // 上锁或关窗任一开着都要跑离车兜底：只开「自动关窗」时同样靠它触发
        awayGate(now, engine, lockEnabled || windowEnabled);
        tickUnlockArm(now, engine);
        if (engine.isBusy()) {
            return 1500L; // 手动控车/建链优先，后台让路
        }
        // 开机后用户还没解锁时，钥匙材料仍处于加密状态：此时反复连接会让车机收到无效认证，
        // 表现为车端提示「蓝牙钥匙异常」，因此等解锁后再建链。
        if (!userUnlocked()) {
            saveLinkState("paused", 0, "设备未解锁，暂不连接车辆");
            return 15_000L;
        }

        // WiFi 省电：在家里/公司连着一个信号不错的 WiFi 时不主动探测；
        // 但若车就在身边（车库车位，RSSI 够强）则维持链路，自动解锁照常工作。
        sampleWifi();
        if (wifiHome) {
            boolean keep = false;
            if (engine.isLinked()) {
                int r = engine.pingLink(1200);
                keep = r != Integer.MIN_VALUE && r >= WIFI_KEEP_LINK_RSSI;
                if (keep) {
                    // 车就在身边（车库/车位）：这条省电分支也必须刷新在场时间戳与链路信号，
                    // 否则离车兜底会拿不到「人还在车边」的证据，把车里坐着的人误判成已离车。
                    lastLinkRssi = r;
                    if (r >= LINK_WEAK_RSSI) noteSeen(now);
                }
                if (!keep) engine.release();
            }
            if (!keep) {
                // 在家不再完全停摆：车停自家车位/院子时，人走到车边 WiFi 往往还很强，
                // 旧逻辑会一直暂停探测，表现为「走近车辆始终不解锁」。这里先短扫一次，
                // 只要车就在旁边且信号够强，就落回正常流程建链解锁。
                List<String> learnedHome = BleScanner.knownMacs(this);
                List<BleScanner.Hit> hitsHome = learnedHome.isEmpty()
                        ? BleScanner.discoverVehicles(this, 6000L, s -> SxLog.i(TAG, s))
                        : BleScanner.scanByMacs(this, learnedHome, 2500L, s -> SxLog.i(TAG, s));
                BleScanner.Hit hitHome = BleScanner.pickVehicle(this, hitsHome);
                // 还没绑定过地址（新装/清过数据）时，只要能扫到车机广播就落回正常流程去试连，
                // 否则人在家、车在楼下这种最常见的情况永远走不到「发现地址」这一步。
                int homeKeep = learnedHome.isEmpty() ? -95 : WIFI_KEEP_LINK_RSSI;
                if (hitHome == null || hitHome.rssi < homeKeep) {
                    // 车确实不在身边：只暂停探测，绝不能被离车兜底当成「已离车」去下发上锁
                    noteSeen(now);
                    lastLinkRssi = Integer.MIN_VALUE;
                    saveLinkState("paused", 0, "已连 WiFi（" + wifiRssi
                            + " dBm）且附近未发现车辆，暂停探测；WiFi 变弱、断开或靠近车辆即恢复");
                    return 30_000L;
                }
                appendLinkEvent("WiFi 在连但发现车辆在旁（" + hitHome.rssi + " dBm），恢复正常探测");
            }
        }

        // 1) 链路还在：读 RSSI 判距离（同时探活）
        if (engine.isLinked()) {
            int rssi = engine.pingLink(1200);
            if (rssi == Integer.MIN_VALUE) {
                onLinkLost(now, "链路已断开");
                return 1200L;
            }
            if (linkUpAt == 0L) {
                linkUpAt = now;
                sp.edit().putLong(PREF_LINK_SINCE, now).apply();
                // 只有「断开 ≥60 秒又连上」才算一次新的到达；3~5 秒的断链重连是人还在车里，
                // 不能重新上膛，否则车内被锁门后信号一抖就会被自动解锁
                if (linkLostAt > 0L && now - linkLostAt >= LINK_ARM_MIN_AWAY_MS) armUnlock();
            }
            if (rssi >= LINK_WEAK_RSSI) noteSeen(now); // 信号够强才算确认在场，弱到不可用即停止刷新
            handleLinkedRssi(engine, rssi, nearEnabled);
            // 保持链路期间按标准节奏发心跳帧，避免车机 MCU 侧把会话判空闲
            engine.heartbeatIfDue();
            saveLinkState("linked", rssi, null);
            return pollIntervalFor(rssi);
        }

        // 2) 未连接：按记住的地址主动直连，连上即说明人在车旁
        DigitalKeyMaterial m = autoKey();
        if (m == null) {
            saveLinkState("paused", 0, "数字钥匙不可用，无法建立长效连接");
            return 20_000L;
        }
        String mac = engine.learnedMac();
        if (mac == null) {
            // 从未绑定过车机地址：先用扫描发现一次，认证成功后地址入池，之后永久走直连
            saveLinkState("probing", 0, "尚未绑定车机地址，扫描发现中");
            checkOnce();
            return 8000L;
        }
        saveLinkState("probing", 0, "正在直连 " + mac);
        if (engine.connectDirect(m, mac, LINK_CONNECT_BUDGET_MS)) {
            probeBackoffIdx = 0;
            authFailStreak = 0;
            linkUpAt = System.currentTimeMillis();
            linkLostAt = 0L;
            sp.edit().putLong(PREF_LINK_SINCE, linkUpAt)
                    .putInt(PREF_LINK_CONNECTS, sp.getInt(PREF_LINK_CONNECTS, 0) + 1).apply();
            appendLinkEvent("已建立长效连接 " + mac);
            int rssi = engine.pingLink(1000);
            if (rssi == Integer.MIN_VALUE || rssi >= LINK_WEAK_RSSI) {
                noteSeen(System.currentTimeMillis()); // 刚建链先记为在场，避免建链瞬间被误判离车
            }
            if (rssi != Integer.MIN_VALUE) handleLinkedRssi(engine, rssi, nearEnabled);
            saveLinkState("linked", rssi == Integer.MIN_VALUE ? 0 : rssi, null);
            return 1000L;
        }
        String err = engine.lastError() == null ? "" : engine.lastError();
        onLinkLost(System.currentTimeMillis(), err);
        // 认证被拒（无证书 / 状态不符 / 条件不满足等标准拒绝）属于钥匙在车机侧失效，
        // 与链路无关：连续 3 次就重新下发钥匙，并把重试放慢到 60 秒，避免车机反复弹提示。
        if (err.contains("认证被拒") || err.contains("6A88") || err.contains("证书") || err.contains("无应答 code=0x")) {
            authFailStreak++;
        } else {
            authFailStreak = 0;
        }
        if (authFailStreak >= 3) {
            maybeReprovisionKey();
            saveLinkState("failed", 0, "车机拒绝认证（" + err + "），已尝试重新下发钥匙，60 秒后重试");
            return 60_000L;
        }
        long delay = PROBE_BACKOFF_MS[Math.min(probeBackoffIdx, PROBE_BACKOFF_MS.length - 1)];
        probeBackoffIdx++;
        // 用的是「广播地址」这种一次性目标：车机轮换地址后旧地址必然连不上，
        // 这里立刻丢掉它并重新扫描，下一次拿到的就是车机当前在用的地址。
        if (BleScanner.isUnresolvedAddress(mac)) {
            engine.setTargetMac(null);
            saveLinkState("probing", 0, "车机广播地址已轮换，重新扫描发现中");
            return 3000L;
        }
        return delay;
    }

    /**
     * 还没有任何已学地址时的连通性探测：广播里那个地址就是车机此刻实际在用的地址，
     * 按它建一次链（只做到 GATT + SELECT AID，不需要钥匙材料），确认这个地址能不能直连。
     * 一分钟最多一次，避免反复发连接请求。
     */
    private void tryRadioProbe(BleEngine engine, BleScanner.Hit hit) {
        if (engine == null || hit == null || hit.address == null) return;
        long now = System.currentTimeMillis();
        if (now - lastRadioProbeAt < 60_000L) return;
        lastRadioProbeAt = now;
        String addr = hit.address.toUpperCase(java.util.Locale.ROOT);
        engine.setTargetMac(addr);
        boolean ok = engine.preconnectNoKey(7000L);
        SxLog.i(TAG, "按广播地址试连 " + SxLog.mac(addr) + " RSSI=" + hit.rssi
                + " => " + (ok ? "可直连" : "连不上 " + engine.lastError()));
        if (!ok) engine.release();
    }

    /** 设备是否已解锁：未解锁时 Keystore/钥匙材料不可用，不适合发起认证。 */
    private boolean userUnlocked() {
        try {
            android.os.UserManager um = (android.os.UserManager) getSystemService(Context.USER_SERVICE);
            return um == null || um.isUserUnlocked();
        } catch (Throwable t) {
            return true;
        }
    }

    /** 认证连续被拒时重新从云端下发钥匙（每小时最多一次，避免频繁请求）。 */
    private void maybeReprovisionKey() {
        long now = System.currentTimeMillis();
        if (now - lastReprovisionAt < 3_600_000L) return;
        lastReprovisionAt = now;
        final Context app = getApplicationContext();
        appendLinkEvent("车机拒绝认证，尝试重新下发数字钥匙");
        com.suixing.carctrl.SxTask.run("carctrl-key-recover", () -> {
            try {
                org.json.JSONObject r = BleBridge.ensureKey(app, true);
                boolean ok = r != null && r.optBoolean("ok");
                appendLinkEvent("钥匙重新下发：" + (ok ? "成功" : ("失败 " + (r == null ? "" : r.optString("msg", "")))));
            } catch (Throwable t) {
                appendLinkEvent("钥匙重新下发异常 " + t);
            }
        });
    }

    /**
     * 读一份车况快照：`LOCK_STATE_TTL_MS` 内直接复用上一份，锁态 / 发动机 / 车窗 / 上锁前复核共用这一份。
     * 以前锁态和发动机状态各读一次云端、上锁前的安全闸又读一次，一次判定要打三遍车况接口，
     * 既慢又反复唤醒 T-BOX；现在一次判定最多读一次。
     *
     * @param force true=忽略缓存强制读云端（上锁判定、上锁成功后的复核用）
     * @param wake  true=先唤醒休眠 T-BOX 再读，拿到的才是刚发生的状态（仅上锁成功后复核用）
     */
    private JSONObject carSnapshot(long now, boolean force, boolean wake) {
        SharedPreferences sp = prefs();
        if (!force && now - sp.getLong(PREF_CAR_SNAP_AT, 0L) < LOCK_STATE_TTL_MS) {
            String s = sp.getString(PREF_CAR_SNAP, "");
            if (!s.isEmpty()) {
                try {
                    JSONObject c = new JSONObject(s);
                    if (c.length() > 0) return c;
                } catch (Throwable ignored) { SxLog.quiet(TAG, ignored); }
            }
        }
        try {
            com.suixing.carctrl.ApiBridge api = new com.suixing.carctrl.ApiBridge(this, 8000);
            JSONObject req = new JSONObject();
            if (wake) req.put("wake", true);
            JSONObject out = new JSONObject(api.dispatch("status", req));
            JSONObject car = out.optJSONObject("carStatus");
            if (car != null && car.length() > 0) {
                sp.edit().putString(PREF_CAR_SNAP, car.toString())
                        .putLong(PREF_CAR_SNAP_AT, System.currentTimeMillis()).apply();
                return car;
            }
        } catch (Throwable t) {
            SxLog.w(TAG, "车况快照读取失败", t);
        }
        return null;
    }

    /**
     * 取当前车辆锁状态（1 已上锁 / 0 已解锁 / -1 未知）。
     * 优先用 {@link #LOCK_STATE_TTL_MS} 内的缓存，过期才走共用快照读云端。
     */
    private int lockStateNow(long now) {
        SharedPreferences sp = prefs();
        long at = sp.getLong(PREF_LOCK_STATE_AT, 0L);
        int cached = sp.getInt(PREF_LOCK_STATE, -1);
        if (at > 0L && now - at < LOCK_STATE_TTL_MS) return cached;
        JSONObject car = carSnapshot(now, false, false);
        // 三态：车门字段全缺时保持 -1（未知），不能落成 0——落成 0 会让「已解锁不再下发」把自动解锁整段挡掉
        int state = car == null ? -1 : com.suixing.carctrl.CarState.lockState(car);
        SxLog.i(TAG, "锁状态查询 locked=" + state + " " + com.suixing.carctrl.CarState.brief(car));
        sp.edit().putInt(PREF_LOCK_STATE, state).putLong(PREF_LOCK_STATE_AT, now).apply();
        return state;
    }

    /**
     * 取当前发动机状态（1 运行 / 0 熄火 / -1 未知）。
     * 发动机运行中绝不下发解锁，也绝不下发上锁——这是最高优先级的一道闸。
     * 与锁状态共用同一份车况快照（见 {@link #carSnapshot}），同一次判定只读一次云端。
     */
    private int engineStateNow(long now) {
        SharedPreferences sp = prefs();
        long at = sp.getLong(PREF_ENGINE_STATE_AT, 0L);
        int cached = sp.getInt(PREF_ENGINE_STATE, -1);
        if (at > 0L && now - at < LOCK_STATE_TTL_MS) return cached;
        JSONObject car = carSnapshot(now, false, false);
        int state = car == null ? -1 : com.suixing.carctrl.CarState.engineState(car);
        SxLog.i(TAG, "发动机状态查询 engine=" + state);
        sp.edit().putInt(PREF_ENGINE_STATE, state).putLong(PREF_ENGINE_STATE_AT, now).apply();
        return state;
    }

    /** 记一次「确认车在场」：任何一次链路建立或有 RSSI 读数都要刷新，离车兜底判定全靠它。 */
    private void noteSeen(long now) {
        prefs().edit().putLong(PREF_LAST_SEEN, now).apply();
    }

    /**
     * 离车兜底判定（多信号交叉，不只看 GATT 断开）：
     * 条件 = 上锁或关窗任一开着 + 当前未保持链路 + 距最后一次确认在场 ≥ {@link #LINK_AWAY_MS}。
     * 这样即使 WiFi 省电分支、控车让路分支提前 return，或者 GATT 假死不断开，也一定会走到上锁/关窗判定。
     *
     * @param lockEnabled 自动上锁是否开（关窗开关也开时传 true，让兜底照常触发）
     */
    private void awayGate(long now, BleEngine engine, boolean lockEnabled) {
        if (!lockEnabled) return;
        // 只有「链路在 + 信号还够强」才算人在车旁；链路挂着但信号极弱（GATT 假死）要照样判离车
        boolean linkedStrong = engine != null && engine.isLinked()
                && lastLinkRssi != Integer.MIN_VALUE && lastLinkRssi >= LINK_WEAK_RSSI;
        if (linkedStrong) return;
        long lastSeen = prefs().getLong(PREF_LAST_SEEN, 0L);
        if (lastSeen <= 0L || now - lastSeen < LINK_AWAY_MS) return;
        boolean ghost = engine != null && engine.isLinked();
        maybeAutoLock(now, (ghost ? "链路未断但信号已弱到不可用，视为离车 " : "距最后一次确认在场 ")
                + ((now - lastSeen) / 1000) + " 秒");
    }

    /**
     * 只在链路真的断了足够久（{@link #LINK_ARM_MIN_AWAY_MS}）时才重新允许自动解锁。
     * 蓝牙被关、权限被收回、界面把服务重开都不刷新这个窗口——它们都不代表「人走远了」。
     */
    private void tickUnlockArm(long now, BleEngine engine) {
        if (engine != null && engine.isLinked()) return;
        if (linkLostAt <= 0L || now - linkLostAt < LINK_ARM_MIN_AWAY_MS) return;
        armUnlock();
    }

    /**
     * 「没有可用链路」类分支的上锁入口：先过 90 秒离车判定（{@link #LINK_AWAY_MS}）再走上锁判定。
     * 蓝牙关掉 / 定位权限被收回时人很可能正坐在车里，这条分支以前直接判离车，会把车里的人锁住。
     */
    private void maybeAutoLockIfAway(long now, String reason) {
        if (!prefs().getBoolean(PREF_AUTO_LOCK, false) && !autoWindowOn(prefs())) return;
        long lastSeen = prefs().getLong(PREF_LAST_SEEN, 0L);
        if (lastSeen <= 0L || now - lastSeen < LINK_AWAY_MS) return;
        maybeAutoLock(now, reason + "，" + ((now - lastSeen) / 1000) + " 秒未确认在场");
    }

    /** 记录一次「已解锁」判定：车被重新上锁或真正下发过一次解锁后要清零。 */
    private void noteUnlockSkipped(long now, int rssi, double dist) {
        SharedPreferences sp = prefs();
        // 人坐在已解锁的车里时，2 秒一轮都会走到这里：计数最多 60 秒自增一次、也不再顺延冷却，
        // 否则后台每 2 秒写两三次 SharedPreferences，长时间停在车边纯耗电
        if (now - lastSkipCountAt >= 60_000L) {
            lastSkipCountAt = now;
            int skips = sp.getInt(PREF_UNLOCK_SKIP, 0) + 1;
            sp.edit().putInt(PREF_UNLOCK_SKIP, skips).apply();
            appendLinkEvent("跳过解锁：车辆已处于解锁状态 rssi=" + rssi + "（连续 " + skips + " 次）");
        }
        saveState(now, rssi, dist, "车辆已解锁 · " + BleScanner.describe(dist) + "，不再重复下发解锁");
    }

    /** 上膛：允许下一次进入解锁距离时下发解锁（状态没变就不写盘）。 */
    private void armUnlock() {
        if (unlockArmed) return;
        unlockArmed = true;
        prefs().edit().putBoolean(PREF_UNLOCK_ARMED, true).apply();
    }

    /** 消耗掉这次「到达」事件：只有走远 / 重新建链后才重新上膛。 */
    private void disarmUnlock() {
        if (!unlockArmed) return;
        unlockArmed = false;
        prefs().edit().putBoolean(PREF_UNLOCK_ARMED, false).apply();
    }

    /**
     * 跟踪链路期间的锁态变化：观察「0 已解锁 → 1 已上锁」即判定为用户在近处手动锁车，
     * 进入 {@link #MANUAL_LOCK_SILENCE_MS} 静默期，冷却到期也不会再自动解锁。
     * 车重新解锁（锁态回到 0）时立即解除静默。
     */
    private void trackLockState(long now) {
        SharedPreferences sp = prefs();
        int st = lockStateNow(now);              // 有 LOCK_STATE_TTL_MS 缓存，不会每轮都打云端
        int prev = trackedLockState;             // 内存镜像，状态没变就不写盘
        if (st == 0) {
            long manual = sp.getLong(PREF_MANUAL_LOCK, 0L);
            if (prev == 0 && manual <= 0L) return;
            if (manual > 0L) appendLinkEvent("车辆已解锁，解除手动锁车静默");
            sp.edit().putInt(PREF_LOCK_SEEN, 0).putLong(PREF_MANUAL_LOCK, 0L)
                    .putLong(PREF_LOCK_CONFIRMED, 0L).apply();
            trackedLockState = 0;
        } else if (st == 1) {
            if (prev == 0) {
                sp.edit().putLong(PREF_MANUAL_LOCK, now).putLong(PREF_LAST_UNLOCK, now).apply();
                appendLinkEvent("检测到近处手动上锁，进入 " + (MANUAL_LOCK_SILENCE_MS / 60000) + " 分钟自动解锁静默");
            }
            if (prev != 1) {
                sp.edit().putInt(PREF_LOCK_SEEN, 1).apply();
                trackedLockState = 1;
            }
        }
    }

    /** 是否处于「近处手动上锁」静默期（静默期结束后自动失效）。 */
    private boolean manualLockSilenced(long now) {
        SharedPreferences sp = prefs();
        long at = sp.getLong(PREF_MANUAL_LOCK, 0L);
        if (at <= 0L) return false;
        if (now - at >= MANUAL_LOCK_SILENCE_MS) {
            sp.edit().putLong(PREF_MANUAL_LOCK, 0L).apply();
            return false;
        }
        return true;
    }

    /** 下发解锁前的最后一道闸：车已解锁且人就在解锁距离内 → true（本轮绝不下发）。 */
    private boolean alreadyUnlockedNearby(long now, int rssi, double dist) {
        if (lockStateNow(now) != 0) return false;
        noteUnlockSkipped(now, rssi, dist);
        return true;
    }

    /** 已连上链路时的处理：距离判定 → 持续 N 秒 → 会话续期 → 下发解锁。 */
    private void handleLinkedRssi(BleEngine engine, int rssi, boolean nearEnabled) {
        long now = System.currentTimeMillis();
        double dist = BleScanner.distanceMeters(rssi);
        if (!nearEnabled) return;
        if (rssi < BleScanner.NEAR_RSSI) {
            nearSince = 0L;
            // 走远一次＝重新上膛：下次进入解锁距离才算「重新接近」
            armUnlock();
            saveState(now, rssi, dist, "链路保持中 · " + BleScanner.describe(dist) + "，未到解锁距离");
            return;
        }
        if (nearSince == 0L) {
            nearSince = now;
            saveState(now, rssi, dist, "已接近 · " + BleScanner.describe(dist)
                    + "，持续 " + (LINK_NEAR_HOLD_MS / 1000) + " 秒后解锁");
            return;
        }
        if (now - nearSince < LINK_NEAR_HOLD_MS) return;
        SharedPreferences sp = prefs();
        long cooldown = sp.getInt(PREF_UNLOCK_SKIP, 0) >= 2 ? UNLOCK_SKIP_COOLDOWN_MS : UNLOCK_COOLDOWN_MS;
        if (now - sp.getLong(PREF_LAST_UNLOCK, 0L) < cooldown) {
            saveState(now, rssi, dist, "已在近处 · " + BleScanner.describe(dist) + "，" + (cooldown / 60000) + " 分钟内不重复解锁");
            return;
        }
        // 发动机运行中：一律不自动解锁（行驶中贴近车机、临时下车不熄火等场景都不该触发）
        if (engineStateNow(now) == com.suixing.carctrl.CarState.ENGINE_ON) {
            nearSince = 0L;
            saveState(now, rssi, dist, "发动机运行中 · " + BleScanner.describe(dist) + "，不执行自动解锁");
            return;
        }
        // 车已解锁且手机已在解锁距离内：人就在车边/车里，绝不能重复下发解锁
        trackLockState(now);
        if (manualLockSilenced(now)) {
            saveState(now, rssi, dist, "车内已手动锁车 · " + BleScanner.describe(dist) + "，静默期内不自动解锁");
            return;
        }
        if (alreadyUnlockedNearby(now, rssi, dist)) return;
        // 只有「重新接近」才解锁：人一直待在车边（含车内手动锁车静默期到期）不算到达事件，
        // 否则静默期一过就会在车里被自动解锁
        if (!unlockArmed) {
            saveState(now, rssi, dist, "已在近处 · " + BleScanner.describe(dist) + "，需重新离开再接近才解锁");
            return;
        }
        DigitalKeyMaterial m = autoKey();
        if (m == null) return;
        // 不预认证：链路在就直接下发；车机若因会话过期拒绝，execute 内部会原地补认证后重发
        engine.setTargetMac(engine.learnedMac());
        engine.updateRssi(rssi);
        boolean ok = engine.execute(m, BleEngine.Command.UNLOCK);
        nearSince = 0L;
        // 一次尝试就消耗掉这次「到达」事件：成功不必再说，失败下一轮也不再每 2 秒重试，
        // 等真正走远再靠近（或链路重连）才允许下一次
        disarmUnlock();
        if (ok) {
            sp.edit().putLong(PREF_LAST_UNLOCK, now).putInt(PREF_UNLOCK_SKIP, 0)
                    .putInt(PREF_LOCK_STATE, 0).putLong(PREF_LOCK_STATE_AT, now)
                    .putLong(PREF_MANUAL_LOCK, 0L).putInt(PREF_LOCK_SEEN, 0)
                    .putLong(PREF_LOCK_CONFIRMED, 0L).apply();
            saveState(now, rssi, dist, "已自动解锁（长效连接）");
            appendLinkEvent("自动解锁成功 rssi=" + rssi);
            syncWidgetUnlocked(now);
        } else {
            saveState(now, rssi, dist, "自动解锁未确认：" + engine.lastError());
            appendLinkEvent("自动解锁失败 " + engine.lastError());
        }
    }

    private void onLinkLost(long now, String reason) {
        SharedPreferences sp = prefs();
        if (linkUpAt > 0L) {
            sp.edit().putInt(PREF_LINK_DROPS, sp.getInt(PREF_LINK_DROPS, 0) + 1).apply();
            appendLinkEvent("链路断开（保持 " + ((now - linkUpAt) / 1000) + "s）：" + reason);
            linkUpAt = 0L;
        }
        if (linkLostAt == 0L) linkLostAt = now;
        lastLinkRssi = Integer.MIN_VALUE;
        try { BleBridge.sharedEngine(this).release(); } catch (Throwable ignored) { SxLog.quiet("NearUnlockService", ignored); }
        nearSince = 0L;
        // 这里不再立刻上膛：链路断 3 秒也可能是车内信号抖动，重新允许解锁统一交给
        // tickUnlockArm 在「断开满 60 秒」后才做（人真的走远才该允许下一次到达解锁）
        saveLinkState("probing", 0, reason == null || reason.isEmpty() ? "未连接，等待重试" : reason);
        if (sp.getBoolean(PREF_AUTO_LOCK, false) && now - linkLostAt >= LINK_AWAY_MS) {
            maybeAutoLock(now, "长效连接已断开");
        } else if (autoWindowOn(sp) && now - linkLostAt >= LINK_AWAY_MS) {
            // 只开了「自动关窗」没开「自动上锁」时，链路断开同样要触发一轮离车关窗
            maybeAutoLock(now, "长效连接已断开（自动关窗）");
        }
    }

    /** 取当前可用钥匙（缺失/到期时自动云端补下载）。 */
    private DigitalKeyMaterial autoKey() {
        try {
            DigitalKeyRepository repo = new DigitalKeyRepository(this);
            DigitalKeyMaterial m = repo.get();
            if (m != null && m.isValid() && !repo.isExpired()) return m;
            JSONObject ek = BleBridge.ensureKey(this, false);
            if (!ek.optBoolean("ok", false)) return null;
            m = repo.get();
            return (m != null && m.isValid()) ? m : null;
        } catch (Throwable t) {
            SxLog.w(TAG, "autoKey failed", t);
            return null;
        }
    }

    /**
     * 链路状态落盘 + 通知。人坐在车边时这个方法每 2 秒被调一次，
     * 所以只在「状态、文案变了」或「RSSI 变化 ≥3 dBm」或「距上次落盘 ≥30 秒」时才真正写盘，
     * 通知仍按 5 dBm 量化去重，避免长期驻留时每 2 秒写一遍 SharedPreferences。
     */
    private void saveLinkState(String state, int rssi, String msg) {
        long now = System.currentTimeMillis();
        boolean stateChanged = !state.equals(lastLinkStateName);
        boolean msgChanged = msg != null && !msg.equals(lastLinkMsg);
        boolean rssiMoved = rssi != 0 && Math.abs(rssi - lastLinkRssiSaved) >= 3;
        boolean due = now - lastLinkWriteAt >= 30_000L;
        if (stateChanged || msgChanged || rssiMoved || due) {
            lastLinkWriteAt = now;
            lastLinkStateName = state;
            if (msg != null) lastLinkMsg = msg;
            if (rssi != 0) lastLinkRssiSaved = rssi;
            SharedPreferences.Editor ed = prefs().edit()
                    .putString(PREF_LINK_STATE, state)
                    .putLong(PREF_LINK_AT, now);
            if (rssi != 0) ed.putInt(PREF_LINK_RSSI, rssi);
            if (msg != null) ed.putString(PREF_LINK_MSG, msg);
            ed.apply();
        }
        if ("linked".equals(state) && rssi != 0) {
            // RSSI 量化到 5dBm 一档：否则每 2 秒 ±1dBm 抖动都会重建一次通知，白耗电还闪
            int q = Math.round(rssi / 5f) * 5;
            updateNotification("长效连接 · 约 " + q + " dBm",
                    BleScanner.describe(BleScanner.distanceMeters(rssi)) + (msg == null ? "" : " · " + msg));
        } else if ("probing".equals(state)) {
            updateNotification("长效连接：正在探测车辆", msg == null ? "" : msg);
        } else if ("paused".equals(state)) {
            updateNotification("长效连接已暂停", msg == null ? "" : msg);
        }
    }

    private void updateNotification(String title, String text) {
        String key = title + "|" + text;
        if (key.equals(lastNotifText)) return;
        long now = System.currentTimeMillis();
        boolean stateChanged = !title.equals(lastNotifTitle);
        // 距离文案是 1 米级的，人站车边走两步就变一次：同状态下 10 秒内最多重建一次通知，
        // 状态切换（linked/probing/paused）不受限。节流时不更新 key，下一轮还会补上最新文案。
        if (!stateChanged && now - lastNotifAt < NOTIF_MIN_INTERVAL_MS) return;
        lastNotifText = key;
        lastNotifTitle = title;
        lastNotifAt = now;
        // 状态文案变化时落一条日志：真机排查时不必靠通知栏，直接看这一步卡在哪个分支
        SxLog.i(TAG, "状态 " + title + (text == null || text.isEmpty() ? "" : " · " + text));
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTIF_ID, buildNotification(title, text));
        } catch (Throwable ignored) { SxLog.quiet("NearUnlockService", ignored); }
    }

    private void appendLinkEvent(String e) {
        try {
            SharedPreferences sp = prefs();
            String ts = new java.text.SimpleDateFormat("MM-dd HH:mm:ss", Locale.CHINA)
                    .format(new java.util.Date());
            String line = ts + "  " + e;
            String[] old = sp.getString(PREF_LINK_EVENTS, "").split("\n");
            StringBuilder sb = new StringBuilder();
            int start = Math.max(0, old.length - 40);
            for (int i = start; i < old.length; i++) {
                if (!old[i].isEmpty()) sb.append(old[i]).append('\n');
            }
            sb.append(line);
            sp.edit().putString(PREF_LINK_EVENTS, sb.toString()).apply();
            SxLog.i(TAG, line);
        } catch (Throwable ignored) { SxLog.quiet("NearUnlockService", ignored); }
    }

    /** 供页面/诊断接口读取的长效连接状态。 */
    public static JSONObject linkStatus(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences("dk_vkey", Context.MODE_PRIVATE);
        JSONObject o = new JSONObject();
        try {
            o.put("enabled", sp.getBoolean(PREF_ENABLED, false));
            o.put("autoLock", sp.getBoolean(PREF_AUTO_LOCK, false));
            o.put("autoWindow", autoWindowOn(sp));
            o.put("autoWindowAt", sp.getLong(PREF_AUTO_WINDOW_AT, 0L));
            o.put("autoWindowMsg", sp.getString(PREF_AUTO_WINDOW_MSG, ""));
            o.put("state", sp.getString(PREF_LINK_STATE, "idle"));
            o.put("at", sp.getLong(PREF_LINK_AT, 0L));
            o.put("rssi", sp.getInt(PREF_LINK_RSSI, 0));
            o.put("msg", sp.getString(PREF_LINK_MSG, ""));
            o.put("since", sp.getLong(PREF_LINK_SINCE, 0L));
            o.put("connects", sp.getInt(PREF_LINK_CONNECTS, 0));
            o.put("drops", sp.getInt(PREF_LINK_DROPS, 0));
            o.put("mac", String.valueOf(BleScanner.knownMac(ctx)));
            o.put("events", sp.getString(PREF_LINK_EVENTS, ""));
            o.put("intervalSec", intervalSec(ctx));
            o.put("lockState", sp.getInt(PREF_LOCK_STATE, -1));
            o.put("lockStateAt", sp.getLong(PREF_LOCK_STATE_AT, 0L));
            o.put("unlockSkips", sp.getInt(PREF_UNLOCK_SKIP, 0));
            BleEngine engine = BleBridge.sharedEngine(ctx);
            o.put("engine", engine.state());
            o.put("backend", engine.backendLabel());
        } catch (Throwable ignored) { SxLog.quiet("NearUnlockService", ignored); }
        return o;
    }

    private void checkOnce() {
        SharedPreferences sp = prefs();
        final boolean nearEnabled = sp.getBoolean(PREF_ENABLED, false);
        final boolean lockEnabled = sp.getBoolean(PREF_AUTO_LOCK, false);
        if (!nearEnabled && !lockEnabled && !autoWindowOn(sp)) {
            // 三个开关都关：彻底停后台，绝不自动重新运行
            loopIntervalSec = 0;
            shutdown();
            BleBackgroundScan.stop(this);
            cancelAlarms(this);
            stopForeground(true);
            stopSelf();
            return;
        }
        long now = System.currentTimeMillis();
        try {
            if (!BlePermissions.hasAll(this) || !BlePermissions.adapterEnabled(this)) {
                saveState(now, 0, -1, "权限或蓝牙未就绪");
                // 同 linkTickInner：权限/蓝牙不可用只是「没有证据」，必须先过 90 秒离车判定
                maybeAutoLockIfAway(now, "权限或蓝牙未就绪");
                return;
            }
            DigitalKeyMaterial m = null;
            if (nearEnabled) {
                DigitalKeyRepository repo = new DigitalKeyRepository(this);
                m = repo.get();
                if (m == null || !m.isValid() || repo.isExpired()) {
                    // 钥匙不可用时也要先把「广播里那个地址能不能直连」验掉：找地址不需要钥匙，
                    // 不能让下载失败把「发现车机」这一步一起挡住
                    if (BleScanner.knownMacs(this).isEmpty()) {
                        java.util.List<BleScanner.Hit> hs =
                                BleScanner.discoverVehicles(this, 6000L, s -> SxLog.i(TAG, s));
                        tryRadioProbe(BleBridge.sharedEngine(this), BleScanner.pickVehicle(this, hs));
                    }
                    // 钥匙缺失/到期：自动云端下载安装后再解锁
                    JSONObject ek = BleBridge.ensureKey(this, false);
                    if (!ek.optBoolean("ok", false)) {
                        saveState(now, 0, -1, "钥匙缺失/到期，自动下载失败：" + ek.optString("msg", "未知"));
                        return;
                    }
                    m = repo.get();
                }
                if (m == null) {
                    saveState(now, 0, -1, "未安装数字钥匙");
                    return;
                }
            }
            BleEngine engine = BleBridge.sharedEngine(this);
            // 手动控车/建链正在进行时，后台扫描避让：避免同时 startScan 抢占 GATT 建链或触发 MIUI 扫描限制
            if (engine.isBusy()) {
                SxLog.i(TAG, "engine 正在建链/控车，本轮后台扫描跳过");
                return;
            }
            long sec = intervalSec(this);
            // 恢复 v4.7.2 实测可用流程：每轮 3.5 秒全占空比扫描 → pickVehicle（已记住 MAC / 车机 OUI /
            // 服务 UUID / 名称 / RSSI）→ 按本轮最新 RSSI 判定距离 → App 主动直连控车。
            // 每轮都重新扫描，RSSI/距离始终是本轮实时值（不会停留在旧的 30 米）。
            // 已自动绑定过车辆 → 用精确 MAC 硬件过滤扫描（与同一链路，MIUI 灭屏/后台可用）；
            // 尚未绑定 → 自动发现一轮（无过滤 + 服务UUID过滤 + OUI 打分），发现后认证成功自动绑定。
            List<String> learned = BleScanner.knownMacs(this);
            List<BleScanner.Hit> hits = learned.isEmpty()
                    ? BleScanner.discoverVehicles(this, 6000L, s -> SxLog.i(TAG, s))
                    : BleScanner.scanByMacs(this, learned, 3500L, s -> SxLog.i(TAG, s));
            BleScanner.Hit hit = BleScanner.pickVehicle(this, hits);
            if (hit == null) {
                if (engine.isConnected()) engine.release();
                SxLog.i(TAG, "本轮扫描未发现车辆广播");
                // 人离开车辆：清掉「近处手动上锁」标记，下次靠近按正常流程判定
                sp.edit().putInt(PREF_LOCK_SEEN, -1).putLong(PREF_MANUAL_LOCK, 0L).apply();
                trackedLockState = -1;
                armUnlock();   // 看不到车＝已离开，下次出现才算「重新接近」
                saveState(now, 0, -1, "附近未发现车辆（" + sec + " 秒后扫描重连）");
                maybeAutoLock(now, "蓝牙断开/超出范围");
                return;
            }
            if (!nearEnabled) return; // 只开离车自动上锁时，车在近处无需解锁
            // 还没绑定过任何地址：广播里那个地址就是车机此刻实际在用的地址，先按它建一次链，
            // 能连上说明可直连（后续认证成功即用），连不上就等下一轮换到的地址再试。
            if (BleScanner.knownMacs(this).isEmpty()) tryRadioProbe(engine, hit);
            double dist = BleScanner.distanceMeters(hit.rssi);
            SxLog.i(TAG, "发现 " + hit.address + " RSSI=" + hit.rssi + " " + BleScanner.describe(dist));
            if (hit.rssi < BleScanner.NEAR_RSSI) {
                if (engine.isConnected()) engine.release();
                // 判定为「不在车边」：清掉近处手动上锁标记
                sp.edit().putInt(PREF_LOCK_SEEN, -1).putLong(PREF_MANUAL_LOCK, 0L).apply();
                trackedLockState = -1;
                armUnlock();   // 走出解锁距离＝允许下次靠近时解锁
                saveState(now, hit.rssi, dist, "距离较远，未解锁（" + BleScanner.describe(dist) + " · RSSI " + hit.rssi + "）");
                maybeAutoLock(now, "距离较远");
                return;
            }
            long lastUnlock = sp.getLong(PREF_LAST_UNLOCK, 0L);
            long cooldown = sp.getInt(PREF_UNLOCK_SKIP, 0) >= 2 ? UNLOCK_SKIP_COOLDOWN_MS : UNLOCK_COOLDOWN_MS;
            if (now - lastUnlock < cooldown) {
                saveState(now, hit.rssi, dist, "已在近处（" + BleScanner.describe(dist) + " · RSSI " + hit.rssi + "），" + (cooldown / 60000) + " 分钟内不重复解锁");
                return;
            }
            // 发动机运行中：不下发自动解锁
            if (engineStateNow(now) == com.suixing.carctrl.CarState.ENGINE_ON) {
                saveState(now, hit.rssi, dist, "发动机运行中，不执行自动解锁");
                return;
            }
            // 车已解锁且手机已在解锁距离内：人就在车边/车里，绝不在每轮扫描里重复下发解锁
            trackLockState(now);
            if (manualLockSilenced(now)) {
                saveState(now, hit.rssi, dist, "车内已手动锁车（" + BleScanner.describe(dist) + "），静默期内不自动解锁");
                return;
            }
            if (alreadyUnlockedNearby(now, hit.rssi, dist)) return;
            // 只有「重新接近」才解锁：人一直待在车边（含车内手动锁车静默期到期）不算到达事件
            if (!unlockArmed) {
                saveState(now, hit.rssi, dist, "已在近处（" + BleScanner.describe(dist) + "），需重新离开再接近才解锁");
                return;
            }
            engine.setTargetMac(hit.address);
            engine.updateRssi(hit.rssi);
            boolean ok = engine.execute(m, BleEngine.Command.UNLOCK);
            int rssi = engine.lastRssi();
            double d = engine.lastDistance() >= 0 ? engine.lastDistance() : dist;
            // 一次尝试即消耗掉这次「到达」事件：失败也不再每轮重试，等真正走远再靠近
            disarmUnlock();
            if (ok) {
                sp.edit().putLong(PREF_LAST_UNLOCK, now).putInt(PREF_UNLOCK_SKIP, 0)
                        .putInt(PREF_LOCK_STATE, 0).putLong(PREF_LOCK_STATE_AT, now)
                        .putLong(PREF_MANUAL_LOCK, 0L).putInt(PREF_LOCK_SEEN, 0)
                        .putLong(PREF_LOCK_CONFIRMED, 0L).apply();
                saveState(now, rssi, d, "已自动解锁");
                SxLog.i(TAG, "近车自动解锁成功 rssi=" + rssi + " " + BleScanner.describe(d));
                syncWidgetUnlocked(now);
            } else {
                String err = engine.lastTimeout() ? "自动解锁超时已阻断，" + sec + " 秒后重试"
                        : "自动解锁失败：车辆未确认，" + sec + " 秒后重试";
                saveState(now, rssi, d, err);
                SxLog.w(TAG, err);
            }
        } catch (Throwable t) {
            saveState(now, 0, -1, "检测异常：" + t);
            SxLog.e(TAG, "checkOnce failed", t);
        }
    }

    /**
     * 蓝牙断开 / 离车后自动上锁：先经云端读车况，确认「熄火 + 未落锁」才网络下发 LockDoor，
     * 有窗开则先补一条关闭车窗。
     *
     * 这里只做「要不要跑」的节流判定，真正的判定与下发交给 {@link #runAutoLock} 在独立线程执行：
     * 一条关窗 + 上锁最长各 25 秒，同步跑会把同一线程上 2 秒一轮的 RSSI 轮询整段卡住，
     * 人此时走回来要等上锁流程跑完才可能解锁。
     */
    private void maybeAutoLock(long now, String reason) {
        SharedPreferences sp = prefs();
        final boolean lockOn = sp.getBoolean(PREF_AUTO_LOCK, false);
        final boolean winOn = autoWindowOn(sp);
        // 上锁与关窗各有独立开关：两个都关才有必要退出
        if (!lockOn && !winOn) return;
        if (autoLockRunning) return;
        boolean lockDue = lockOn && now - sp.getLong(PREF_LAST_AUTO_LOCK, 0L) >= AUTO_LOCK_COOLDOWN_MS;
        // 上锁冷却期内也不放过「窗还开着」：只要上一次车况说有大开的窗、且关窗冷却已过，
        // 仍然跑一轮（只补关窗、不再下发锁车）。否则上锁成功后 10 分钟内被人开窗，窗就一直开着。
        // 只开「自动关窗」时可上锁冷却不参与，靠这条独立放行。
        boolean winPending = winOn && windowClosePending(sp, now);
        // 只开自动关窗时没有「上锁周期」替我们刷新车况：上次快照说窗全关、之后有人把窗打开，
        // 就再也不会被发现。这里加一条 15 分钟的慢轮询，纯关窗模式下也能自己发现新开的窗。
        boolean winSlowPoll = winOn && !lockOn
                && now - sp.getLong(PREF_CAR_SNAP_AT, 0L) >= WINDOW_ONLY_RECHECK_MS;
        if (!lockDue && !winPending && !winSlowPoll) return;
        // 上一轮判定为「无需上锁/无法判定」后 2 分钟内不再请求云端车况，避免车远离后每轮轮询耗电
        if (now - sp.getLong(PREF_AUTO_LOCK_SKIP, 0L) < AUTO_LOCK_RECHECK_MS) return;
        autoLockRunning = true;
        final long at = now;
        final String why = reason;
        final boolean allowLock = lockDue;
        com.suixing.carctrl.SxTask.run("carctrl-autolock", () -> {
            try {
                runAutoLock(at, why, allowLock);
            } finally {
                autoLockRunning = false;
            }
        });
    }

    /**
     * 是否还有「该关而没关」的窗：读上一份车况快照（不联网），有大开的窗且关窗冷却已过即 true。
     * 用于让补关窗在「上锁冷却 10 分钟」期间也能触发。
     */
    private boolean windowClosePending(SharedPreferences sp, long now) {
        if (now - sp.getLong(PREF_LAST_AUTO_WINDOW, 0L) < AUTO_WINDOW_COOLDOWN_MS) return false;
        try {
            String s = sp.getString(PREF_CAR_SNAP, "");
            // 还没有任何车况快照（只开了自动关窗、从未走过解锁/上锁流程）时先放行一次：
            // 跑一轮把车况读回来，否则「没有快照 → 不触发 → 永远没有快照」
            if (s.isEmpty()) return true;
            JSONObject car = new JSONObject(s);
            return com.suixing.carctrl.CarState.windowState(car) == com.suixing.carctrl.CarState.WINDOW_OPEN;
        } catch (Throwable t) {
            SxLog.quiet(TAG, t);
            return false;
        }
    }

    /** 自动上锁的实际流程（独立线程）：读车况 → 判定熄火 → 补关窗 → 下发锁车 → 复核并刷卡片。
     *  @param allowLock 上锁冷却是否已过；false 时只补关窗，不再下发锁车 */
    private void runAutoLock(long now, String reason, boolean allowLock) {
        SharedPreferences sp = prefs();
        try {
            com.suixing.carctrl.ApiBridge api = new com.suixing.carctrl.ApiBridge(this, 8000);
            // 上锁判定必须看新鲜车况，这里强制读一次；读到的结果同时进共用快照，
            // 后面的 safe-gate（prefetchedCar）和桌面卡片都复用这一份，不再重复打车况接口
            JSONObject car = carSnapshot(now, true, false);
            if (car == null || car.length() == 0) {
                sp.edit().putLong(PREF_AUTO_LOCK_SKIP, now).apply();
                saveAutoLockState(now, "车况获取失败，跳过自动上锁");
                return;
            }
            int engState = com.suixing.carctrl.CarState.engineState(car);
            int lockState = com.suixing.carctrl.CarState.lockState(car);
            boolean locked = lockState == com.suixing.carctrl.CarState.LOCK_LOCKED;
            int winState = com.suixing.carctrl.CarState.windowState(car);
            String winNames = com.suixing.carctrl.CarState.windowsOpenText(car);
            // 车况确认四窗全关：清掉失败计数，并把关窗冷却起点归零。
            // 否则上锁时关过一次窗，10 分钟内有人再把窗打开开关就不会动作——
            // 冷却只该防同一组窗反复下发，不该拦住「新开的窗」。
            if (winState == com.suixing.carctrl.CarState.WINDOW_CLOSED
                    && (sp.getInt(PREF_AUTO_WINDOW_FAIL, 0) != 0
                    || sp.getLong(PREF_LAST_AUTO_WINDOW, 0L) != 0L)) {
                sp.edit().putInt(PREF_AUTO_WINDOW_FAIL, 0).putLong(PREF_LAST_AUTO_WINDOW, 0L).apply();
            }
            // 顺手刷新锁状态缓存（锁态未知时不写，免得把缓存里的真值覆盖成 -1）：
            // 已落锁则清零「跳过解锁」计数，下次靠近能立即解锁
            if (lockState >= 0) {
                sp.edit().putInt(PREF_LOCK_STATE, lockState).putLong(PREF_LOCK_STATE_AT, now)
                        .putInt(PREF_UNLOCK_SKIP, locked ? 0 : sp.getInt(PREF_UNLOCK_SKIP, 0)).apply();
            }
            SxLog.i(TAG, "autoLock 车况判定 engine=" + engState + " lockState=" + lockState
                    + " windows=" + winState + (winNames.isEmpty() ? "" : ":" + winNames)
                    + " " + com.suixing.carctrl.CarState.brief(car));
            if (engState == com.suixing.carctrl.CarState.ENGINE_ON) {
                sp.edit().putLong(PREF_AUTO_LOCK_SKIP, now).apply();
                saveAutoLockState(now, "发动机运行中，跳过自动上锁");
                return;
            }
            if (engState != com.suixing.carctrl.CarState.ENGINE_OFF) {
                // 无法确认熄火（车况字段缺失/异常）：宁可不锁，绝不在行驶中误锁
                sp.edit().putLong(PREF_AUTO_LOCK_SKIP, now).apply();
                saveAutoLockState(now, "无法确认已熄火，跳过自动上锁");
                return;
            }
            if (lockState == com.suixing.carctrl.CarState.LOCK_UNKNOWN) {
                // 车门字段全缺（留缝/旧快照/字段改版）：锁态未知不能当成「未锁」去补发锁车，
                // 但「窗没关」这件事已经确认过，关窗不锁门，照常补发（见下面的关窗块）
                SxLog.i(TAG, "autoLock lockState 未知：不补发锁车，仅按车窗状态处理");
            }
            // 云端没刷新时的防抖放到关窗之后判（`staleSkip`）：车况旧只影响「要不要补发锁车」，
            // 不影响「窗没关就关窗」——关窗是幂等的，重复下发无副作用
            long confirmed = sp.getLong(PREF_LOCK_CONFIRMED, 0L);
            long dataAt = com.suixing.carctrl.CarState.checkTimeMillis(car);
            boolean clockComparable = dataAt > 0L && Math.abs(now - dataAt) <= STALE_SNAPSHOT_MAX_SKEW_MS;
            boolean staleSkip = !locked && confirmed > 0L && now - confirmed < AUTO_LOCK_CONFIRM_HOLD_MS
                    && clockComparable && dataAt < confirmed;
            // 车窗：锁车只管锁门，不会顺带升窗——实测离车自动上锁后车窗照旧开着。
            // 所以这里补一条云端关窗，且刻意排在锁门之前：车辆落锁后车身侧可能已进入防盗态而拒绝升窗，
            // 先关窗再锁能避开这个窗口；关窗失败不阻断上锁，锁门优先级更高。
            boolean winTried = false, winOk = true;
            String winErr = "";
            final boolean winOn = autoWindowOn(sp);
            if (winOn && winState == com.suixing.carctrl.CarState.WINDOW_OPEN
                    && now - sp.getLong(PREF_LAST_AUTO_WINDOW, 0L) >= AUTO_WINDOW_COOLDOWN_MS) {
                winTried = true;
                try {
                    JSONObject wraw = new JSONObject(api.dispatch("control",
                            new JSONObject().put("cmd", "CloseWindow").put("cloudOnly", true)));
                    winOk = wraw.optBoolean("ok", false) && !wraw.optBoolean("timeout", false);
                    if (!winOk) winErr = wraw.optString("msg", "车辆未响应");
                } catch (Throwable wt) {
                    winOk = false;
                    winErr = String.valueOf(wt);
                }
                // 成功记长冷却；失败只把冷却起点往回拨，60 秒后还能再补，
                // 连续失败到 3 次才转成 10 分钟长冷却——车端关不动时不至于每两分钟反复唤醒车机
                if (winOk) {
                    sp.edit().putLong(PREF_LAST_AUTO_WINDOW, now)
                            .putInt(PREF_AUTO_WINDOW_FAIL, 0).apply();
                    // 车端回报有延迟：本地先把共用快照里的四窗改成已关，
                    // 免得下一轮拿旧帧又判「窗还开着」再下发一次
                    JSONObject closed = com.suixing.carctrl.CarState.windowsClosedView(car);
                    if (closed != null) {
                        sp.edit().putString(PREF_CAR_SNAP, closed.toString()).apply();
                        try {
                            com.suixing.carctrl.WidgetLogic.syncFromApp(this, closed);
                        } catch (Throwable wt) { SxLog.quiet(TAG, wt); }
                    }
                } else {
                    int fails = sp.getInt(PREF_AUTO_WINDOW_FAIL, 0) + 1;
                    long base = fails >= AUTO_WINDOW_MAX_RETRY ? now
                            : now - AUTO_WINDOW_COOLDOWN_MS + AUTO_WINDOW_RETRY_MS;
                    sp.edit().putLong(PREF_LAST_AUTO_WINDOW, base)
                            .putInt(PREF_AUTO_WINDOW_FAIL, fails).apply();
                }
                SxLog.i(TAG, "auto close window " + (winOk ? "ok" : "failed")
                        + " windows=" + winNames + (winOk ? "" : " " + winErr));
            }
            String winNote = winTried
                    ? (winOk ? "，已关窗：" + winNames : "，关窗未确认：" + winErr) : "";

            if (lockState == com.suixing.carctrl.CarState.LOCK_UNKNOWN) {
                sp.edit().putLong(PREF_AUTO_LOCK_SKIP, now).apply();
                saveAutoLockState(now, winTried
                        ? (winOk ? "锁态未返回，已按车窗状态补发关窗：" + winNames
                                 : "锁态未返回，补关窗未确认：" + winErr)
                        : "车况未返回车门锁状态，无法确认是否已锁，跳过自动上锁");
                return;
            }
            if (locked) {
                if (winOk) sp.edit().putLong(PREF_AUTO_LOCK_SKIP, now).apply();
                saveAutoLockState(now, winTried
                        ? (winOk ? "车辆已落锁，车窗未关已补发关窗：" + winNames
                                 : "车辆已落锁，补关窗未确认：" + winErr)
                        : "车辆已落锁，无需处理");
                return;
            }
            if (staleSkip) {
                if (winOk) sp.edit().putLong(PREF_AUTO_LOCK_SKIP, now).apply();
                saveAutoLockState(now, winTried
                        ? (winOk ? "车况未刷新，已补发关窗：" + winNames : "车况未刷新，补关窗未确认：" + winErr)
                        : "车况比上次上锁还旧，跳过重复上锁");
                SxLog.i(TAG, "autoLock skip: stale snapshot dataAt=" + dataAt + " confirmed=" + confirmed);
                return;
            }
            if (!allowLock) {
                // 上锁冷却期内（10 分钟内刚锁过）：只补关窗，不再重复下发锁车。
                // 只写「跳过时刻」的条件是这次没有上锁在等重试：上锁失败后 60 秒要重试，
                // 这里若也写跳过，2 分钟的重检间隔会把那次重试一起挡掉
                final boolean lockOn = sp.getBoolean(PREF_AUTO_LOCK, false);
                if (winOk && !lockOn) sp.edit().putLong(PREF_AUTO_LOCK_SKIP, now).apply();
                String head = lockOn ? "上锁冷却中" : "自动上锁未开启";
                saveAutoLockState(now, winTried
                        ? (winOk ? head + "，已补发关窗：" + winNames : head + "，补关窗未确认：" + winErr)
                        : (lockOn ? "上锁冷却中，无需重复下发" : "自动上锁未开启，本次未发现需关的车窗"));
                return;
            }
            // skipIfLocked：下发最后关口再复核锁态。只有判定用的快照足够新（≤20 秒）才交给它复用，
            //              否则让它自己回读一次实时车况——同一份快照既当判据又当安全闸，等于没有复核。
            // cloudOnly：自动上锁的触发条件本身就是「蓝牙已断/已离车」，蓝牙通道必然发不出去，
            // 所以这条指令固定走云端，不受「控车通道」偏好影响
            JSONObject lockReq = new JSONObject().put("cmd", "LockDoor").put("skipIfLocked", true)
                    .put("cloudOnly", true);
            long snapAt = sp.getLong(PREF_CAR_SNAP_AT, 0L);
            if (snapAt > 0L && now - snapAt <= AUTO_LOCK_PREFETCH_FRESH_MS) {
                lockReq.put("prefetchedCar", car.toString());
            }
            JSONObject raw = new JSONObject(api.dispatch("control", lockReq));
            boolean skipped = raw.optBoolean("skipped", false);
            boolean ok = raw.optBoolean("ok", false) && !raw.optBoolean("timeout", false);
            if (ok) {
                // 成功：正常长冷却，10 分钟内不重复下发；同时记下「已确认上锁」时刻，
                // 供上面那段旧快照防抖使用（skipped 也算已落锁，一并记）
                sp.edit().putLong(PREF_LAST_AUTO_LOCK, now)
                        .putLong(PREF_LOCK_CONFIRMED, now)
                        .putInt(PREF_LOCK_STATE, 1).putLong(PREF_LOCK_STATE_AT, now)
                        .putInt(PREF_UNLOCK_SKIP, 0).apply();
                // 复核一次（带唤醒）把车况与桌面卡片一起刷到最新：卡片上「未锁」要立刻变「已锁」，
                // 车道小程序/桌面卡片不该等下次前台拉车况才更新
                JSONObject after = carSnapshot(now, true, true);
                try {
                    WidgetLogic.syncFromApp(this, after != null && isLocked(after) ? after : lockedView(car));
                } catch (Throwable wt) { SxLog.quiet(TAG, wt); }
            } else {
                // 失败：把冷却起点往回拨，60 秒后立刻可重试。
                // 绝不沿用成功场景的长冷却——一次失败就锁死十分钟，等于这段时间彻底不锁。
                sp.edit().putLong(PREF_LAST_AUTO_LOCK, now - AUTO_LOCK_COOLDOWN_MS + AUTO_LOCK_RETRY_MS).apply();
                // 车况里确认过是「未落锁」却没发出去，说明上次上锁的豁免不再成立，清掉免打次数
                sp.edit().putLong(PREF_LOCK_CONFIRMED, 0L).apply();
            }
            saveAutoLockState(now, skipped ? ("车辆本已落锁，跳过本次下发" + winNote)
                    : (ok ? ("熄火未落锁，已自动网络上锁" + winNote)
                    : ("自动上锁失败：" + raw.optString("msg", "车辆未响应"))));
            SxLog.i(TAG, "auto lock " + (ok ? (skipped ? "skipped" : "ok") : "failed") + " (" + reason + ")");
        } catch (Throwable t) {
            saveAutoLockState(now, "自动上锁异常：" + t);
            SxLog.w(TAG, "runAutoLock failed", t);
        }
    }

    /** 落锁判定：统一委托 CarState.locked（锁状态判定只保留一份实现）。 */
    private static boolean isLocked(JSONObject car) {
        return com.suixing.carctrl.CarState.locked(car);
    }

    /**
     * 车况副本，四门按「已落锁」改写：上锁成功后云端若还没回报，桌面卡片也不该继续显示未锁。
     * 只改锁相关字段，其余数据原样，避免卡片上的油量/胎压被抹成空。
     */
    private static JSONObject lockedView(JSONObject car) {
        try {
            JSONObject c = new JSONObject(car.toString());
            c.put("driverDoorLock", 0).put("passengerDoorLock", 0)
                    .put("leftRearDoorLock", 0).put("rightRearDoorLock", 0)
                    .put("lockedStatus", "closed");
            return c;
        } catch (Throwable t) {
            SxLog.quiet(TAG, t);
            return car;
        }
    }

    /**
     * 车况副本，四门按「已解锁」改写：自动解锁成功后云端若还没回报，桌面卡片不该继续显示已锁。
     * 与 {@link #lockedView} 对称，只改锁相关字段。
     */
    private static JSONObject unlockedView(JSONObject car) {
        if (car == null) return null;
        try {
            JSONObject c = new JSONObject(car.toString());
            c.put("driverDoorLock", 1).put("passengerDoorLock", 1)
                    .put("leftRearDoorLock", 1).put("rightRearDoorLock", 1)
                    .put("lockedStatus", "open");
            return c;
        } catch (Throwable t) {
            SxLog.quiet(TAG, t);
            return null;
        }
    }

    /**
     * 自动解锁成功后把桌面卡片同步成「已解锁」：解锁路径以前只写了锁态缓存，
     * 卡片会一直停在「已锁」直到下次前台拉车况。用共用快照（TTL 内不联网）兜底改写四门。
     */
    private void syncWidgetUnlocked(long now) {
        // 放到独立线程：没有缓存快照时这里会退回云端读一次车况（最长 8 秒），
        // 不能让它挡住 2 秒一轮的 RSSI 轮询
        com.suixing.carctrl.SxTask.run("carctrl-widget-unlock", () -> {
            try {
                JSONObject snap = carSnapshot(System.currentTimeMillis(), false, false);
                JSONObject view = unlockedView(snap);
                if (view != null) WidgetLogic.syncFromApp(this, view);
            } catch (Throwable wt) {
                SxLog.quiet(TAG, wt);
            }
        });
    }

    private static double num(JSONObject o, String... keys) {
        for (String k : keys) {
            Object v = o.opt(k);
            if (v instanceof Number) return ((Number) v).doubleValue();
            if (v instanceof String && !((String) v).isEmpty()) {
                try { return Double.parseDouble((String) v); } catch (Exception ignored) { SxLog.quiet("NearUnlockService", ignored); }
            }
        }
        return -1;
    }

    private static String str(JSONObject o, String... keys) {
        for (String k : keys) {
            Object v = o.opt(k);
            if (v == null || v == JSONObject.NULL) continue;
            String s = String.valueOf(v).trim();
            if (!s.isEmpty() && !"null".equalsIgnoreCase(s)) return s;
        }
        return "";
    }

    /**
     * 自动流程状态落盘。自动上锁开着就记到上锁状态位；
     * 只开自动关窗时记到关窗自己的状态位，诊断里不会把关窗事件读成一次上锁。
     */
    private void saveAutoLockState(long at, String msg) {
        SharedPreferences sp = prefs();
        if (!sp.getBoolean(PREF_AUTO_LOCK, false)) {
            sp.edit()
                    .putLong(PREF_AUTO_WINDOW_AT, at)
                    .putString(PREF_AUTO_WINDOW_MSG, msg)
                    .apply();
            return;
        }
        sp.edit()
                .putLong(PREF_AUTO_LOCK_AT, at)
                .putString(PREF_AUTO_LOCK_MSG, msg)
                .apply();
    }

    /**
     * 解锁侧状态落盘 + 通知。节流规则与 {@link #saveLinkState} 一致：
     * 文案变了立即落盘，否则 RSSI 变化 ≥5 dBm 或满 30 秒才写一次，避免 2 秒一轮的重复写盘。
     */
    private void saveState(long at, int rssi, double dist, String msg) {
        long now = System.currentTimeMillis();
        boolean msgChanged = !msg.equals(lastStateMsg);
        boolean rssiMoved = rssi != 0 && Math.abs(rssi - lastStateRssi) >= 5;
        boolean due = now - lastStateWriteAt >= 30_000L;
        if (msgChanged || rssiMoved || due) {
            lastStateWriteAt = now;
            lastStateMsg = msg;
            if (rssi != 0) lastStateRssi = rssi;
            prefs().edit()
                    .putLong(PREF_AT, at)
                    .putInt(PREF_RSSI, rssi)
                    .putFloat(PREF_DIST, (float) dist)
                    .putString(PREF_MSG, msg)
                    .apply();
        }
        String distText = dist >= 0 ? String.format(Locale.CHINA, "%.0f", dist) + "米" : "距离未知";
        updateNotification("近车自动解锁 · " + distText, msg);
    }

    @Override
    public void onDestroy() {
        loopIntervalSec = 0;
        shutdown();
        BleBackgroundScan.stop(this);
        // 开关还开着：排一次守护闹钟，力求被系统回收后自己回来；三个都关才真正撤掉所有后台
        boolean stillOn = prefs().getBoolean(PREF_ENABLED, false)
                || prefs().getBoolean(PREF_AUTO_LOCK, false) || autoWindowOn(prefs());
        if (stillOn && !stopRequested) scheduleGuard(this);
        else cancelAlarms(this);
        try {
            com.suixing.carctrl.BleBridge.sharedEngine(this).release();
        } catch (Throwable ignored) { SxLog.quiet("NearUnlockService", ignored); }
        super.onDestroy();
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        super.onTaskRemoved(rootIntent);
        SxLog.i(TAG, "onTaskRemoved（最近任务划掉）：应用直连模式不自启恢复");
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
