package com.suixing.carctrl.ui

import android.content.Context
import com.suixing.carctrl.ApiBridge
import org.json.JSONObject

/**
 * 业务桥：Compose 页统一走这里，底层是 ApiBridge.dispatch（与蓝牙、钥匙同一套接口），
 * 不另开网络通道，保证两版读数/控车结果一致。
 */
object CarApi {

    suspend fun call(ctx: Context, name: String, params: JSONObject = JSONObject()): JSONObject =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            try {
                JSONObject(ApiBridge(ctx).dispatch(name, params))
            } catch (e: Throwable) {
                JSONObject().put("ok", false).put("error", e.message ?: "调用异常")
            }
        }

    /** wake=true 仅用于手动刷新与指令成功后：先唤醒休眠 T-BOX 再读车况，自动轮询不唤醒 */
    suspend fun status(ctx: Context, wake: Boolean = false): JSONObject =
        call(ctx, "statusSmart", JSONObject().put("wake", wake))

    /** 云端下发的可控指令集：只含这台车实际支持的能力，界面按它决定摆不摆按钮 */
    suspend fun capabilities(ctx: Context): JSONObject = call(ctx, "capabilities")

    /** 只解析一份车辆档案 json，回识别到的 #能力位，不落盘（用于粘贴后先看一眼） */
    suspend fun capsParse(ctx: Context, json: String): JSONObject =
        call(ctx, "capsParse", JSONObject().put("json", json))

    /** 存/清「无硬件预览」配置：传空串即恢复正常；存了之后 capabilities 只按它渲染 */
    suspend fun capsPreview(ctx: Context, json: String): JSONObject =
        call(ctx, "capsPreview", JSONObject().put("json", json))

    /** 控车指令：与 web 版一致，pin 随指令一起带上（没设过就传空串，由云端决定是否要求） */
    suspend fun control(ctx: Context, cmd: String, params: JSONObject? = null): JSONObject {
        val req = JSONObject().put("cmd", cmd).put("pin", SxPrefs.pin(ctx))
        if (params != null) req.put("params", params)
        return call(ctx, "exec", req)
    }

    /**
     * 控制空调：按 OpenAir / CloseAir 指令规范下发
     * 开：{temperature, airTempSupplement:"0", airModel(0自动/1制冷/2制热/3通风), windPower(1..8)}
     * 关：{airStatus:0}
     */
    suspend fun air(ctx: Context, on: Boolean, temp: Int? = null, mode: Int = 0, wind: Int = 3): JSONObject {
        val p = JSONObject()
        if (on) {
            p.put("temperature", temp ?: 24)
            p.put("airTempSupplement", "0")
            p.put("airModel", mode)
            p.put("windPower", wind)
        } else {
            p.put("airStatus", 0)
        }
        return control(ctx, if (on) "OpenAir" else "CloseAir", p)
    }

    suspend fun setPin(ctx: Context, pin: String): JSONObject =
        call(ctx, "setPin", JSONObject().put("pin", pin))

    /**
     * 拍照这类「下发即算完成、结果要去相册看」的指令：
     * 云端偶尔要等很久（多次签名请求叠加），UI 不能一直挂着「下发中」，
     * 到点直接放行；但超时不等于成功，必须如实提示未确认，由用户在相册核实。
     */
    suspend fun controlSoft(ctx: Context, cmd: String, waitMs: Long = 25_000): JSONObject {
        val r = kotlinx.coroutines.withTimeoutOrNull(waitMs) { control(ctx, cmd) }
        return r ?: JSONObject().put("ok", false).put("timeout", true)
            .put("msg", "云端响应超时，未能确认指令已下发，请勿连续重试，稍后进相册核实")
    }

    suspend fun photos(ctx: Context, page: Int = 0, size: Int = 40): JSONObject =
        call(ctx, "photos", JSONObject().put("pageIndex", page).put("pageSize", size))

    suspend fun bleExec(ctx: Context, cmd: String): JSONObject =
        call(ctx, "bleExec", JSONObject().put("cmd", cmd))

    suspend fun bleStatus(ctx: Context): JSONObject = call(ctx, "bleStatus")

    /** 缺蓝牙权限时直接拉起系统授权弹窗（扫描/连接是运行时权限，必须用户点同意）。 */
    suspend fun blePerm(ctx: Context): JSONObject = call(ctx, "blePerm")

    suspend fun bleProvision(ctx: Context): JSONObject = call(ctx, "bleEnsureKey", JSONObject().put("force", true))

    /** 车机地址支持用户手填绑定，也可通过自动找车（bleAutoFind）扫描发现后绑定。 */
    suspend fun bleBindMac(ctx: Context, mac: String): JSONObject =
        call(ctx, "bleBindMac", JSONObject().put("mac", mac))

    /** 按已绑定地址做一次建链验证（不发控车指令）。 */
    suspend fun bleAutoBind(ctx: Context): JSONObject = call(ctx, "bleAutoBind")

    /** 自动找车：后台扫描 + 逐地址探测确认车机，命中即绑定。 */
    suspend fun bleAutoFind(ctx: Context): JSONObject = call(ctx, "bleAutoFind")

    suspend fun bleAutoFindStatus(ctx: Context): JSONObject = call(ctx, "bleAutoFindStatus")

    /** 意见反馈：匿名通道可用时直接建单，否则返回 needWeb + 预填链接。 */
    suspend fun feedback(ctx: Context, title: String, text: String): JSONObject =
        call(ctx, "feedback", JSONObject().put("title", title).put("text", text))

    /** 反馈入口的环境信息：anonymous 表示是否已配置匿名通道。 */
    suspend fun feedbackEnv(ctx: Context): JSONObject = call(ctx, "feedbackEnv")

    /** 清除已绑定车机地址（绑错了用它恢复）。 */
    suspend fun bleClearMac(ctx: Context): JSONObject = call(ctx, "bleClearMac")

    suspend fun setAutoUnlock(ctx: Context, on: Boolean): JSONObject =
        call(ctx, "bleAutoUnlock", JSONObject().put("enable", on))

    suspend fun setAutoLock(ctx: Context, on: Boolean): JSONObject =
        call(ctx, "bleAutoLock", JSONObject().put("enable", on))

    suspend fun setAutoWindow(ctx: Context, on: Boolean): JSONObject =
        call(ctx, "bleAutoWindow", JSONObject().put("enable", on))

    suspend fun setCtrlMode(ctx: Context, mode: String): JSONObject =
        call(ctx, "bleSetMode", JSONObject().put("mode", mode))

    /** 后台保活状态：是否已加入电池优化白名单（Doze/省电策略下会不会被冻结）。 */
    suspend fun powerStatus(ctx: Context): JSONObject = call(ctx, "blePowerOpt")

    /** 应用内自助加白：拉起系统「允许后台运行」弹窗，不用连电脑。 */
    suspend fun powerRequest(ctx: Context): JSONObject = call(ctx, "blePowerOptRequest")

    /** 冷启动时只问一次，避免反复弹窗。 */
    suspend fun powerAskOnce(ctx: Context): JSONObject = call(ctx, "blePowerOptOnce")

    /** 打开系统「自启动 / 后台运行」管理页（厂商差异大，统一给引导）。 */
    suspend fun openAutoStart(ctx: Context): JSONObject = call(ctx, "openAutoStart")

    suspend fun trajectory(ctx: Context, date: String): JSONObject =
        call(ctx, "trajectory", JSONObject().put("date", date))

    suspend fun carLocation(ctx: Context): JSONObject = call(ctx, "carLocation")

    suspend fun maint(ctx: Context): JSONObject = call(ctx, "maintInfo")

    suspend fun carcheck(ctx: Context): JSONObject = call(ctx, "carcheck")

    suspend fun cars(ctx: Context): JSONObject = call(ctx, "cars")

    suspend fun appInfo(ctx: Context): JSONObject = call(ctx, "appInfo")

    suspend fun tokenInfo(ctx: Context): JSONObject = call(ctx, "oaTokenInfo")

    suspend fun repairUid(ctx: Context): JSONObject = call(ctx, "oaRepairUid")

    suspend fun logout(ctx: Context): JSONObject = call(ctx, "logout")
}

/**
 * 车型映射：车型映射表 `CarModels.all`，与 `web/3D` 目录的 .glb 车型模型对应（含无可视模型的欧尚 A800）。
 *
 * [aliases] 只用于「云端车系名」的写法比对（大写、去空格后做完整包含，取最长命中），
 * 不参与 VIN 扫描；[notice] 是公告型号（VIN 第 4–8 位常见写法），只填有把握的。
 */
data class CarModel(
    val key: String,
    val code: String,
    val file: String?,
    val name: String,
    val power: String,
    val aliases: List<String> = emptyList(),
    val notice: List<String> = emptyList()
) {
    val powerLabel: String
        get() = when (power) {
            "phev" -> "插电混动"
            "hev" -> "油电混动"
            "ev" -> "纯电"
            else -> "燃油"
        }
}

object CarModels {
    /** 判定等级：数字越大越可信。写进本地偏好后，只有更高等级才有资格改写已定的车型 */
    const val RANK_GUESS = 0      // 公告型号命中或直接兜底
    const val RANK_SERIES = 1     // 云端车系名命中
    const val RANK_CODE = 2       // 云端车型码精确命中
    const val RANK_MANUAL = 3     // 用户在「我的 → 外观」里手动选过

    // 车系名以长安官网 car_model_json.js 的 car_model_code 为准（C211-3=逸动PLUS、C589=逸达、
    // S202MCA=UNI-T、S203-3=第三代CS55PLUS、S311-3(2)=CS75PLUS智慧冠军版、CD569=UNI-K、C281=UNI-V高能版）
    val all = listOf(
        CarModel("c211", "C211", "C211.glb", "逸动 PLUS", "fuel", listOf("逸动 PLUS", "逸动", "EADO PLUS", "EADO")),
        CarModel("c281", "C281", "C281.glb", "UNI-V", "fuel", listOf("UNI-V", "UNIV"), listOf("SC7154")),
        CarModel("c281_p", "C281 P", "C281_P.glb", "UNI-V 插混", "phev", listOf("UNI-V iDD", "UNI-V 智电", "UNIV iDD")),
        CarModel("c589", "C589", "C589.glb", "逸达", "fuel", listOf("逸达", "第三代逸动", "YIDA")),
        CarModel("cd569", "CD569", "CD569.glb", "UNI-K", "fuel", listOf("UNI-K", "UNIK")),
        CarModel("s202", "S202", "S202.glb", "UNI-T", "fuel", listOf("UNI-T", "UNIT", "UNI-T 运动版")),
        CarModel("s203", "S203", "S203.glb", "CS55 PLUS", "fuel", listOf("CS55 PLUS", "CS55PLUS", "第三代CS55PLUS")),
        CarModel("s311", "S311", "S311.glb", "CS75 PLUS", "fuel", listOf("CS75 PLUS", "CS75PLUS", "CS75PLUS 冠军版")),
        CarModel("s311_p", "S311 P", "S311_P.glb", "CS75 PLUS 插混", "phev", listOf("CS75 PLUS 插混", "CS75PLUS PHEV")),
        CarModel("s311mca", "S311MCA", "S311MCA.glb", "CS75 PLUS 智慧冠军版", "fuel", listOf("CS75 PLUS 智慧冠军版", "CS75PLUS 冠军版")),
        CarModel("v301", "V301", null, "欧尚 A800", "fuel", listOf("欧尚 A800", "A800"))
    )

    fun byKey(key: String?): CarModel = all.firstOrNull { it.key == key } ?: all[1]

    /** 比对用写法：大写、去掉半角与全角空格 */
    private fun norm(s: String?): String =
        (s ?: "").uppercase().replace(" ", "").replace("\u3000", "").trim()

    /**
     * 车型识别，返回「车型 + 可信等级」。
     *
     * 顺序固定为：云端车型码精确比对 → 云端车系名比对 → 公告型号 → 兜底 UNI-V。
     * 早期版本把所有字段拼成一串再对每个代号做子串扫描，VIN 的工厂码或序列号里
     * 撞上 `S202` 这类片段就会被判成别的车；这里不再对 VIN 全文扫描。
     */
    fun guess(vin: String?, modelCode: String?, seriesName: String? = null): Pair<CarModel, Int> {
        val code = norm(modelCode)
        if (code.isNotEmpty()) {
            val exact = all.firstOrNull { it.file != null && norm(it.code) == code }
                ?: all.firstOrNull {
                    val c = norm(it.code)
                    it.file != null && c.isNotEmpty() && code.length > c.length &&
                        (code.startsWith("${c}-") || code.startsWith("${c}_") || code.startsWith("${c}/"))
                }
            if (exact != null) return exact to RANK_CODE
        }

        val series = norm(seriesName)
        if (series.isNotEmpty()) {
            var best: CarModel? = null
            var bestLen = 0
            for (m in all) {
                if (m.file == null) continue
                for (alias in listOf(m.name) + m.aliases) {
                    val k = norm(alias)
                    if (k.length <= bestLen) continue
                    if (series.contains(k)) {
                        best = m
                        bestLen = k.length
                    }
                }
            }
            if (best != null) return best to RANK_SERIES
        }

        val v = norm(vin)
        if (v.isNotEmpty()) {
            for (m in all) {
                if (m.file == null) continue
                for (n in m.notice) {
                    val k = norm(n)
                    if (k.isNotEmpty() && v.contains(k)) return m to RANK_GUESS
                }
            }
        }
        return all[1] to RANK_GUESS
    }

    private const val SP = "sx_native_ui"
    private const val K_MODEL = "car_model"
    private const val K_RANK = "car_rank"
    private const val K_MANUAL = "car_manual"

    fun selected(ctx: Context): CarModel {
        val sp = ctx.getSharedPreferences(SP, Context.MODE_PRIVATE)
        return byKey(sp.getString(K_MODEL, null))
    }

    /** 手动选车型：只改本地显示的车模，不参与任何控车指令与能力判定 */
    fun select(ctx: Context, m: CarModel) {
        ctx.getSharedPreferences(SP, Context.MODE_PRIVATE).edit()
            .putString(K_MODEL, m.key)
            .putInt(K_RANK, RANK_MANUAL)
            .putBoolean(K_MANUAL, true)
            .apply()
    }

    fun isManual(ctx: Context): Boolean =
        ctx.getSharedPreferences(SP, Context.MODE_PRIVATE).getBoolean(K_MANUAL, false)

    /** 放开手动锁定：回到按车辆档案自动识别，下次刷新车况时重算 */
    fun resetAuto(ctx: Context) {
        ctx.getSharedPreferences(SP, Context.MODE_PRIVATE).edit()
            .putBoolean(K_MANUAL, false)
            .putInt(K_RANK, RANK_GUESS)
            .apply()
    }

    /**
     * 首次拿到车况时定车型；之后只有「更可信的信号」才有资格纠正一次。
     * 手动选过的不再被自动覆盖。
     */
    fun autoPick(ctx: Context, vin: String?, confCode: String?, seriesName: String? = null): CarModel {
        val sp = ctx.getSharedPreferences(SP, Context.MODE_PRIVATE)
        val cur = sp.getString(K_MODEL, null)
        if (cur != null && sp.getBoolean(K_MANUAL, false)) return byKey(cur)
        val (m, rank) = guess(vin, confCode, seriesName)
        if (cur == null) {
            sp.edit().putString(K_MODEL, m.key).putInt(K_RANK, rank).apply()
            return m
        }
        if (rank > sp.getInt(K_RANK, RANK_GUESS)) {
            sp.edit().putString(K_MODEL, m.key).putInt(K_RANK, rank).apply()
            return m
        }
        return byKey(cur)
    }
}
