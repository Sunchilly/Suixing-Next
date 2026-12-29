package com.suixing.carctrl;

import org.json.JSONObject;

/**
 * 车况字段统一判定。
 *
 * 重要实测结论（真机停驶 + 已落锁车况 2026-12-22 15:49）：
 *   云端 getCarData 返回 engineStatus=2、engineSpeed=663、engineWaterTemp=65.2，
 *   而车辆实际熄火停放并已落锁（ignitionTime 是数小时前的，转速是熄火前残留值）。
 *   因此 engineStatus / engineSpeed 不能单独作为「发动机运行」判据。
 *
 * 可靠判据：
 *   1) fireStatus：实测 "1" = 点火运行（转速 1442），"2" = 熄火（转速 0 或残留）；
 *   2) vehicleSpeed / speed：明确行驶中（>3km/h）才是运行态；
 *   3) 缺 fireStatus 时才用「转速高且车有速度」等强条件兜底，其余一律判未知（自动上锁遇未知不乱锁）。
 */
public final class CarState {
    public static final int ENGINE_UNKNOWN = -1;
    public static final int ENGINE_OFF = 0;
    public static final int ENGINE_ON = 1;

    private CarState() {
    }

    public static final int LOCK_UNKNOWN = -1;
    public static final int LOCK_UNLOCKED = 0;
    public static final int LOCK_LOCKED = 1;

    /**
     * 锁状态三态：{@link #LOCK_LOCKED} / {@link #LOCK_UNLOCKED} / {@link #LOCK_UNKNOWN}。
     * 唯一实现：与引力域（官方 App）口径一致——以 driverDoorLock 等四门门锁标志为唯一判据
     * （DoorLockState.LOCKED=0，UNLOCKED=1），任一门为 1 即未落锁，全为 0 才是已落锁；
     * 四门标志全缺时返回 UNKNOWN，**不再**回退 lockedStatus 一类的开合件语义值。
     *
     * 实测口径（2026-12-28）：下发 WindowSlit（车窗留缝）后车端把 lockedStatus 置为 open，
     * 但四门门锁仍全为 0，引力域显示已锁、不提示解锁；lockedStatus 在接口手册中归入「开合件」，
     * 拿它单独当门锁判据会把留缝误报成整车解锁，并让自动上锁每轮误补发闭锁。
     */
    public static int lockState(JSONObject car) {
        if (car == null || car.length() == 0) return LOCK_UNKNOWN;
        double[] doors = {num(car, "driverDoorLock"), num(car, "passengerDoorLock"),
                num(car, "leftRearDoorLock"), num(car, "rightRearDoorLock")};
        boolean has = false, anyOpen = false;
        for (double d : doors) {
            if (d >= 0) has = true;
            if (d > 0.5) anyOpen = true;
        }
        if (!has) return LOCK_UNKNOWN;
        return anyOpen ? LOCK_UNLOCKED : LOCK_LOCKED;
    }

    /** 便捷布尔判定：只有「确认已落锁」才返回 true，无法判定按未落锁处理（调用方需自知歧义时用 lockState）。 */
    public static boolean locked(JSONObject car) {
        return lockState(car) == LOCK_LOCKED;
    }

    public static final int WINDOW_UNKNOWN = -1;
    public static final int WINDOW_CLOSED = 0;
    public static final int WINDOW_OPEN = 1;

    /** 四窗车况字段：主驾字段云端原文拼写为 diverWindow，driverWindow 一并兼容。 */
    private static final String[][] WINDOWS = {
            {"diverWindow", "driverWindow"},
            {"passengerWindow"},
            {"leftRearWindow"},
            {"rightRearWindow"}
    };
    private static final String[] WINDOW_NAMES = {"主驾", "副驾", "左后", "右后"};

    /**
     * 车窗状态：WINDOW_OPEN=至少一扇开，WINDOW_CLOSED=四窗全关，WINDOW_UNKNOWN=字段全缺。
     * 字段口径 0=关、1=开（见 web/API.md 字段表）。四窗字段全缺时不猜，
     * 调用方不得据此下发关窗——离车自动上锁只在确认有窗开时才补一条关窗指令。
     */
    public static int windowState(JSONObject car) {
        if (car == null || car.length() == 0) return WINDOW_UNKNOWN;
        boolean has = false, open = false;
        for (String[] keys : WINDOWS) {
            double v = num(car, keys);
            if (v < 0) continue;
            has = true;
            if (v > 0.5) open = true;
        }
        if (!has) return WINDOW_UNKNOWN;
        return open ? WINDOW_OPEN : WINDOW_CLOSED;
    }

    /** 处于开启状态的车窗名称（状态文案 / 界面提示用），无法判定时返回空表。 */
    public static java.util.List<String> windowsOpenNames(JSONObject car) {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (car == null || car.length() == 0) return out;
        for (int i = 0; i < WINDOWS.length; i++) {
            if (num(car, WINDOWS[i]) > 0.5) out.add(WINDOW_NAMES[i]);
        }
        return out;
    }

    /** 开启车窗的名称拼串（如「主驾、副驾」），全关或无法判定返回空串。 */
    public static String windowsOpenText(JSONObject car) {
        return String.join("、", windowsOpenNames(car));
    }

    /**
     * 车况副本：四窗按「已关闭」改写。关窗指令下发成功后立刻回写共用快照，
     * 免得下一轮又按旧帧判成「窗还开着」再下发一次，也免得桌面卡片继续显示窗开。
     */
    public static JSONObject windowsClosedView(JSONObject car) {
        if (car == null) return null;
        try {
            JSONObject c = new JSONObject(car.toString());
            for (String[] f : WINDOWS) {
                for (String k : f) if (c.has(k)) c.put(k, 0);
            }
            return c;
        } catch (Throwable t) {
            return car;
        }
    }

    public static String str(JSONObject o, String... keys) {
        if (o == null) return "";
        for (String k : keys) {
            Object v = o.opt(k);
            if (v == null || v == JSONObject.NULL) continue;
            String s = String.valueOf(v).trim();
            if (!s.isEmpty() && !"null".equalsIgnoreCase(s)) return s;
        }
        return "";
    }

    public static double num(JSONObject o, String... keys) {
        if (o == null) return -1;
        for (String k : keys) {
            Object v = o.opt(k);
            if (v instanceof Number) return ((Number) v).doubleValue();
            if (v instanceof String && !((String) v).isEmpty()) {
                try {
                    return Double.parseDouble(((String) v).trim());
                } catch (Exception ignored) { SxLog.quiet("CarState", ignored); }
            }
        }
        return -1;
    }

    /**
     * 发动机状态：ENGINE_ON=点火/行驶，ENGINE_OFF=明确熄火，ENGINE_UNKNOWN=无法判定。
     * 不把 engineStatus / engineSpeed 的残留值当运行证据。
     */
    public static int engineState(JSONObject car) {
        if (car == null || car.length() == 0) return ENGINE_UNKNOWN;
        String fire = str(car, "fireStatus");
        String f = fire.toLowerCase(java.util.Locale.ROOT);
        double speed = num(car, "vehicleSpeed", "speed");
        // 1) 车速明确在行驶（>3km/h）：无论其它字段怎么说都属于运行状态
        if (speed > 3) return ENGINE_ON;
        // 2) fireStatus 是实测最可靠的字段：1=点火运行, 2=熄火
        if ("1".equals(f) || "on".equals(f) || "true".equals(f)
                || "running".equals(f) || "started".equals(f) || "start".equals(f)) {
            return ENGINE_ON;
        }
        if ("2".equals(f) || "0".equals(f) || "off".equals(f) || "false".equals(f)
                || "stopped".equals(f) || "stop".equals(f)) {
            return ENGINE_OFF;
        }
        // 3) fireStatus 缺失/异常值：仅用强证据兜底，否则未知（宁可不自动上锁也不误判）
        double rpm = num(car, "engineSpeed", "engineRPM");
        double es = num(car, "engineStatus");
        if (es >= 0 && es < 0.5 && rpm >= 0 && rpm <= 100) return ENGINE_OFF;
        if (rpm > 1500 && speed > 1) return ENGINE_ON;
        if (es == 1 && rpm > 100) return ENGINE_ON;
        // 4) engineStatus=2 是熄火码：实测快照 2 / 663rpm 时车辆实际已熄火停放，
        //    转速是熄火前残留值，所以这里只认「2」这个状态码，不拿转速反过来否定它
        if (es == 2 && speed <= 3) return ENGINE_OFF;
        // 5) 点火时间是「最近一次点火」的时刻：早于 10 分钟且车没速度，说明早就熄火了，
        //    作为 fireStatus / engineStatus 都缺失时的最后一道兜底（解析失败一律不采信）
        long ign = timeMillis(car, "ignitionTime");
        if (ign > 0 && System.currentTimeMillis() - ign > 10 * 60 * 1000L && speed <= 3) {
            return ENGINE_OFF;
        }
        return ENGINE_UNKNOWN;
    }

    /**
     * 车况自带的时间戳（`checkTime` / `deviceTime` / `terminalTime` / `ignitionTime`）转毫秒。
     * 支持 `yyyy-MM-dd HH:mm:ss`、`yyyy-MM-dd HH:mm`、纯毫秒/秒时间戳；解析不出来返回 -1。
     * 云端不带时区，按车机本地时间理解。
     */
    public static long timeMillis(JSONObject car, String... keys) {
        String s = str(car, keys);
        if (s.isEmpty()) return -1;
        try {
            if (s.matches("\\d{10,13}")) {
                long v = Long.parseLong(s);
                return v < 100000000000L ? v * 1000L : v;
            }
            String norm = s.replace('T', ' ').replace('/', '-');
            if (norm.length() > 19) norm = norm.substring(0, 19);
            String pattern = norm.length() >= 19 ? "yyyy-MM-dd HH:mm:ss" : "yyyy-MM-dd HH:mm";
            java.text.SimpleDateFormat f = new java.text.SimpleDateFormat(pattern, java.util.Locale.CHINA);
            f.setLenient(false);
            return f.parse(norm).getTime();
        } catch (Exception ignored) {
            SxLog.quiet("CarState", ignored);
            return -1;
        }
    }

    /** 车况快照的采集时刻（优先云端时间戳，取不到返回 -1）。 */
    public static long checkTimeMillis(JSONObject car) {
        return timeMillis(car, "checkTime", "deviceTime", "terminalTime");
    }
    /** 发动机状态的中文描述（用于日志 / 界面文案）。 */
    public static String engineLabel(JSONObject car) {
        int s = engineState(car);
        return s == ENGINE_ON ? "运行中" : (s == ENGINE_OFF ? "已熄火" : "无法判定");
    }

    /** 关键字段快照（日志用）。 */
    public static String brief(JSONObject car) {
        if (car == null) return "car=null";
        return "fireStatus=" + str(car, "fireStatus")
                + " engineStatus=" + str(car, "engineStatus")
                + " engineSpeed=" + str(car, "engineSpeed", "engineRPM")
                + " vehicleSpeed=" + str(car, "vehicleSpeed", "speed")
                + " lockedStatus=" + str(car, "lockedStatus", "lockStatus", "doorLockStatus")
                + " doorLocks=" + num(car, "driverDoorLock") + "/" + num(car, "passengerDoorLock")
                + "/" + num(car, "leftRearDoorLock") + "/" + num(car, "rightRearDoorLock")
                + " windows=" + num(car, "diverWindow") + "/" + num(car, "passengerWindow")
                + "/" + num(car, "leftRearWindow") + "/" + num(car, "rightRearWindow")
                + " checkTime=" + str(car, "checkTime", "deviceTime", "terminalTime");
    }
}
