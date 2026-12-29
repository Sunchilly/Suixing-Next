package com.suixing.carctrl.ui.feature.control

import org.json.JSONObject

/**
 * 控车能力目录：一台车摆哪些按钮，完全由「车辆功能配置」里的 #能力位 决定，不按车型写死。
 * 官方同一套：能力位 -> 本地按钮目录 -> 按钮；这里把官方目录裁成随行需要的那部分。
 *
 * 规则：
 * 1. capKeys 命中任一且值为 1 -> 显示；命中项全为 0、或这台车的配置里根本没有这些键 -> 隐藏（缺失即不支持）。
 * 2. core=true 的基础指令（解锁/闭锁/车窗/寻车）例外：能力位缺失时也显示，避免配置没拉到就什么都不能点。
 * 3. pending=true 的节点参数语义尚未实测（或官方没有对应能力位），一律不展示。
 * 4. 需要额外界面（温度滑杆、通道、地图）的节点不在本目录，走各自卡片。
 *
 * 能力位键名以车辆档案实际下发为准，不要凭印象写；键名对不上会表现为「这台车看不到这个按钮」。
 */
internal enum class CapGroup(val title: String) {
    BODY("车身"),
    WINDOW("车窗"),
    AIR("空调"),
    COMFORT("舒适"),
    ENERGY("能源"),
    SMART("智能"),
    SAFETY("安全")
}

internal data class CapNode(
    val id: String,
    val label: String,
    val group: CapGroup,
    val cmd: String,
    val capKeys: List<String>,
    val params: Map<String, String> = emptyMap(),
    val warn: Boolean = false,
    /** 基础指令：能力位缺失时仍然展示（解锁/闭锁/车窗/寻车这类每台车都有） */
    val core: Boolean = false,
    val pending: Boolean = false
)

internal object CapCatalog {

    /** 已确认可下发的节点 */
    private val stable: List<CapNode> = listOf(
        // 车身
        CapNode("unlock", "解锁", CapGroup.BODY, "UnLockDoor", listOf("#doorBtn"), core = true),
        CapNode("lock", "闭锁", CapGroup.BODY, "LockDoor", listOf("#doorBtn"), core = true),
        CapNode("trunkOpen", "开尾门", CapGroup.BODY, "OpenTrunk", listOf("#trunkBtn"), warn = true),
        CapNode("trunkClose", "关尾门", CapGroup.BODY, "CloseTrunk", listOf("#trunkBtn")),
        CapNode("search", "寻车", CapGroup.BODY, "RemoteSearchCar", listOf("#OklightBtn"), core = true),
        CapNode("flash", "闪灯", CapGroup.BODY, "FlashLight", listOf("#OklightBtn")),
        CapNode("horn", "鸣笛", CapGroup.BODY, "Whistle", listOf("#OklightBtn"), warn = true),
        CapNode("engineOn", "远程启动", CapGroup.BODY, "OpenEngine", listOf("#engineBtn", "#openEngine"), warn = true),
        CapNode("engineOff", "远程熄火", CapGroup.BODY, "CloseEngine", listOf("#engineBtn", "#closeEngine"), warn = true),
        CapNode("sunroofOpen", "开天窗", CapGroup.BODY, "OpenDormer", listOf("#sunroofOpen", "#dormerBtn")),
        CapNode("sunroofClose", "关天窗", CapGroup.BODY, "CloseDormer", listOf("#sunroofClose", "#dormerBtn")),
        CapNode("prepare", "备车", CapGroup.BODY, "carPrepare", listOf("#carPrepare"), warn = true),
        CapNode("smartSearch", "智能寻车", CapGroup.BODY, "SmartCarSearch", listOf("#smartCarSearch")),

        // 车窗
        CapNode("winOpen", "开车窗", CapGroup.WINDOW, "OpenWindow", listOf("#windowBtn", "#windowOpen"), core = true),
        CapNode("winClose", "关车窗", CapGroup.WINDOW, "CloseWindow", listOf("#windowBtn", "#windowClose"), core = true),
        CapNode(
            "winSlit", "车窗留缝", CapGroup.WINDOW, "WindowSlit",
            listOf(
                "#WindowSeamsBtn", "#windowWarping", "#windowSeams", "#WindowSlit",
                "#windowSlit", "#windowGap", "#WindowGap", "#windowWarp"
            ),
            core = true
        ),

        // 空调（温度/风量走空调卡片，这里只放开关）
        CapNode("airOn", "开空调", CapGroup.AIR, "OpenAir", listOf("#airBtn", "#OSAirBtn")),
        CapNode("airOff", "关空调", CapGroup.AIR, "CloseAir", listOf("#airBtn", "#OSAirBtn")),

        // 舒适
        CapNode("swHeatOn", "方向盘加热", CapGroup.COMFORT, "SteeringWheelHeating",
            listOf("#SteeringWheelHeat"), params = mapOf("steeringWheelHeating" to "1")),
        CapNode("swHeatOff", "方向盘停热", CapGroup.COMFORT, "SteeringWheelHeating",
            listOf("#SteeringWheelHeat"), params = mapOf("steeringWheelHeating" to "0")),
        CapNode("lightShowOn", "灯光秀开", CapGroup.COMFORT, "musicLightShow",
            listOf("#MusicLightShow"), params = mapOf("openOrClose" to "1"), warn = true),
        CapNode("lightShowOff", "灯光秀关", CapGroup.COMFORT, "musicLightShow",
            listOf("#MusicLightShow"), params = mapOf("openOrClose" to "0"), warn = true),

        // 能源
        CapNode("chargeGun", "慢充枪解锁", CapGroup.ENERGY, "unlockChargingGun", listOf("#chargeLock")),
        CapNode("elecLockOn", "电子锁上锁", CapGroup.ENERGY, "ControlElectronicLock",
            listOf("#chargeLock"), params = mapOf("lockOrUnlock" to "0")),
        CapNode("elecLockOff", "电子锁解锁", CapGroup.ENERGY, "ControlElectronicLock",
            listOf("#chargeLock"), params = mapOf("lockOrUnlock" to "1")),
        CapNode("chargeStart", "开始充电", CapGroup.ENERGY, "AcChargeStartStopSet",
            listOf("#OsChargeMg"), params = mapOf("acChargeStatus" to "1"), warn = true),
        CapNode("chargeStop", "停止充电", CapGroup.ENERGY, "AcChargeStartStopSet",
            listOf("#OsChargeMg"), params = mapOf("acChargeStatus" to "0")),
        CapNode("autoUnlockOn", "自动解锁开", CapGroup.ENERGY, "AcChargeAutoUnlockSet",
            listOf("#OsChargeMg"), params = mapOf("acLockStatus" to "2")),
        CapNode("autoUnlockOff", "自动解锁关", CapGroup.ENERGY, "AcChargeAutoUnlockSet",
            listOf("#OsChargeMg"), params = mapOf("acLockStatus" to "1")),
        CapNode("dischargeOn", "对外放电", CapGroup.ENERGY, "AcDischargeSwitchSet",
            listOf("#reversePowerSupply"), params = mapOf("openChargeStatus" to "2"), warn = true),
        CapNode("dischargeOff", "停止放电", CapGroup.ENERGY, "AcDischargeSwitchSet",
            listOf("#reversePowerSupply"), params = mapOf("openChargeStatus" to "1"), warn = true),

        // 安全
        CapNode("uvOn", "紫外杀菌", CapGroup.SAFETY, "openUltraVioletLight", listOf("#uvgi"), warn = true),
        CapNode("uvOff", "关闭杀菌", CapGroup.SAFETY, "closeUltraVioletLight", listOf("#uvgi"))
    )

    /** 参数语义待实测 / 官方无独立能力位的节点：先不露按钮 */
    private val pendingOnly: List<CapNode> = listOf(
        CapNode("sunroofWarp", "天窗起翘", CapGroup.BODY, "SkyWindowLiftUp",
            listOf("#sunroofWarping", "#SkylightWarpingBtn"), pending = true),
        CapNode("defrost", "前除霜", CapGroup.AIR, "OpenAir",
            listOf("#frontDefrost"), params = mapOf("frontDefrostStatus" to "1"), pending = true),
        CapNode("purifier", "空气净化", CapGroup.AIR, "OpenClosePurifier",
            listOf("#airPurification", "#newPurification", "#purificationBtn"), params = mapOf("airPurifierStatus" to "1"), pending = true),
        CapNode("seatHeat", "座椅加热", CapGroup.COMFORT, "SeatHeating", listOf("#seatBtn"), pending = true),
        CapNode("seatVent", "座椅通风", CapGroup.COMFORT, "SeatVentilation", listOf("#seatBtn"), pending = true),
        CapNode("fragrance", "香氛", CapGroup.COMFORT, "OpenFragrance", listOf("#Fragrance"), pending = true),
        CapNode("lowPowerOn", "低电启动开", CapGroup.ENERGY, "LowPowerStartEngineSet",
            listOf("#carPowerSavingPattern"), params = mapOf("lowPowerStatus" to "2"), warn = true, pending = true),
        CapNode("lowPowerOff", "低电启动关", CapGroup.ENERGY, "LowPowerStartEngineSet",
            listOf("#carPowerSavingPattern"), params = mapOf("lowPowerStatus" to "1"), pending = true),
        CapNode("sentry", "保镖模式", CapGroup.SAFETY, "setSentryMode",
            listOf("#sentinelMode", "#sentinelModeV2"), pending = true),
        CapNode("noKeyDrive", "无钥匙驾驶", CapGroup.SAFETY, "UnlockKeyDriving",
            listOf("#noKeyDrive", "#unlockKeyDrivingStatus"), pending = true)
    )

    /** 全部节点（含 pending，供计数用） */
    fun all(): List<CapNode> = stable + pendingOnly

    /** 实际展示的节点：按能力位过滤，pending 一律不展示 */
    fun visible(
        caps: JSONObject?,
        bleOnly: Boolean = false,
        supportedCmds: Set<String> = emptySet()
    ): List<CapNode> =
        stable.filter { allows(caps, it, supportedCmds) }
            .filter { !bleOnly || it.cmd in bleCapable }

    /**
     * 能力位判定：能力位为 1 或控制指令清单明确包含该指令时显示；显式能力位为 0 优先隐藏。
     * core 基础指令不受配置缺失影响，避免配置没拉到时连解锁都点不了。
     */
    fun allows(caps: JSONObject?, node: CapNode, supportedCmds: Set<String> = emptySet()): Boolean {
        // 基础控车指令沿用既有口径：能力位缺失或为 0 都不在本地隐藏，避免配置来源异常时无法控车；
        // 服务端返回 invalid 时仍由界面置灰/过滤。
        if (node.core) return true
        if (caps != null) {
            var explicitOff = false
            for (k in node.capKeys) {
                if (!caps.has(k)) continue
                val v = caps.optInt(k, 0)
                if (v == 1) return true
                if (v == 0) explicitOff = true
            }
            if (explicitOff) return false
        }
        return node.cmd in supportedCmds
    }

    /** 当前通道下被能力位关掉的节点数（用于「已隐藏 N 项」提示，不能拿全部通道去比） */
    fun deniedCount(
        caps: JSONObject?,
        bleOnly: Boolean = false,
        supportedCmds: Set<String> = emptySet()
    ): Int =
        stable.count {
            (!bleOnly || it.cmd in bleCapable) && !allows(caps, it, supportedCmds)
        }

    /** 按分组聚合，保持枚举顺序；空组不返回 */
    fun grouped(
        caps: JSONObject?,
        bleOnly: Boolean = false,
        supportedCmds: Set<String> = emptySet()
    ): List<Pair<CapGroup, List<CapNode>>> {
        val nodes = visible(caps, bleOnly, supportedCmds)
        return CapGroup.values().map { g -> g to nodes.filter { it.group == g } }
            .filter { it.second.isNotEmpty() }
    }

    /** 节点 -> 按钮模型；参数为空时传 null，避免给云端塞空字段 */
    fun toCmd(node: CapNode): Cmd {
        val p = if (node.params.isEmpty()) null else JSONObject().apply {
            node.params.forEach { (k, v) -> put(k, v) }
        }
        return Cmd(cmd = node.cmd, label = node.label, warn = node.warn, params = p, id = node.id)
    }
}
