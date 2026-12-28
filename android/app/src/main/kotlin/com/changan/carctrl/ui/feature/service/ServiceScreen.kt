package com.changan.carctrl.ui.feature.service

import com.changan.carctrl.ui.*
import com.changan.carctrl.ui.feature.photo.*
import com.changan.carctrl.ui.feature.trace.*
import com.changan.carctrl.ui.feature.maint.*

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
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

/** 服务页：轨迹 / 维保 / 远程拍照 / 相册四段共用一个底栏页签，沿用 SxChip + SxCard 令牌语言。 */
@Composable
fun ServicePage() {
    var sub by remember { mutableStateOf("trace") }
    Column(Modifier.fillMaxSize()) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SxChip("轨迹", sub == "trace", Modifier.weight(1f)) { sub = "trace" }
            SxChip("维保", sub == "maint", Modifier.weight(1f)) { sub = "maint" }
            SxChip("拍照", sub == "photo", Modifier.weight(1f)) { sub = "photo" }
            SxChip("相册", sub == "album", Modifier.weight(1f)) { sub = "album" }
        }
        Spacer(Modifier.height(12.dp))
        Box(Modifier.fillMaxWidth().weight(1f)) {
            when (sub) {
                "trace" -> TraceContent()
                "maint" -> MaintContent()
                "photo" -> PhotoShootContent()
                else -> PhotoContent()
            }
        }
    }
}

/** 拍照下发：车外 photograph / 车内 InCarPhoto 共用 controlSoft，相册在独立「相册」分段查看。 */
@Composable
internal fun PhotoShootContent() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf("") }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        SxCard {
            SxSectionTitle("远程拍照", "车外 / 车内")
            Spacer(Modifier.height(10.dp))
            Text(
                "指令经云端加密下发：车外一次生成前 / 左 / 右 / 后四方位照片；车内需车辆真实通电（仅远程启动不够）且车内摄像头就绪。下发后到「相册」查看。",
                fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(14.dp))
            SxWideButton(
                text = if (busy == "photograph") "车外拍照下发中…" else "车外拍照（四方位）",
                enabled = busy.isEmpty()
            ) {
                busy = "photograph"
                scope.launch {
                    val r = CarApi.controlSoft(ctx, "photograph")
                    busy = ""
                    toast(ctx, if (r.optBoolean("ok", false)) "车外拍照已下发，稍后到「相册」查看"
                    else "车外拍照失败：" + jstr(r, "msg", "error").ifEmpty { "车辆未响应" })
                }
            }
            Spacer(Modifier.height(10.dp))
            SxWideButton(
                text = if (busy == "InCarPhoto") "车内拍照下发中…" else "车内拍照",
                enabled = busy.isEmpty()
            ) {
                busy = "InCarPhoto"
                scope.launch {
                    val r = CarApi.controlSoft(ctx, "InCarPhoto")
                    busy = ""
                    toast(ctx, if (r.optBoolean("ok", false)) "车内拍照已下发，稍后到「相册」查看"
                    else "车内拍照失败：" + jstr(r, "msg", "error").ifEmpty { "车辆未响应" })
                }
            }
        }
    }
}
