package com.suixing.carctrl.ui.feature.status

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.suixing.carctrl.ui.CarData
import com.suixing.carctrl.ui.CarModel
import com.suixing.carctrl.ui.CarModels
import com.suixing.carctrl.ui.CarSnapshot
import com.suixing.carctrl.ui.SxPrefs
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * 车况页状态：车况数据只从这里出，界面只读。
 * 界面自己只管「车漆选择 / 3D 视图句柄」这类纯显示态。
 */
data class StatusUiState(
    val snap: CarSnapshot? = null,
    val loading: Boolean = true,
    val model: CarModel? = null,
    /** 本机最近一次成功读取的时刻（HH:mm），与车机上报时间区分开 */
    val fetchedAt: String = "",
)

class StatusViewModel : ViewModel() {

    private val _state = MutableStateFlow(StatusUiState())
    val state: StateFlow<StatusUiState> = _state.asStateFlow()

    private var loop: Job? = null
    private var restartJob: Job? = null
    private var intervalMs = 60_000L
    private var lastRefreshTick = 0

    /** 进入页面时调用；内部只起一条 60 秒轮询，重复调用不会叠加。 */
    fun start(ctx: Context, intervalMs: Long = 60_000L, initialWake: Boolean = false) {
        if (loop?.isActive == true) return
        this.intervalMs = intervalMs
        val app = ctx.applicationContext
        if (_state.value.model == null) {
            _state.value = _state.value.copy(model = CarModels.selected(app))
        }
        loop = viewModelScope.launch {
            var wake = initialWake
            var syncTries = 0
            while (true) {
                _state.value = _state.value.copy(loading = true)
                load(app, wake)
                wake = false
                // 首次登录后车辆列表/cloud 令牌有短暂同步窗口：2 秒短重试，不把技术错误晾给用户
                if (_state.value.snap?.syncing == true && syncTries < 6) {
                    syncTries += 1
                    delay(2_000L)
                    continue
                }
                syncTries = 0
                delay(intervalMs)
            }
        }
    }

    /**
     * 手动刷新或下发指令成功后立即拉一次并唤醒休眠 T-BOX：重启同一条轮询并重置 60 秒计时，
     * 保证不会和定时任务叠成两条链，也不会刚刷完立刻又自动刷一次。
     */
    fun refresh(ctx: Context) {
        val app = ctx.applicationContext
        restartJob?.cancel()
        restartJob = viewModelScope.launch {
            // cancel() 后旧 Job 在取消完成前仍可能是 active；必须等它退出，
            // 否则 start() 会误判轮询仍在运行并直接返回，导致手动刷新后定时轮询停止。
            loop?.cancelAndJoin()
            start(app, intervalMs, true)
        }
    }

    /** 登录成功后的外部刷新信号；页面因 key 重建时也只消费一次。 */
    fun refreshIfNew(ctx: Context, tick: Int) {
        if (tick <= 0 || tick == lastRefreshTick) return
        lastRefreshTick = tick
        refresh(ctx)
    }

    private suspend fun load(ctx: Context, wake: Boolean = false) {
        val r = CarData.load(ctx, wake)
        var m = _state.value.model ?: CarModels.selected(ctx)
        // 车型按车辆档案自动定；档案信号变可靠时允许纠正一次，手动选过的不覆盖
        if (r.vin.isNotEmpty() || r.confCode.isNotEmpty() || r.seriesName.isNotEmpty()) {
            m = CarModels.autoPick(ctx, r.vin, r.confCode, r.seriesName)
        }
        if (!r.plate.isNullOrEmpty()) SxPrefs.setPlate(ctx, r.plate)
        val now = java.time.LocalTime.now().format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"))
        _state.value = _state.value.copy(snap = r, loading = false, model = m, fetchedAt = now)
    }
}
