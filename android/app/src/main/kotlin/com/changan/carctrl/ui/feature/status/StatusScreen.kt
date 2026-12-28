package com.changan.carctrl.ui.feature.status

import com.changan.carctrl.ui.*
import com.changan.carctrl.ui.feature.control.*
import com.changan.carctrl.ui.feature.photo.*
import com.changan.carctrl.ui.feature.trace.*
import com.changan.carctrl.ui.feature.maint.*
import com.changan.carctrl.ui.feature.mine.*

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

@Composable
fun StatusPage(onOpenLogin: () -> Unit = {}) {
    val ctx = LocalContext.current
    // 数据与轮询都在 ViewModel 里，界面只订阅状态
    val vm = remember {
        androidx.lifecycle.ViewModelProvider(ctx as androidx.activity.ComponentActivity)
            .get(StatusViewModel::class.java)
    }
    val ui by vm.state.collectAsState()
    LaunchedEffect(Unit) { vm.start(ctx) }

    // 云端下发的可控指令集：舒适功能按钮只按它摆，车端不支持就不出现
    var cmds by remember { mutableStateOf<List<String>>(emptyList()) }
    LaunchedEffect(Unit) {
        val r = runCatching { CarApi.capabilities(ctx) }.getOrNull()
        val arr = r?.optJSONArray("cmds")
        val l = ArrayList<String>()
        if (arr != null) for (i in 0 until arr.length()) arr.optString(i).trim().takeIf { it.isNotEmpty() }?.let { l.add(it) }
        cmds = l
    }
    var comfortState by remember { mutableStateOf<Map<String, Boolean>>(emptyMap()) }
    var comfortBusy by remember { mutableStateOf("") }

    val snap = ui.snap
    val loading = ui.loading
    val fallbackModel = remember { CarModels.selected(ctx) }
    val model = ui.model ?: fallbackModel
    var paint by remember { mutableStateOf(SxPrefs.paint(ctx)) }
    var glView by remember { mutableStateOf<com.changan.carctrl.gl.SxGlView?>(null) }
    val dark = androidx.compose.foundation.isSystemInDarkTheme()
    val bgCenter = if (dark) 0x1C232C else 0xF7F8FB
    val bgEdge = if (dark) 0x0A0E13 else 0xD3DAE6

    LaunchedEffect(paint) {
        glView?.setPaint(paint)
    }

    // 车况 → 3D 联动：哪扇门开着就让哪扇门打开，哪扇窗开着就让哪扇窗降下来
    LaunchedEffect(snap, glView, model.file) {
        val s = snap ?: return@LaunchedEffect
        var mask = 0
        s.doorsOpen.forEach {
            mask = mask or when (it) {
                "主驾" -> 1; "副驾" -> 2; "左后" -> 4; "右后" -> 8; else -> 0
            }
        }
        if (s.trunkOpen) mask = mask or 16
        s.windowsOpen.forEach {
            mask = mask or when (it) {
                "主驾" -> 32; "副驾" -> 64; "左后" -> 128; "右后" -> 256; else -> 0
            }
        }
        glView?.setOpen(mask)
        // 上锁时后视镜合起，解锁再展开（和真车一个观感）
        glView?.setMirrorFold(s.locked)
    }

    // 车牌：云端下发 → 直接贴到车模前后保险杠的牌照位（不再做角标）
    val shownPlate = snap?.plate.orEmpty().ifEmpty { SxPrefs.plate(ctx) }
    LaunchedEffect(glView, shownPlate) {
        glView?.setPlate(shownPlate.ifEmpty { null })
    }

    // 车灯：控车页把「开灯/闪灯/灯光秀」发出去后写进本地状态，这里按 250ms 的节奏读回来推给车模。
    // 闪灯带截止时间，必须轮询，不能只在页面进入时读一次
    LaunchedEffect(glView) {
        while (true) {
            glView?.setLights(SxLights.current(ctx))
            kotlinx.coroutines.delay(250L)
        }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Box(
            Modifier.fillMaxWidth().height(252.dp)
                .shadow(12.dp, RoundedCornerShape(SxTokens.radiusHero))
                .clip(RoundedCornerShape(SxTokens.radiusHero))
                .background(
                    androidx.compose.ui.graphics.Brush.verticalGradient(
                        listOf(Color(0xFF000000 or bgCenter.toLong()), Color(0xFF000000 or bgEdge.toLong()))
                    )
                )
                // 手指落在车模上就只转车模：在 Initial 阶段直接消费，
                // 父级 verticalScroll 抢不到事件，页面不会跟着上下滚
                .pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) {
                            val down = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial)
                            val first = down.changes.firstOrNull { it.pressed } ?: continue
                            var last = first.position
                            while (true) {
                                val e = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial)
                                val ch = e.changes.firstOrNull { it.id == first.id } ?: break
                                val dx = ch.position.x - last.x
                                val dy = ch.position.y - last.y
                                last = ch.position
                                if (dx != 0f || dy != 0f) glView?.rotateBy(dx, dy)
                                e.changes.forEach { it.consume() }
                                if (!ch.pressed) break
                            }
                        }
                    }
                }
        ) {
            if (model.file != null) {
                // 换车型才重建视图；换漆只改 uniform，避免 SurfaceView 重建导致视角归零/黑闪
                androidx.compose.runtime.key(model.file) {
                    androidx.compose.ui.viewinterop.AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { c ->
                            com.changan.carctrl.gl.SxGlView(
                                c, "3D/${model.file}", paint,
                                bgCenter, bgEdge, if (dark) 1.7f else 1f
                            ).also { glView = it }
                        }
                    )
                }
            } else {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("该车型暂无可视模型", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Row(
                Modifier.align(Alignment.TopStart).padding(14.dp)
                    .clip(RoundedCornerShape(50))
                    .background(if (dark) SxTokens.glassFillDark else SxTokens.glassFillLight)
                    .padding(horizontal = 12.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // 副标题只显示车辆昵称 + 能源类型；不再显示车型名，且两者同字号
                Text(
                    SxPrefs.carNick(ctx), fontSize = 10.sp,
                    color = if (dark) SxTokens.glassLabelDark else SxTokens.glassLabelLight,
                    maxLines = 1,
                    modifier = Modifier.widthIn(max = 118.dp),
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                )
                Text(
                    "  ·  ${model.powerLabel}", fontSize = 10.sp,
                    color = if (dark) SxTokens.glassSubDark else SxTokens.glassSubLight
                )
            }

            // 车牌由 3D 内核贴在保险杠上，这里不再叠角标
        }

        // 车漆色板：只有颜色是云端不下发的，放车模卡外面，避免被 3D SurfaceView 抢触摸
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "车漆", fontSize = 10.5.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.size(10.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(9.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                SxPrefs.paints.forEach { (name, hex) ->
                    val on = paint == hex
                    Box(
                        Modifier.size(if (on) 22.dp else 18.dp)
                            .shadow(if (on) 5.dp else 0.dp, androidx.compose.foundation.shape.CircleShape)
                            .clip(androidx.compose.foundation.shape.CircleShape)
                            .background(Color(0xFF000000 or hex.toLong()))
                            .clickable {
                                paint = hex
                                SxPrefs.setPaint(ctx, hex)
                                glView?.setPaint(hex)
                                toast(ctx, "车漆：$name")
                            }
                    )
                }
            }
        }

        val s = snap
        SxCard {
            SxSectionTitle("能量与续航", when {
                loading -> "读取中…"
                s?.updatedAt?.isNotEmpty() == true -> "车机 ${s?.updatedAt} · 本机 ${ui.fetchedAt} 读取"
                ui.fetchedAt.isNotEmpty() -> "本机 ${ui.fetchedAt} 读取"
                else -> ""
            }) {
                SxRefreshButton(loading) { vm.refresh(ctx) }
            }
            Spacer(Modifier.height(6.dp))
            if (s?.syncing == true) {
                Text("正在同步车辆信息…", fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else if (s?.error != null) {
                Text(
                    s.error, fontSize = 13.sp,
                    color = if (s.needLogin) MaterialTheme.colorScheme.onSurfaceVariant
                            else SxTokens.statusAccent
                )
                Spacer(Modifier.height(8.dp))
                TextButton(onClick = onOpenLogin) { Text("登录") }
            } else {
                val fuel = s?.fuelLiters?.let { String.format(java.util.Locale.CHINA, "%.1f", it) } ?: "--"
                val hybridNow = model.power != "fuel"
                val soc = s?.soc
                val chgLine = when {
                    s?.chargeOn == true -> buildString {
                        append("充电中")
                        soc?.let { append(" · ${Math.round(it)}%") }
                        s?.chargeLeftMin?.takeIf { it > 0 }?.let { append(" · 约 ${Math.round(it)} 分钟充满") }
                    }
                    s?.chargeGunIn == true -> "已插枪 · 未充电"
                    s?.chargeOn == false -> "未在充电"
                    else -> ""
                }
                // 两列：左列油量与里程，右列圆环与续航
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        Box(Modifier.height(88.dp), contentAlignment = Alignment.CenterStart) {
                            EnergyHero("可续航", s?.rangeKm?.let { "${Math.round(it)}" } ?: "--", "km")
                        }
                        EnergyItem("剩余油量（L）", fuel)
                        if (hybridNow) {
                            EnergyItem("剩余电量", soc?.let { "${Math.round(it)}%" } ?: "--")
                            EnergyItem("平均电耗（kWh/100km）",
                                s?.avgElec?.takeIf { it > 0 }?.let {
                                    String.format(java.util.Locale.CHINA, "%.1f", it)
                                } ?: "--")
                        }
                        EnergyItem("总里程（km）", s?.mileageKm?.let { "${Math.round(it)}" } ?: "--", valueSize = 18)
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                            EnergyRing(
                                fuelPct = s?.fuelPct,
                                socPct = soc,
                                hybrid = hybridNow,
                                modifier = Modifier.size(88.dp)
                            )
                        }
                        EnergyItem("预计满油续航（km）", s?.fuelFullKm?.let { "${Math.round(it)}" } ?: "--")
                        if (hybridNow) EnergyItem("纯电续航（km）", s?.evRangeKm?.let { "${Math.round(it)}" } ?: "--")
                        EnergyItem("平均油耗（L/100km）",
                            s?.avgFuel?.let { String.format(java.util.Locale.CHINA, "%.1f", it) } ?: "--")
                        if (chgLine.isNotEmpty() && (hybridNow || s?.chargeOn == true || s?.chargeGunIn == true)) {
                            // 与左列「总里程」块（标签+数值）垂直居中对齐
                            Box(Modifier.fillMaxWidth().height(42.dp), contentAlignment = Alignment.CenterStart) {
                                ChargeLine(chgLine, s?.chargeOn == true)
                            }
                        }
                    }
                }
            }
        }

        if (s != null && s.error == null) {
            var airBusy by remember { mutableStateOf(false) }
            var acTemp by remember { mutableStateOf(SxPrefs.acTemp(ctx)) }
            var acMode by remember { mutableStateOf(SxPrefs.acMode(ctx)) }
            var acWind by remember { mutableStateOf(SxPrefs.acWind(ctx)) }
            val scope = rememberCoroutineScope()
            val acModes = listOf("自动", "制冷", "制热", "通风")
            val acOn = s.acOn == true
            // 车端设定温度回读：车况给了合法值就同步滑块与本机偏好，
            // 避免车端改过温度后本页仍停在旧值；下发中不动，防止覆盖用户刚调的值
            LaunchedEffect(s.acSetTemp, airBusy) {
                val t = s.acSetTemp?.takeIf { it in 18.0..32.0 }?.let { Math.round(it).toInt() }
                    ?: return@LaunchedEffect
                if (!airBusy && t != acTemp) {
                    acTemp = t
                    SxPrefs.setAc(ctx, acTemp, acMode, acWind)
                }
            }

            fun pushAir(on: Boolean) {
                scope.launch {
                    airBusy = true
                    if (on && SxPrefs.pin(ctx).isEmpty()) toast(ctx, "提示：还没设控车码，若车端要求会校验失败")
                    SxPrefs.setAc(ctx, acTemp, acMode, acWind)
                    val r = CarApi.air(ctx, on, acTemp, acMode, acWind)
                    airBusy = false
                    if (r.optBoolean("ok", false)) {
                        toast(ctx, if (on) "空调已开：${acModes[acMode]} · ${acTemp}°C · 风量 ${acWind} 档" else "空调已关")
                        vm.refresh(ctx)
                    } else toast(ctx, "失败：" + jstr(r, "msg", "error"))
                }
            }

            SxCard {
                SxSectionTitle("座舱气候", if (airBusy) "下发中…" else if (acOn) "运行中" else "已关闭")
                Spacer(Modifier.height(14.dp))

                // 左侧大状态 + 右侧圆形电源键（比 Switch 更贴整体卡片风格）
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            if (acOn) "${acModes[acMode]} · ${acTemp}°C" else "空调已关闭",
                            fontSize = 21.sp, fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "车内 ${s.inTemp?.let { "${Math.round(it)}°C" } ?: "--"} · 车外 " +
                                (s.outTemp?.let { String.format(java.util.Locale.CHINA, "%.1f°C", it) } ?: "--") +
                                " · 风量 ${acWind} 档",
                            fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    AirPowerButton(acOn, !airBusy) { pushAir(!acOn) }
                }

                Spacer(Modifier.height(14.dp))
                Column(
                    Modifier.fillMaxWidth()
                        .clip(RoundedCornerShape(SxTokens.radiusSmall))
                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.42f))
                        .padding(horizontal = 14.dp, vertical = 13.dp)
                ) {
                    Text("模式", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(8.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        acModes.forEachIndexed { i, n ->
                            AirModeTile(n, i == acMode, Modifier.weight(1f)) {
                                acMode = i
                                SxPrefs.setAc(ctx, acTemp, acMode, acWind)
                                if (acOn) pushAir(true)
                            }
                        }
                    }
                    Spacer(Modifier.height(14.dp))
                    AirStepper(
                        label = "温度", value = "$acTemp°C",
                        onMinus = {
                            if (acTemp > 18) { acTemp--; SxPrefs.setAc(ctx, acTemp, acMode, acWind); if (acOn) pushAir(true) }
                        },
                        onPlus = {
                            if (acTemp < 32) { acTemp++; SxPrefs.setAc(ctx, acTemp, acMode, acWind); if (acOn) pushAir(true) }
                        }
                    )
                    Spacer(Modifier.height(10.dp))
                    AirStepper(
                        label = "风量", value = "$acWind 档",
                        onMinus = {
                            if (acWind > 1) { acWind--; SxPrefs.setAc(ctx, acTemp, acMode, acWind); if (acOn) pushAir(true) }
                        },
                        onPlus = {
                            if (acWind < 8) { acWind++; SxPrefs.setAc(ctx, acTemp, acMode, acWind); if (acOn) pushAir(true) }
                        }
                    )
                }
                Spacer(Modifier.height(9.dp))
                Text(
                    if (acOn) "改动会立即下发到车端" else "关着的时候改参数只存本机，下次开启会带上",
                    fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                // 舒适功能：座椅加热 / 通风 / 方向盘加热 / 按摩，云端指令集里有才摆
                val fns = comfortFns(cmds)
                if (fns.isNotEmpty()) {
                    Spacer(Modifier.height(14.dp))
                    Text("舒适功能", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(8.dp))
                    fns.chunked(2).forEach { rowFns ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            rowFns.forEach { fn ->
                                ComfortChip(
                                    label = fn.label,
                                    on = comfortState[fn.label],
                                    busy = comfortBusy == fn.label,
                                    modifier = Modifier.weight(1f)
                                ) {
                                    if (comfortBusy.isNotEmpty()) return@ComfortChip
                                    val turningOff = comfortState[fn.label] == true && fn.offCmd != null
                                    val target = if (turningOff) fn.offCmd!! else fn.onCmd
                                    comfortBusy = fn.label
                                    scope.launch {
                                        val r = CarApi.control(ctx, target)
                                        comfortBusy = ""
                                        if (r.optBoolean("ok", false)) {
                                            comfortState = comfortState + (fn.label to !turningOff)
                                            toast(ctx, "${fn.label}已下发")
                                        } else {
                                            toast(ctx, "${fn.label}失败：" + jstr(r, "msg", "error").ifEmpty { "车辆未响应" })
                                        }
                                    }
                                }
                            }
                            if (rowFns.size == 1) Spacer(Modifier.weight(1f))
                        }
                        Spacer(Modifier.height(8.dp))
                    }
                }
            }
        }
        SxCard {
            SxSectionTitle("车况速览")
            Spacer(Modifier.height(10.dp))
            if (s?.syncing == true) {
                Text("正在同步车辆信息…", fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else if (s?.error != null) {
                Text(s.error, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else if (s != null) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    SxVital("车锁", if (s.locked) "已锁" else "未锁", Modifier.weight(1f), warn = !s.locked)
                    SxVital("发动机", s.engineLabel, Modifier.weight(1f), warn = s.engineLabel == "运行中")
                }
                Spacer(Modifier.height(10.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    SxVital("车门", if (s.doorsOpen.isEmpty()) "全关" else s.doorsOpen.joinToString("、") + " 开",
                        Modifier.weight(1f), warn = s.doorsOpen.isNotEmpty())
                    SxVital("车窗", if (s.windowsOpen.isEmpty()) "全关" else s.windowsOpen.joinToString("、") + " 开",
                        Modifier.weight(1f), warn = s.windowsOpen.isNotEmpty())
                }
                Spacer(Modifier.height(10.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    SxVital("后备箱", if (s.trunkOpen) "已开启" else "已关闭", Modifier.weight(1f), warn = s.trunkOpen)
                    SxVital("引擎盖", if (s.hoodOpen) "已开启" else "已关闭", Modifier.weight(1f), warn = s.hoodOpen)
                }
            } else {
                Text("读取中…", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }

        SxCard {
            SxSectionTitle("胎压监测", when {
                s == null -> ""
                s.tireWarn > 0 -> "kPa · ${s.tireWarn} 项异常"
                else -> "kPa · 胎压正常"
            })
            Spacer(Modifier.height(10.dp))
            val tires = s?.tires ?: emptyList()
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TireCell(tires.getOrNull(0), Modifier.weight(1f))
                TireCell(tires.getOrNull(1), Modifier.weight(1f))
            }
            Spacer(Modifier.height(8.dp))
            Box(
                Modifier.fillMaxWidth().height(30.dp)
                    .clip(RoundedCornerShape(SxTokens.radiusMicro))
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)),
                contentAlignment = Alignment.Center
            ) {
                Text("四轮对应实车位置 · 左前/右前 — 左后/右后", fontSize = 10.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TireCell(tires.getOrNull(2), Modifier.weight(1f))
                TireCell(tires.getOrNull(3), Modifier.weight(1f))
            }
        }

        Spacer(Modifier.height(4.dp))
    }
}

/**
 * 能量圆环：左半圈按油量百分比、右半圈按电量百分比，两半都从底部起往上填，
 * 一半最多占到 50%，也就是油满 + 电满时才刚好把整圈填满。
 * 中心显示油量百分比（混动时下面再叠一行电量百分比）。
 */
@Composable
private fun EnergyRing(
    fuelPct: Double?,
    socPct: Double?,
    hybrid: Boolean,
    modifier: Modifier = Modifier
) {
    val fuelFrac = ((fuelPct ?: 0.0) / 100.0).coerceIn(0.0, 1.0).toFloat()
    val socFrac = if (hybrid) ((socPct ?: 0.0) / 100.0).coerceIn(0.0, 1.0).toFloat() else 0f
    val track = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.75f)
    Box(modifier, contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val sw = 9.dp.toPx()
            val inset = sw / 2f
            val arcSize = androidx.compose.ui.geometry.Size(size.width - sw, size.height - sw)
            drawArc(
                color = track, startAngle = 0f, sweepAngle = 360f, useCenter = false,
                topLeft = androidx.compose.ui.geometry.Offset(inset, inset), size = arcSize,
                style = Stroke(width = sw, cap = StrokeCap.Round)
            )
            if (fuelFrac > 0.004f) {
                drawArc(
                    // 纯燃油车：整圈按油量百分比；混动：左半圈最多 50%
                    color = SxTokens.ok,
                    startAngle = if (hybrid) 180f else -90f,
                    sweepAngle = (if (hybrid) 180f else 360f) * fuelFrac,
                    useCenter = false,
                    topLeft = androidx.compose.ui.geometry.Offset(inset, inset), size = arcSize,
                    style = Stroke(width = sw, cap = StrokeCap.Round)
                )
            }
            if (socFrac > 0.004f) {
                drawArc(
                    color = SxTokens.ev, startAngle = 0f, sweepAngle = 180f * socFrac, useCenter = false,
                    topLeft = androidx.compose.ui.geometry.Offset(inset, inset), size = arcSize,
                    style = Stroke(width = sw, cap = StrokeCap.Round)
                )
            }
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                fuelPct?.let { "油 ${Math.round(it)}%" } ?: "油 --",
                fontSize = 13.sp, fontWeight = FontWeight.Bold,
                color = if (fuelPct == null) MaterialTheme.colorScheme.onSurfaceVariant else SxTokens.ok
            )
            if (hybrid) {
                Text(
                    socPct?.let { "电 ${Math.round(it)}%" } ?: "电 --",
                    fontSize = 13.sp, fontWeight = FontWeight.Bold,
                    color = SxTokens.ev
                )
            }
        }
    }
}

/** 舒适功能：一条能力对应一对“开/关”指令，云端没下发就整条不出现 */
internal data class ComfortFn(val label: String, val onCmd: String, val offCmd: String?)

internal fun comfortFns(cmds: List<String>): List<ComfortFn> {
    fun isOff(c: String): Boolean {
        val l = c.lowercase()
        return l.startsWith("close") || l.startsWith("off") || l.startsWith("stop") ||
            l.startsWith("end") || l.startsWith("cancel")
    }
    fun hit(c: String, tokens: List<String>): Boolean {
        val l = c.lowercase()
        return tokens.all { l.contains(it) }
    }
    val defs = listOf(
        "座椅加热" to listOf(listOf("seat", "heat"), listOf("seat", "warm")),
        "座椅通风" to listOf(listOf("seat", "vent"), listOf("seat", "blow"), listOf("seat", "fan")),
        "方向盘加热" to listOf(listOf("steer", "heat"), listOf("wheel", "heat")),
        "座椅按摩" to listOf(listOf("massage"))
    )
    val out = ArrayList<ComfortFn>()
    for ((label, groups) in defs) {
        val hits = cmds.filter { c -> groups.any { g -> hit(c, g) } }
        if (hits.isEmpty()) continue
        val onCmd = hits.firstOrNull { !isOff(it) } ?: hits.first()
        val offCmd = hits.firstOrNull { isOff(it) }
        if (isOff(onCmd) && offCmd == null) continue
        out.add(ComfortFn(label, onCmd, offCmd))
    }
    return out
}

@Composable
private fun ComfortChip(
    label: String,
    on: Boolean?,
    busy: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val bg = when {
        busy -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f)
        on == true -> SxTokens.ok.copy(alpha = 0.14f)
        else -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.42f)
    }
    val fg = when {
        on == true -> SxTokens.ok
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Box(
        modifier
            .clip(RoundedCornerShape(SxTokens.radiusSmall))
            .background(bg)
            .then(if (busy) Modifier else Modifier.clickable { onClick() })
            .padding(horizontal = 12.dp, vertical = 11.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            if (busy) "$label…" else label,
            fontSize = 12.5.sp, fontWeight = FontWeight.Medium, color = fg
        )
    }
}

/** 能量卡里的单个指标：标签在上、数值在下 */
@Composable
private fun EnergyItem(label: String, value: String, valueSize: Int = 22) {
    Column {
        Text(label, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(3.dp))
        Text(
            value, fontSize = valueSize.sp, fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

/** 充电状态行：小圆点 + 文字 */
@Composable
private fun ChargeLine(text: String, charging: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(7.dp)
                .clip(androidx.compose.foundation.shape.CircleShape)
                .background(if (charging) SxTokens.charge else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f))
        )
        Spacer(Modifier.size(8.dp))
        Text(text, fontSize = 16.sp, color = if (charging) SxTokens.charge else MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** 主数值：大号数字 + 基线对齐的小单位，标签在下 */
@Composable
private fun EnergyHero(label: String, value: String, unit: String) {
    Column {
        Row(verticalAlignment = Alignment.Bottom) {
            Text(
                value, fontSize = 44.sp, fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.alignByBaseline()
            )
            Spacer(Modifier.size(4.dp))
            Text(
                unit, fontSize = 15.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.alignByBaseline()
            )
        }
        Spacer(Modifier.height(4.dp))
        Text(label, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}