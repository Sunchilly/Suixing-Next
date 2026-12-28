package com.suixing.carctrl.ui

import com.suixing.carctrl.ui.*
import com.suixing.carctrl.ui.feature.status.*
import com.suixing.carctrl.ui.feature.control.*
import com.suixing.carctrl.ui.feature.photo.*
import com.suixing.carctrl.ui.feature.trace.*
import com.suixing.carctrl.ui.feature.maint.*
import com.suixing.carctrl.ui.feature.mine.*

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.sp

/* ============================ 车况 ============================ */

/** 车漆与车牌：本地偏好，存在 sx_native_ui（与车型映射同一份 SP） */
object SxPrefs {
    private const val SP = "sx_native_ui"

    /** 7 种车漆，与 web 版 PAINTS 一一对应 */
    val paints = listOf(
        "珍珠白" to 0xF4F5F7, "星耀银" to 0xBFC4CC, "深空灰" to 0x5C616B,
        "曜夜黑" to 0x14161B, "炽焰红" to 0xB3121C, "星际蓝" to 0x1D4E8F,
        "安第斯灰" to 0x3A3F44
    )

    fun paint(ctx: Context): Int =
        ctx.getSharedPreferences(SP, Context.MODE_PRIVATE).getInt("paint", 0xF4F5F7)

    fun setPaint(ctx: Context, color: Int) {
        ctx.getSharedPreferences(SP, Context.MODE_PRIVATE).edit().putInt("paint", color).apply()
    }

    fun paintName(color: Int): String =
        paints.firstOrNull { it.second == color }?.first ?: "珍珠白"

    fun plate(ctx: Context): String =
        ctx.getSharedPreferences(SP, Context.MODE_PRIVATE).getString("plate", "").orEmpty()

    fun setPlate(ctx: Context, s: String) {
        ctx.getSharedPreferences(SP, Context.MODE_PRIVATE).edit()
            .putString("plate", s.trim().take(8)).apply()
    }

    /**
     * 车辆昵称：原生层从云端车辆列表取 `carName` / `nickName`，统一写进 carctrl 这份 SP，
     * 桌面卡片也读同一个键，保证卡片和车况页显示一致。取不到就用中性名，不拿车型名顶替。
     */
    fun carNick(ctx: Context): String {
        val n = ctx.getSharedPreferences("carctrl", Context.MODE_PRIVATE)
            .getString("carName", "").orEmpty().trim()
        return n.ifEmpty { "我的爱车" }
    }

    /** 控车码：车主在车机或客户端设置的 4~6 位数字，云端控车时随指令一起校验 */
    fun pin(ctx: Context): String =
        ctx.getSharedPreferences(SP, Context.MODE_PRIVATE).getString("pin", "").orEmpty()

    fun setPin(ctx: Context, s: String) {
        ctx.getSharedPreferences(SP, Context.MODE_PRIVATE).edit()
            .putString("pin", s.trim().take(6)).apply()
    }

    /** 油箱容量（L）：云端不下发时才用这个手填值，未填为 0 */
    fun tank(ctx: Context): Float =
        ctx.getSharedPreferences(SP, Context.MODE_PRIVATE).getFloat("tank", 0f)

    fun setTank(ctx: Context, v: Float) {
        ctx.getSharedPreferences(SP, Context.MODE_PRIVATE).edit().putFloat("tank", v).apply()
    }

    /** 云端下发的油箱容量（L）：拿到就存下来，0 表示云端没给 */
    fun cloudTank(ctx: Context): Float =
        ctx.getSharedPreferences(SP, Context.MODE_PRIVATE).getFloat("tank_cloud", 0f)

    fun setCloudTank(ctx: Context, v: Float) {
        ctx.getSharedPreferences(SP, Context.MODE_PRIVATE).edit().putFloat("tank_cloud", v).apply()
    }

    /** 车型内置的油箱容量（L）：云端没给、用户也没填时的兜底值，0 表示该车型未知 */
    fun builtinTank(ctx: Context): Float =
        ctx.getSharedPreferences(SP, Context.MODE_PRIVATE).getFloat("tank_builtin", 0f)

    fun setBuiltinTank(ctx: Context, v: Float) {
        ctx.getSharedPreferences(SP, Context.MODE_PRIVATE).edit().putFloat("tank_builtin", v).apply()
    }

    /** 空调偏好：温度 18~32、模式 0自动/1制冷/2制热/3通风、风量 1~8 档 */
    fun acTemp(ctx: Context): Int =
        ctx.getSharedPreferences(SP, Context.MODE_PRIVATE).getInt("ac_temp", 24).coerceIn(18, 32)

    fun acMode(ctx: Context): Int =
        ctx.getSharedPreferences(SP, Context.MODE_PRIVATE).getInt("ac_mode", 0).coerceIn(0, 3)

    fun acWind(ctx: Context): Int =
        ctx.getSharedPreferences(SP, Context.MODE_PRIVATE).getInt("ac_wind", 3).coerceIn(1, 8)

    fun setAc(ctx: Context, temp: Int, mode: Int, wind: Int) {
        ctx.getSharedPreferences(SP, Context.MODE_PRIVATE).edit()
            .putInt("ac_temp", temp.coerceIn(18, 32))
            .putInt("ac_mode", mode.coerceIn(0, 3))
            .putInt("ac_wind", wind.coerceIn(1, 8)).apply()
    }
}

/* ============================ 车灯 ============================ */

/**
 * 车模车灯状态：控车页把「开灯 / 闪灯 / 灯光秀」发出去之后写这里，
 * 车况页的 3D 车模按这里的值点亮灯件，两个页面靠 SP 对齐（不需要跨页传引用）。
 *
 * 闪灯是一次性动作，只存一个截止时间戳：到点自动灭，不会一直亮着。
 */
object SxLights {
    private const val SP = "sx_native_ui"
    private const val K_ON = "lamp_on"
    private const val K_FLASH_UNTIL = "lamp_flash_until"

    /** 当前是否应当点亮 */
    fun current(ctx: Context): Boolean {
        val sp = ctx.getSharedPreferences(SP, Context.MODE_PRIVATE)
        if (System.currentTimeMillis() < sp.getLong(K_FLASH_UNTIL, 0L)) return true
        return sp.getBoolean(K_ON, false)
    }

    fun on(ctx: Context) {
        ctx.getSharedPreferences(SP, Context.MODE_PRIVATE).edit()
            .putBoolean(K_ON, true).putLong(K_FLASH_UNTIL, 0L).apply()
    }

    fun off(ctx: Context) {
        ctx.getSharedPreferences(SP, Context.MODE_PRIVATE).edit()
            .putBoolean(K_ON, false).putLong(K_FLASH_UNTIL, 0L).apply()
    }

    /** 闪灯：亮 ms 毫秒后自己回来，不改变常亮开关 */
    fun flash(ctx: Context, ms: Long = 1600L) {
        ctx.getSharedPreferences(SP, Context.MODE_PRIVATE).edit()
            .putLong(K_FLASH_UNTIL, System.currentTimeMillis() + ms).apply()
    }

    /** 控车指令下发成功后的车模联动；不认识的指令直接忽略 */
    fun noteCommand(ctx: Context, cmd: String, params: org.json.JSONObject?) {
        when (cmd) {
            "FlashLight" -> flash(ctx)
            // 寻车是鸣笛 + 双闪，给一段稍长的闪烁
            "RemoteSearchCar" -> flash(ctx, 3200L)
            "musicLightShow" -> {
                val p = params ?: org.json.JSONObject()
                val v = p.optString("openOrClose", p.optString("value", "1"))
                if (v == "0" || v.equals("off", true)) off(ctx) else on(ctx)
            }
        }
    }
}


