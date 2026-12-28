package com.changan.carctrl.ui.feature.service

import com.changan.carctrl.ui.*
import com.changan.carctrl.ui.feature.photo.*
import com.changan.carctrl.ui.feature.trace.*
import com.changan.carctrl.ui.feature.maint.*

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

/**
 * 服务页：轨迹 / 维保 / 拍照三段。
 * 标题与分段常驻，内容区各自滚动；视觉与车况页同一套玻璃卡与字阶。
 */
@Composable
fun ServicePage() {
    var sub by remember { mutableStateOf(0) }
    val titles = listOf("轨迹", "维保", "拍照")

    SxPageFixed(
        title = "服务",
        subtitle = "轨迹 · 维保 · 拍照",
        header = { SxSeg(titles, sub) { sub = it } }
    ) {
        Box(Modifier.fillMaxWidth().weight(1f)) {
            when (sub) {
                0 -> TraceContent()
                1 -> MaintContent()
                else -> PhotoTab()
            }
        }
    }
}

/** 拍照分段：上面下发指令，下面就是这辆车的照片列表 */
@Composable
internal fun PhotoTab() {
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        PhotoShootCard()
        PhotoContent(Modifier.fillMaxWidth().weight(1f))
    }
}

@Composable
private fun PhotoShootCard() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf("") }

    SxGlassCard {
        Text("远程拍照", fontSize = 10.5.sp, letterSpacing = 1.7.sp, color = SxUi.InkDim)
        Spacer(Modifier.height(4.dp))
        Text("车外 / 车内", fontSize = 10.5.sp, color = SxUi.InkFaint)
        Spacer(Modifier.height(10.dp))
        Text(
            "指令经云端加密下发：车外一次生成前 / 左 / 右 / 后四方位照片；车内需车辆真实通电（仅远程启动不够）且车内摄像头就绪。拍好直接在本页下方查看。",
            fontSize = 11.sp, color = SxUi.InkDim
        )
        Spacer(Modifier.height(12.dp))
        SxWideButton(
            text = if (busy == "photograph") "车外拍照下发中…" else "车外拍照（四方位）",
            enabled = busy.isEmpty()
        ) {
            busy = "photograph"
            scope.launch {
                val r = CarApi.controlSoft(ctx, "photograph")
                busy = ""
                toast(ctx, if (r.optBoolean("ok", false)) "车外拍照已下发，拍好后在本页下方查看"
                else "车外拍照失败：" + jstr(r, "msg", "error").ifEmpty { "车辆未响应" })
            }
        }
        Spacer(Modifier.height(8.dp))
        SxWideButton(
            text = if (busy == "InCarPhoto") "车内拍照下发中…" else "车内拍照",
            enabled = busy.isEmpty()
        ) {
            busy = "InCarPhoto"
            scope.launch {
                val r = CarApi.controlSoft(ctx, "InCarPhoto")
                busy = ""
                toast(ctx, if (r.optBoolean("ok", false)) "车内拍照已下发，拍好后在本页下方查看"
                else "车内拍照失败：" + jstr(r, "msg", "error").ifEmpty { "车辆未响应" })
            }
        }
    }
}
