package com.suixing.carctrl.ui.feature.trace

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.suixing.carctrl.ui.CarApi
import com.suixing.carctrl.ui.CarData
import com.suixing.carctrl.ui.CarSnapshot
import com.suixing.carctrl.ui.jnum
import com.suixing.carctrl.ui.jstr
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** 轨迹页数据：接口一次返回全部历史行程，按日期筛选是纯界面行为。 */
data class TraceUiState(
    val all: List<JSONObject> = emptyList(),
    val points: List<Pair<Double, Double>> = emptyList(),
    val snapshot: CarSnapshot? = null,
    val loading: Boolean = true,
    val err: String = "",
)

class TraceViewModel : ViewModel() {

    private val _state = MutableStateFlow(TraceUiState())
    val state: StateFlow<TraceUiState> = _state.asStateFlow()

    private var started = false

    fun start(ctx: Context) {
        if (started) return
        started = true
        reload(ctx)
    }

    private suspend fun <T> safeCall(block: suspend () -> T): T? =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }

    fun reload(ctx: Context) {
        val app = ctx.applicationContext
        viewModelScope.launch {
            _state.value = _state.value.copy(loading = true, err = "", points = emptyList())
            val trajectory = withTimeoutOrNull(20_000L) {
                val r = CarApi.trajectory(app, "")

                val pts = mutableListOf<Pair<Double, Double>>()
                r.optJSONArray("points")?.let { parr ->
                    for (i in 0 until parr.length()) {
                        val p = parr.optJSONObject(i) ?: continue
                        val lng = jnum(p, "lng", "lon", "longitude")
                        val lat = jnum(p, "lat", "latitude")
                        if (lng != null && lat != null) pts.add(lng to lat)
                    }
                }

                val rows = mutableListOf<JSONObject>()
                (r.optJSONArray("data") ?: r.optJSONArray("list"))?.let { arr ->
                    for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { rows.add(it) }
                }

                val requestError = jstr(r, "msg", "error")
                val trajectoryFailed = r.optBoolean("ok", true) == false ||
                    (rows.isEmpty() && pts.isEmpty() && requestError.contains("车辆信息同步中"))
                val err = when {
                    trajectoryFailed -> requestError.ifEmpty { "车辆信息同步中，请稍后" }
                    rows.isEmpty() && pts.isEmpty() -> requestError.ifEmpty { "暂无轨迹记录" }
                    else -> ""
                }

                TraceUiState(
                    all = rows,
                    points = pts,
                    loading = false,
                    err = err
                )
            } ?: TraceUiState(
                loading = false,
                err = "车辆信息同步超时，请稍后点击刷新"
            )

            // 轨迹列表失败或超时都不代表位置接口不可用；位置是独立请求，仍要尝试。
            val snapshot = safeCall { CarData.load(app) }
            // 独立位置接口优先：车况接口可能只带缓存坐标，轨迹页需要最新停车位置。
            val locationSnapshot = safeCall { CarApi.carLocation(app) }
                ?.let { CarData.locationFrom(it) }
            val mergedSnapshot = if (locationSnapshot != null) {
                snapshot?.copy(
                    lat = locationSnapshot.lat ?: snapshot.lat,
                    lng = locationSnapshot.lng ?: snapshot.lng,
                    coordSystem = if (locationSnapshot.lat != null && locationSnapshot.lng != null) {
                        locationSnapshot.coordSystem
                    } else {
                        snapshot.coordSystem
                    },
                    address = locationSnapshot.address.ifBlank { snapshot.address },
                    updatedAt = snapshot.updatedAt.ifBlank { locationSnapshot.updatedAt }
                ) ?: locationSnapshot
            } else {
                snapshot
            }

            _state.value = trajectory.copy(snapshot = mergedSnapshot)
        }
    }
}
