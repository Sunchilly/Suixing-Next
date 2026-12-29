package com.suixing.carctrl.ui

import android.content.Context
import com.suixing.carctrl.CarState
import org.json.JSONObject
import java.util.Locale

/**
 * 车况快照：与 `CarState` 判定口径一致，
 * 避免不同页面读出不同数字。
 */
data class CarSnapshot(
    val fuelLiters: Double? = null,
    val rangeKm: Double? = null,
    val mileageKm: Double? = null,
    val avgFuel: Double? = null,
    val avgElec: Double? = null,
    val soc: Double? = null,
    val evRangeKm: Double? = null,
    val totalRangeKm: Double? = null,
    /** 充电：chargeOn 为 null 表示车端/云端没给这个字段（燃油车），界面就不显示这一行 */
    val chargeOn: Boolean? = null,
    val chargeGunIn: Boolean = false,
    val chargeLeftMin: Double? = null,
    val locked: Boolean = false,
    val engineLabel: String = "无法判定",
    val doorsOpen: List<String> = emptyList(),
    val windowsOpen: List<String> = emptyList(),
    val trunkOpen: Boolean = false,
    val hoodOpen: Boolean = false,
    val tires: List<Tire> = emptyList(),
    val acOn: Boolean? = null,
    val acSetTemp: Double? = null,
    val inTemp: Double? = null,
    val outTemp: Double? = null,
    val plate: String = "",
    val fuelPct: Double? = null,
    val fuelFullKm: Double? = null,
    val vin: String = "",
    val confCode: String = "",
    /** 云端车系名（如「UNI-K」）：比串在一串里扫 VIN 更可靠，用于车型识别 */
    val seriesName: String = "",
    val lat: Double? = null,
    val lng: Double? = null,
    val coordSystem: CoordSystem = CoordSystem.GCJ02,
    val address: String = "",
    val updatedAt: String = "",
    val error: String? = null,
    /** 首次登录后车辆列表仍在同步：界面只显示中性等待文案，不弹技术报错 */
    val syncing: Boolean = false,
    /** 未登录或登录态失效：车况页显示「请先登录」入口，不进入车辆同步态 */
    val needLogin: Boolean = false
) {
    val tireWarn: Int get() = tires.count { it.warn }
}

data class Tire(val pos: String, val label: String, val kpa: Double?, val warn: Boolean)

object CarData {

    suspend fun load(ctx: Context, wake: Boolean = false): CarSnapshot {
        val root = CarApi.status(ctx, wake)
        if (!root.optBoolean("ok", false)) {
            if (root.optBoolean("needLogin", false)) {
                return CarSnapshot(error = "请先登录后查看车况", needLogin = true)
            }
            if (root.optBoolean("authExpired", false)) {
                return CarSnapshot(error = "登录已过期，点下方「登录」继续", needLogin = true)
            }
            // 已登录但 carId 尚未同步：中性等待 + 短重试，绝不显示未登录提示
            if (root.optBoolean("pendingCarId", false)) return CarSnapshot(syncing = true)
            val raw = root.optString("error", "")
            val msg = when {
                raw.contains("carId", true) -> "正在同步车辆信息，请稍候"
                raw.isNotEmpty() -> raw
                else -> "车况获取失败"
            }
            return CarSnapshot(error = msg, syncing = raw.contains("carId", true))
        }
        val car = root.optJSONObject("carStatus")
        if (car == null || car.length() == 0) return CarSnapshot(error = "云端未返回车况")
        // 车牌：carStatus 不带，走官方车辆列表 cars（plateNumber），按 carId 对齐
        val plate = str(car, "license", "plateNumber").ifEmpty {
            plateFromCars(ctx, str(car, "carId"))
        }

        val location = locationOf(car, CoordSystem.GCJ02)

        val doors = listOf(
            "driverDoor" to "主驾", "passengerDoor" to "副驾",
            "leftRearDoor" to "左后", "rightRearDoor" to "右后"
        ).filter { (k, _) -> num(car, k) == 1.0 }.map { it.second }

        // 车窗口径与自动关窗共用 CarState.windowsOpenNames（0=关、1=开），避免两处判定走样
        val windows = com.suixing.carctrl.CarState.windowsOpenNames(car)

        val tires = listOf(
            listOf("lfTyrePressure", "lfPressureWarning") to ("lf" to "左前"),
            listOf("rfTyrePressure", "rfPressureWarning") to ("rf" to "右前"),
            listOf("lrTyrePressure", "lrPressureWarning") to ("lr" to "左后"),
            listOf("rrTyrePressure", "rrPressureWarning") to ("rr" to "右后")
        ).map { (ks, name) ->
            val kpa = num(car, ks[0])
            val warnFlag = num(car, ks.getOrElse(1) { "" }) == 1.0
            val bad = kpa != null && (kpa < 180 || kpa > 290)
            Tire(name.first, name.second, kpa, warnFlag || bad)
        }

        val acRaw = num(car, "airStatus")
        val fuel = numFirst(car, "fuelLeftover", "fuelLiter")
        val range = numFirst(car, "remainedOilMile", "range", "remainingRange", "driveRange")
        // 油量百分比：云端给了就直接用，没给才按剩余升数 ÷ 容量折算
        val cloudPct = numFirst(
            car, "remainingFuel", "oilPercent", "fuelPercent", "fuelLeftoverPercent",
            "oilLeftPercent", "fuelRatio", "oilMassPercent"
        )
        // 油箱容量：云端给了就用云端，取不到才用内置兜底值，不需要用户手填
        val tankCap = numFirst(
            car, "tankCapacity", "fuelTankCapacity", "oilBoxCapacity", "fuelTankVolume",
            "tankVolume", "fuelCapacity", "oilTankCapacity"
        )?.takeIf { it in 20.0..150.0 }
        if (tankCap != null) SxPrefs.setCloudTank(ctx, tankCap.toFloat())
        // 车型内置容量：云端既不下发容量、用户也没填过时用它兜底，
        // 否则会退回云端那个粗粒度百分比（10L÷50L=20%，云端却给 25），显示与实际升数对不上
        val builtinTank = builtinTank(car)
        if (builtinTank != null) SxPrefs.setBuiltinTank(ctx, builtinTank.toFloat())
        // 优先级：云端容量 → 用户手填容量 → 车型内置容量；三者都没有就不猜，百分比留空
        val tank = tankCap
            ?: SxPrefs.tank(ctx).toDouble().takeIf { it in 20.0..150.0 }
            ?: builtinTank
        // 百分比：有容量又有升数就按容量折算（容量比云端的粗粒度百分比可信），
        // 只有这两者缺一个时才退回云端下发的百分比
        val pct = if (tank != null && fuel != null) {
            (fuel / tank * 100).coerceIn(0.0, 100.0)
        } else {
            cloudPct?.takeIf { it in 0.0..100.0 }
        }
        val avgFuelVal = numFirst(car, "fuelConsumption100km")
        // 满油续航：有容量和百公里油耗就按 容量÷油耗×100 算，否则用 续航÷百分比 反推
        val full = when {
            tank != null && avgFuelVal != null && avgFuelVal > 0 -> tank / avgFuelVal * 100
            pct != null && pct > 3 && range != null -> range / (pct / 100)
            else -> null
        }

        // 充电状态：字段存在才认，燃油车没有这些键就不显示
        val chgRaw = numFirst(
            car, "chargeStatus", "chargerStatus", "batteryChargeStatus",
            "ChargeStatus", "BatteryChargeStatus"
        )
        val chgOn = chgRaw?.let { it == 1.0 || it == 2.0 }
        val gunRaw = numFirst(
            car, "chargingGunConnectionState", "acChargeGunConnectionState", "dcChargeGunConnectionState",
            "ACchargeGunStatus", "DCchargeGunStatus", "chargeGunStatus"
        )
        val gunIn = gunRaw?.let { it == 1.0 || it == 2.0 } == true
        val chgMin = numFirst(car, "chargDeltMins", "chargeTime", "remainingChargeTime", "remainChargeTime")

        return CarSnapshot(
            fuelLiters = fuel,
            rangeKm = range,
            mileageKm = numFirst(car, "totalOdometer", "mileage", "totalMileage", "odometer"),
            avgFuel = numFirst(car, "fuelConsumption100km"),
            avgElec = numFirst(
                car, "powerConsumption100km", "avgPowerConsumption", "hundredPowerConsume",
                "elecConsumption100km", "evConsumption100km", "powerConsume100km", "avgElecConsume"
            ),
            soc = numFirst(car, "soc", "batterySoc", "powerPercent", "electricalPercent"),
            evRangeKm = numFirst(car, "pureElectricRange", "evRange", "remainElectricMile", "electricRange"),
            totalRangeKm = numFirst(car, "totalRange", "oilElectricTotalRange"),
            chargeOn = chgOn,
            chargeGunIn = gunIn,
            chargeLeftMin = chgMin,
            locked = CarState.locked(car),
            engineLabel = CarState.engineLabel(car),
            doorsOpen = doors,
            windowsOpen = windows,
            trunkOpen = num(car, "trunk") == 1.0,
            hoodOpen = num(car, "hood") == 1.0,
            tires = tires,
            acOn = acRaw?.let { it == 1.0 },
            acSetTemp = num(car, "airConditioningSetTemperature"),
            inTemp = numFirst(car, "inAirTemperature", "vehicleTemperature", "insideTemperature", "inTemp"),
            outTemp = numFirst(car, "environmentalTemp", "outsideTemperature", "outTemp"),
            plate = plate,
            fuelPct = pct,
            fuelFullKm = full,
            vin = str(car, "vin"),
            confCode = str(car, "seriesCode", "confCode"),
            seriesName = str(car, "seriesName", "carSeries"),
            lat = location.lat,
            lng = location.lng,
            address = location.address,
            updatedAt = str(car, "checkTime", "deviceTime", "terminalTime").let {
                if (it.length >= 16) it.substring(11, 16) else ""
            }
        )
    }

    /**
     * 独立位置接口返回的是 carStatus/data 节点，只提取导航需要的坐标和地址。
     * 该接口实测坐标为 BD09；若响应显式带坐标系字段，以字段为准。
     */
    fun locationFrom(
        root: JSONObject,
        defaultSystem: CoordSystem = CoordSystem.BD09
    ): CarSnapshot? {
        val car = root.optJSONObject("carStatus")
            ?: root.optJSONObject("data")
            ?: root
        val location = locationOf(car, defaultSystem)
        if (location.lat == null && location.lng == null && location.address.isBlank()) return null
        return CarSnapshot(
            lat = location.lat,
            lng = location.lng,
            coordSystem = location.coordSystem,
            address = location.address
        )
    }

    private data class LocationInfo(
        val lat: Double?,
        val lng: Double?,
        val address: String,
        val coordSystem: CoordSystem
    )

    private fun locationOf(
        car: JSONObject,
        defaultSystem: CoordSystem
    ): LocationInfo {
        val locationNode = car.optJSONObject("location")
            ?: car.optJSONObject("carLocation")
            ?: car.optJSONObject("gps")
            ?: car.optJSONObject("position")
        val coordSystem = detectCoordSystem(car, locationNode, defaultSystem)
        val textCoords = parseCoordinateText(
            str(car, "location", "carLocation", "gpsLocation", "position")
        )
        val lat = validLat(
            numFirst(car, "lat", "latitude", "gpsLat", "carLat", "lastLat", "gcjLat")
                ?: locationNode?.let {
                    numFirst(it, "lat", "latitude", "gpsLat", "carLat", "lastLat", "gcjLat")
                }
                ?: textCoords?.first
        )
        val lng = validLng(
            numFirst(car, "lng", "lon", "longitude", "gpsLng", "carLng", "lastLng", "gcjLng")
                ?: locationNode?.let {
                    numFirst(it, "lng", "lon", "longitude", "gpsLng", "carLng", "lastLng", "gcjLng")
                }
                ?: textCoords?.second
        )
        val address = str(
            car,
            "address", "addr", "locationAddress", "carAddress", "parkAddress",
            "parkingAddress", "lastAddress", "poiAddress", "locationName", "poiName"
        ).ifEmpty {
            locationNode?.let {
                str(
                    it,
                    "address", "addr", "locationAddress", "carAddress", "parkAddress",
                    "parkingAddress", "lastAddress", "poiAddress", "locationName", "poiName"
                )
            }.orEmpty()
        }
        return LocationInfo(lat, lng, address, coordSystem)
    }

    private fun detectCoordSystem(
        car: JSONObject,
        node: JSONObject?,
        defaultSystem: CoordSystem
    ): CoordSystem {
        val objects = listOfNotNull(car, node)
        val explicitKeys = objects.joinToString("|") { it.keys().asSequence().joinToString("|") }
        val explicitText = objects.joinToString(" ") { obj ->
            listOf(
                "coordType", "coordinateType", "coordinateSystem",
                "mapType", "gpsType", "coordSystem", "locationType"
            ).mapNotNull { key -> obj.optString(key, "").takeIf { it.isNotBlank() } }
                .joinToString(" ")
        }.lowercase(Locale.US)

        return when {
            explicitKeys.contains(Regex("(^|[|])(bdLat|bdLng|bd_lat|bd_lng|baiduLat|baiduLng)([|]|$)")) ||
                explicitText.contains("bd09") || explicitText.contains("baidu") -> CoordSystem.BD09

            explicitKeys.contains(Regex("(^|[|])(gcjLat|gcjLng|gcj_lat|gcj_lng)([|]|$)")) ||
                explicitText.contains("gcj02") || explicitText.contains("amap") ||
                explicitText.contains("gaode") -> CoordSystem.GCJ02

            explicitText.contains("wgs84") || explicitText.contains("gps") -> CoordSystem.WGS84
            else -> defaultSystem
        }
    }

    /** 车牌来自官方车辆列表接口（cars.data[].plateNumber），按 carId 对齐，取不到就用第一辆 */
    private suspend fun plateFromCars(ctx: Context, carId: String): String = runCatching {
        val arr = CarApi.cars(ctx).optJSONArray("data") ?: return@runCatching ""
        var fallback = ""
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val p = o.optString("plateNumber", "").trim()
            if (p.isEmpty()) continue
            if (fallback.isEmpty()) fallback = p
            if (carId.isNotEmpty() && carId == o.optString("carId", "")) return@runCatching p
        }
        fallback
    }.getOrDefault("")

    private fun num(o: JSONObject, key: String): Double? {
        if (key.isEmpty() || !o.has(key) || o.isNull(key)) return null
        return when (val v = o.opt(key)) {
            is Number -> v.toDouble()
            is String -> v.trim().toDoubleOrNull()
            else -> null
        }
    }

    private fun numFirst(o: JSONObject, vararg keys: String): Double? {
        for (k in keys) num(o, k)?.let { return it }
        return null
    }

    private fun validLat(value: Double?): Double? =
        value?.takeIf { it in -90.0..90.0 && kotlin.math.abs(it) > 0.000001 }

    private fun validLng(value: Double?): Double? =
        value?.takeIf { it in -180.0..180.0 && kotlin.math.abs(it) > 0.000001 }

    private fun parseCoordinateText(raw: String): Pair<Double, Double>? {
        val parts = raw.split(",", "，")
            .mapNotNull { it.trim().toDoubleOrNull() }
        if (parts.size < 2) return null
        val first = parts[0]
        val second = parts[1]
        val lat = if (kotlin.math.abs(first) <= 90.0 && kotlin.math.abs(second) > 90.0) first else second
        val lng = if (lat == first) second else first
        return validLat(lat)?.to(validLng(lng) ?: return null)
    }

    private fun str(o: JSONObject, vararg keys: String): String {
        for (k in keys) {
            if (!o.has(k) || o.isNull(k)) continue
            val s = o.optString(k, "").trim()
            if (s.isNotEmpty() && s != "null") return s
        }
        return ""
    }

    /**
     * 车型油箱容量（升）。云端 carStatus 的 tankCapacity 系列常年为空，
     * 用户手填值又可能因为重装/清数据丢失，这里按车型代码兜底，
     * 避免只剩云端那个粗粒度百分比、和实际剩余升数算出来对不上。
     */
    private fun builtinTank(car: JSONObject): Double? {
        val code = (str(car, "carConfCode", "seriesCode", "carUniqueCode", "seriesName")).uppercase()
        return when {
            // UNI-V 1.5T/2.0T（SC7154 系列）
            code.contains("C281") || code.contains("SC7154") || code.contains("UNI-V") -> 50.0
            else -> null
        }
    }
}
