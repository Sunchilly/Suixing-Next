package com.changan.carctrl.ui.feature.control

import com.changan.carctrl.ui.*
import com.changan.carctrl.ui.feature.status.*
import com.changan.carctrl.ui.feature.photo.*
import com.changan.carctrl.ui.feature.trace.*
import com.changan.carctrl.ui.feature.maint.*
import com.changan.carctrl.ui.feature.mine.*

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import org.json.JSONObject

@Composable
internal fun BleStatusBar(onBind: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var st by remember { mutableStateOf<JSONObject?>(null) }
    var tick by remember { mutableStateOf(0) }
    var binding by remember { mutableStateOf(false) }

    LaunchedEffect(tick) {
        while (true) {
            st = CarApi.bleStatus(ctx)
            kotlinx.coroutines.delay(2000)
        }
    }

    val s = st
    val ready = s?.optBoolean("sessionReady", false) ?: false
    val gatt = s?.optBoolean("gattConnected", false) ?: false
    val advNear = s?.optBoolean("advertNear", false) ?: false
    val advRssi = s?.optInt("advertRssi", 0) ?: 0
    val advDist = s?.optDouble("advertDistance", -1.0) ?: -1.0
    val linkRssi = s?.optInt("lastRssi", 0) ?: 0
    val mac = jstr(s, "vehicleMac")
    val macOk = s?.optBoolean("macIsVehicle", true) ?: true
    val err = jstr(s, "lastError")
    val findRunning = s?.optBoolean("autoFindRunning", false) ?: false
    val findNote = jstr(s, "autoFindNote")

    val dot = when {
        ready -> SxTokens.ok
        gatt -> SxTokens.bleAccent
        advNear -> SxTokens.warn
        !macOk -> SxTokens.statusAccent
        else -> SxTokens.idleDot
    }
    val title = when {
        ready -> "车机已连接"
        gatt -> "链路已建立 · 认证中"
        advNear -> "车在附近 · 未连接"
        !macOk -> "绑定的可能不是车机"
        s == null -> "读取蓝牙状态…"
        else -> "未连接车机"
    }
    val sub = when {
        ready -> (if (linkRssi != 0) "RSSI $linkRssi dBm · " else "") + "已通过数字钥匙认证，指令直连下发"
        gatt -> "正在与车机完成双向认证，稍等几秒"
        advNear -> "广播 ${advRssi}dBm" + (if (advDist >= 0) " · " + fmtBleDist(advDist) else "") +
            "，绑定真实地址后可直连"
        !macOk -> "填的地址不像车机，点下方「车机蓝牙地址」重填或清除"
        mac.isNotEmpty() -> "已绑定车机地址 · 点右侧或点此刷新"
        findRunning -> findNote.ifEmpty { "正在扫描并逐个地址确认…" }
        err.isNotEmpty() -> err
        else -> "点右侧「连接」自动找车，或到下方手填一次地址"
    }

    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(SxTokens.radiusSmall))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
            .clickable { tick++ }
            .padding(horizontal = 14.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(dot))
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface)
            Text(sub, fontSize = 10.5.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(8.dp))
        Text(
            when {
                findRunning || binding -> "查找中…"
                ready -> "已连"
                else -> "连接"
            },
            fontSize = 11.5.sp, fontWeight = FontWeight.Medium,
            color = if (findRunning || binding) MaterialTheme.colorScheme.onSurfaceVariant else SxTokens.bleAccent,
            modifier = Modifier.clickable(enabled = !binding && !findRunning) {
                binding = true
                scope.launch {
                    if (mac.isEmpty()) {
                        // 没有地址：先自动找车（扫描 + 逐地址下探），找到就直接绑定并认证
                        CarApi.bleAutoFind(ctx)
                        var n = 0
                        while (n++ < 80) {
                            kotlinx.coroutines.delay(1500)
                            val s2 = CarApi.bleStatus(ctx)
                            if (!s2.optBoolean("autoFindRunning", false)) {
                                val note = jstr(s2, "autoFindNote")
                                if (note.isNotEmpty()) toast(ctx, note)
                                if (jstr(s2, "vehicleMac").isEmpty()) onBind()
                                break
                            }
                        }
                    } else {
                        // 已有地址：按该地址建链认证
                        val auto = CarApi.bleAutoBind(ctx)
                        if (!auto.optBoolean("ok", false)) onBind()
                        kotlinx.coroutines.delay(3500)
                    }
                    binding = false
                    tick++
                }
            }.padding(vertical = 4.dp, horizontal = 4.dp)
        )
    }
}

/** 蓝牙距离文案（与 BleScanner.describe 口径一致，本地轻量实现避免跨包依赖）。 */
internal fun fmtBleDist(m: Double): String = when {
    m < 0 -> "距离未知"
    m < 1.0 -> "1 米内"
    m < 10.0 -> String.format(java.util.Locale.CHINA, "约 %.1f 米", m)
    else -> "较远"
}

/* ============================ 远程照片 ============================ */

@Composable
internal fun CmdButton(c: Cmd, busy: Boolean, modifier: Modifier, enabled: Boolean = true, onClick: () -> Unit) {
    val canTap = enabled && !busy
    Box(
        modifier.clip(RoundedCornerShape(SxTokens.radiusSmall))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = if (enabled) 0.5f else 0.22f))
            .clickable(enabled = canTap) { onClick() }
            .padding(vertical = 14.dp)
    ) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                c.label, fontSize = 13.sp, fontWeight = FontWeight.Medium,
                color = if (busy || !enabled) MaterialTheme.colorScheme.onSurfaceVariant
                else MaterialTheme.colorScheme.onSurface
            )
            if (busy) Text("下发中…", fontSize = 9.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        // 需二次确认的指令用右上角小点标记，点下时弹确认框；不在按钮里塞第二行文字
        if (c.warn && !busy && enabled) {
            Box(
                Modifier.align(Alignment.TopEnd).padding(top = 7.dp, end = 9.dp)
                    .size(5.dp)
                    .background(SxTokens.statusAccent.copy(alpha = 0.5f), CircleShape)
            )
        }
    }
}

@Composable
internal fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface)
        Switch(checked = checked, onCheckedChange = onChange)
    }
}


