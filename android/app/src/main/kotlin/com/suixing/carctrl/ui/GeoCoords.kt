package com.suixing.carctrl.ui

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** 车辆云端、地图 App 与系统 geo Intent 可能使用的坐标系。 */
enum class CoordSystem {
    WGS84,
    GCJ02,
    BD09
}

data class GeoPoint(
    val lat: Double,
    val lng: Double
)

/**
 * 国内地图坐标转换。
 *
 * 车机位置接口可能返回 BD09，行程列表明确使用 GCJ02；高德、腾讯按 GCJ02 接收，
 * 百度按 BD09 接收，标准 geo Intent 按 WGS84 处理。
 */
object GeoCoords {
    private const val A = 6378245.0
    private const val EE = 0.00669342162296594323
    private const val PI = Math.PI

    fun convert(
        lat: Double,
        lng: Double,
        from: CoordSystem,
        to: CoordSystem
    ): GeoPoint {
        if (from == to) return GeoPoint(lat, lng)
        val gcj = when (from) {
            CoordSystem.WGS84 -> wgs84ToGcj02(lat, lng)
            CoordSystem.GCJ02 -> GeoPoint(lat, lng)
            CoordSystem.BD09 -> bd09ToGcj02(lat, lng)
        }
        return when (to) {
            CoordSystem.GCJ02 -> gcj
            CoordSystem.BD09 -> gcj02ToBd09(gcj.lat, gcj.lng)
            CoordSystem.WGS84 -> gcj02ToWgs84(gcj.lat, gcj.lng)
        }
    }

    fun wgs84ToGcj02(lat: Double, lng: Double): GeoPoint {
        if (outOfChina(lat, lng)) return GeoPoint(lat, lng)
        var dLat = transformLat(lng - 105.0, lat - 35.0)
        var dLng = transformLng(lng - 105.0, lat - 35.0)
        val radLat = lat / 180.0 * PI
        var magic = sin(radLat)
        magic = 1.0 - EE * magic * magic
        val sqrtMagic = sqrt(magic)
        dLat = dLat * 180.0 / (A * (1.0 - EE) / (magic * sqrtMagic) * PI)
        dLng = dLng * 180.0 / (A / sqrtMagic * cos(radLat) * PI)
        return GeoPoint(lat + dLat, lng + dLng)
    }

    fun gcj02ToWgs84(lat: Double, lng: Double): GeoPoint {
        if (outOfChina(lat, lng)) return GeoPoint(lat, lng)
        var wgs = GeoPoint(lat, lng)
        repeat(3) {
            val gcj = wgs84ToGcj02(wgs.lat, wgs.lng)
            wgs = GeoPoint(
                wgs.lat + lat - gcj.lat,
                wgs.lng + lng - gcj.lng
            )
        }
        return wgs
    }

    fun gcj02ToBd09(lat: Double, lng: Double): GeoPoint {
        val x = lng
        val y = lat
        val z = sqrt(x * x + y * y) + 0.00002 * sin(y * PI * 3000.0 / 180.0)
        val theta = atan2(y, x) + 0.000003 * cos(x * PI * 3000.0 / 180.0)
        return GeoPoint(
            z * sin(theta) + 0.006,
            z * cos(theta) + 0.0065
        )
    }

    fun bd09ToGcj02(lat: Double, lng: Double): GeoPoint {
        val x = lng - 0.0065
        val y = lat - 0.006
        val z = sqrt(x * x + y * y) - 0.00002 * sin(y * PI * 3000.0 / 180.0)
        val theta = atan2(y, x) - 0.000003 * cos(x * PI * 3000.0 / 180.0)
        return GeoPoint(
            z * sin(theta),
            z * cos(theta)
        )
    }

    private fun outOfChina(lat: Double, lng: Double): Boolean =
        lng < 72.004 || lng > 137.8347 || lat < 0.8293 || lat > 55.8271

    private fun transformLat(x: Double, y: Double): Double {
        var ret = -100.0 + 2.0 * x + 3.0 * y + 0.2 * y * y +
            0.1 * x * y + 0.2 * sqrt(kotlin.math.abs(x))
        ret += (20.0 * sin(6.0 * x * PI) + 20.0 * sin(2.0 * x * PI)) * 2.0 / 3.0
        ret += (20.0 * sin(y * PI) + 40.0 * sin(y / 3.0 * PI)) * 2.0 / 3.0
        ret += (160.0 * sin(y / 12.0 * PI) + 320.0 * sin(y * PI / 30.0)) * 2.0 / 3.0
        return ret
    }

    private fun transformLng(x: Double, y: Double): Double {
        var ret = 300.0 + x + 2.0 * y + 0.1 * x * x +
            0.1 * x * y + 0.1 * sqrt(kotlin.math.abs(x))
        ret += (20.0 * sin(6.0 * x * PI) + 20.0 * sin(2.0 * x * PI)) * 2.0 / 3.0
        ret += (20.0 * sin(x * PI) + 40.0 * sin(x / 3.0 * PI)) * 2.0 / 3.0
        ret += (150.0 * sin(x / 12.0 * PI) + 300.0 * sin(x / 30.0 * PI)) * 2.0 / 3.0
        return ret
    }
}
