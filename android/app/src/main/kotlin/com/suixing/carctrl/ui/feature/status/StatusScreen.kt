package com.suixing.carctrl.ui.feature.status

import android.content.Context
import android.graphics.BitmapFactory
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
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
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suixing.carctrl.ui.*
import kotlinx.coroutines.launch

/* ---------------- 页面配色（深色定版，不跟随系统明暗） ---------------- */
private val Ink = Color(0xFFEEF2F7)
private val InkDim = Color(0xFF8792A1)
private val InkFaint = Color(0x668792A1)
private val Warn = Color(0xFFF0C070)
private val AccentC = Color(0xFF6EF2C8)
private val PageBase = Color(0xFF060B13)
private val CardFillTop = Color(0x12FFFFFF)
private val CardFillBottom = Color(0x08FFFFFF)
private val CardLine = Color(0x1A6EF2C8)

/**
 * 车况页：整幅背景 + 静态车图 + 分层卡片。
 *
 * 顺序（与定版设计稿一致）：车辆昵称 → 总可续航 → 车图 → 车况速览（3×2）
 * → 能量与续航（燃油 2×2 / 混动按动力分排）→ 座舱气候。
 */
@Composable
fun StatusPage(onOpenLogin: () -> Unit = {}, refreshTick: Int = 0) {
    val ctx = LocalContext.current
    val vm = remember {
        androidx.lifecycle.ViewModelProvider(ctx as androidx.activity.ComponentActivity)
            .get(StatusViewModel::class.java)
    }
    val ui by vm.state.collectAsState()
    LaunchedEffect(Unit) { vm.start(ctx) }
    LaunchedEffect(refreshTick) { vm.refreshIfNew(ctx, refreshTick) }

    val snap = ui.snap
    val loading = ui.loading
    val selectedModel = CarModels.selected(ctx)
    val model = if (CarModels.isManual(ctx)) selectedModel else (ui.model ?: selectedModel)
    val hybrid = model.power != "fuel"
    val nick = SxPrefs.carNick(ctx)

    val bg = rememberAsset(ctx, "status/bg.webp")
    val car = remember(model.image) {
        model.image?.let { loadAssetBitmap(ctx, "status/$it") }
    }

    BoxWithConstraints(Modifier.fillMaxSize().background(PageBase)) {
        val h = maxHeight

        // 整页一条滚动链：背景画在这条链的最底层，跟内容一起往上滚，
        // 不会固定在视口里，也不会被裁成一条细光带
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                .drawBehind {
                    val vh = h.toPx()
                    bg?.let { bmp ->
                        val s = size.width / bmp.width
                        drawImage(
                            image = bmp,
                            dstOffset = IntOffset(0, (-vh * 0.04f).toInt()),
                            dstSize = IntSize(size.width.toInt(), (bmp.height * s).toInt())
                        )
                    }
                    // 下段收进深色，卡片压在过渡区上
                    drawRect(
                        Brush.verticalGradient(
                            listOf(Color(0x0003050A), Color(0xD903050A), PageBase),
                            startY = vh * 0.52f, endY = vh * 1.02f
                        ),
                        topLeft = Offset(0f, vh * 0.52f),
                        size = Size(size.width, vh)
                    )
                    // 径向暗角，把视线压到车身上
                    drawRect(
                        Brush.radialGradient(
                            0.36f to Color(0x00000000),
                            0.74f to Color(0x5C000000),
                            1f to Color(0xA8000000),
                            center = Offset(size.width / 2f, vh * 0.24f),
                            radius = size.width * 1.32f
                        )
                    )
                }
        ) {

        // 车图和背景光带保持原定位；顶部文字放大后叠在车图上方的透明留白区，
        // 不参与车图位置计算。
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val carWidth = maxWidth - 40.dp
            val carHeight = carWidth * (630f / 1120f)
            val carTop = 132.dp

            Column(Modifier.fillMaxWidth().statusBarsPadding()) {
                Spacer(Modifier.height(carTop))
                Spacer(Modifier.height(carHeight))
                Spacer(Modifier.height(14.dp))
            }

            if (car != null) {
                Image(
                    bitmap = car, contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .statusBarsPadding()
                        .padding(start = 20.dp, end = 20.dp, top = carTop)
                        .fillMaxWidth()
                        .aspectRatio(1120f / 630f)
                )
            } else {
                Box(
                    Modifier
                        .align(Alignment.TopStart)
                        .statusBarsPadding()
                        .padding(start = 20.dp, end = 20.dp, top = carTop)
                        .fillMaxWidth()
                        .aspectRatio(1120f / 630f),
                    contentAlignment = Alignment.Center
                ) {
                    Text("暂无车辆图片", fontSize = 12.sp, color = InkDim)
                }
            }

            Column(
                Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 20.dp)
            ) {
                Spacer(Modifier.height(16.dp))

                // ① 车辆昵称 + 能源类型
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Row(
                        Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(Modifier.size(5.dp).clip(CircleShape).background(AccentC))
                        Spacer(Modifier.width(7.dp))
                        Text(
                            nick, fontSize = 32.sp, lineHeight = 38.sp,
                            fontWeight = FontWeight.Bold, color = Ink,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            model.powerLabel, fontSize = 10.5.sp,
                            color = InkDim.copy(alpha = 0.78f)
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    StatusRefreshButton(loading) { vm.refresh(ctx) }
                }

                Spacer(Modifier.height(8.dp))

                // ② 总可续航：燃油给油量续航，混动给油电合计
                Text(
                    "总可续航", fontSize = 13.sp, lineHeight = 25.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = InkDim.copy(alpha = 0.82f)
                )
                Spacer(Modifier.height(2.dp))
                Row(verticalAlignment = Alignment.Bottom) {
                    Text(
                        snap?.rangeKm?.let { "" + Math.round(it) } ?: "--",
                        fontSize = 52.sp, fontWeight = FontWeight.ExtraBold,
                        lineHeight = 57.sp, letterSpacing = 0.2.sp,
                        fontFamily = androidx.compose.ui.text.font.FontFamily.SansSerif
                    )
                    Spacer(Modifier.width(5.dp))
                    Text(
                        "km", fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                        color = InkDim.copy(alpha = 0.85f),
                        modifier = Modifier.padding(bottom = 8.dp)
                    )
                }
            }
        }

        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp)) {
            Spacer(Modifier.height(2.dp))

            // 未登录 / 技术错误：做成卡片区第一块，不再浮在底部挡内容
            if (snap?.error != null) {
                Box(
                    Modifier.fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp)).background(Color(0x1FFFFFFF))
                        .clickable { onOpenLogin() }
                        .padding(horizontal = 14.dp, vertical = 12.dp)
                ) {
                    Text(
                        snap?.error.orEmpty(), fontSize = 12.sp,
                        color = if (snap?.needLogin == true) InkDim else Warn
                    )
                }
                Spacer(Modifier.height(10.dp))
            }

            // ③ 车况速览（3×2）
            VitalsCard(snap, loading, ui.fetchedAt) { vm.refresh(ctx) }

            Spacer(Modifier.height(12.dp))

            // ④ 能量与续航
            EnergyCard(snap, hybrid, loading) { vm.refresh(ctx) }

            Spacer(Modifier.height(12.dp))

            // ⑤ 座舱气候
            AirCard(snap, loading) { vm.refresh(ctx) }

            Spacer(Modifier.height(26.dp))
        }
        }
    }
}

/* ---------------- 玻璃卡 ---------------- */

@Composable
private fun GlassCard(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(Brush.verticalGradient(listOf(CardFillTop, CardFillBottom)))
            .drawBehind {
                drawRoundRect(
                    color = CardLine,
                    topLeft = Offset(0.5f, 0.5f),
                    size = Size(size.width - 1f, size.height - 1f),
                    cornerRadius = CornerRadius(18.dp.toPx()),
                    style = Stroke(width = 1f)
                )
            }
            .padding(horizontal = 13.dp, vertical = 13.dp),
        content = content
    )
}

@Composable
private fun CardTitle(title: String, trailing: @Composable (() -> Unit)? = null) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(title, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = Ink)
        trailing?.invoke()
    }
}

@Composable
private fun StatusRefreshButton(loading: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .height(30.dp)
            .clip(CircleShape)
            .background(Color(0x14A9CCFF))
            .border(1.dp, Color(0x26B9D6FF), CircleShape)
            .clickable(enabled = !loading) { onClick() }
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            if (loading) "刷新中" else "刷新",
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Medium,
            color = if (loading) InkFaint else Color(0xFFDCEBFF)
        )
    }
}

/* ---------------- 3. 车况速览 ---------------- */

@Composable
private fun VitalsCard(s: CarSnapshot?, loading: Boolean, fetchedAt: String, onRefresh: () -> Unit) {
    val cells = ArrayList<VitalCell>()
    cells.add(VitalCell(VitalIcon.Lock, "车锁",
        if (s == null) "--" else if (s.locked) "已锁" else "未锁", s != null && !s.locked))
    cells.add(VitalCell(VitalIcon.Door, "车门",
        if (s == null) "--" else if (s.doorsOpen.isEmpty()) "全关" else s.doorsOpen.size.toString() + " 门开",
        s != null && s.doorsOpen.isNotEmpty()))
    cells.add(VitalCell(VitalIcon.Window, "车窗",
        if (s == null) "--" else if (s.windowsOpen.isEmpty()) "全关" else s.windowsOpen.size.toString() + " 窗开",
        s != null && s.windowsOpen.isNotEmpty()))
    cells.add(VitalCell(VitalIcon.Trunk, "后备箱",
        if (s == null) "--" else if (s.trunkOpen) "已开启" else "已关闭", s != null && s.trunkOpen))
    cells.add(VitalCell(VitalIcon.Engine, "发动机",
        s?.engineLabel ?: "--", s?.engineLabel == "运行中"))
    cells.add(VitalCell(VitalIcon.Tire, "胎压",
        if (s == null) "--" else if (s.tireWarn > 0) s.tireWarn.toString() + " 项异常" else "正常",
        s != null && s.tireWarn > 0))

    GlassCard {
        CardTitle("车况速览") {
            Text(
                when {
                    loading -> "读取中…"
                    fetchedAt.isNotEmpty() -> fetchedAt + " 更新"
                    else -> "点击刷新"
                },
                fontSize = 10.sp, color = InkFaint,
                modifier = Modifier.clickable { onRefresh() }
            )
        }
        Spacer(Modifier.height(9.dp))
        var i = 0
        while (i < cells.size) {
            if (i > 0) Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                var j = i
                while (j < i + 3 && j < cells.size) {
                    VitalTile(cells[j], Modifier.weight(1f))
                    j++
                }
                while (j < i + 3) {
                    Spacer(Modifier.weight(1f))
                    j++
                }
            }
            i += 3
        }
    }
}

private data class VitalCell(val icon: VitalIcon, val label: String, val value: String, val warn: Boolean)

@Composable
private fun VitalTile(c: VitalCell, modifier: Modifier = Modifier) {
    Column(
        modifier
            .height(64.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0x0AFFFFFF))
            .padding(start = 11.dp, end = 6.dp),
        verticalArrangement = Arrangement.Center
    ) {
        Row(
            Modifier.height(18.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            VitalIconView(c.icon, if (c.warn) Warn else InkDim.copy(alpha = 0.55f))
            Spacer(Modifier.width(6.dp))
            Text(
                c.label, fontSize = 10.5.sp,
                color = if (c.warn) Warn.copy(alpha = 0.8f) else InkFaint
            )
        }
        Spacer(Modifier.height(2.dp))
        Text(
            c.value, fontSize = 18.sp, fontWeight = FontWeight.SemiBold,
            color = if (c.warn) Warn else Ink,
            maxLines = 1, overflow = TextOverflow.Ellipsis
        )
    }
}

/* ---------------- 4. 能量与续航 ---------------- */

@Composable
private fun EnergyCard(s: CarSnapshot?, hybrid: Boolean, loading: Boolean, onRefresh: () -> Unit) {
    GlassCard {
        CardTitle("能量与续航") {
            Text(
                when {
                    loading -> "读取中…"
                    s?.updatedAt?.isNotEmpty() == true -> "车机 " + s.updatedAt
                    else -> "点击刷新"
                },
                fontSize = 10.sp, color = InkFaint,
                modifier = Modifier.clickable { onRefresh() }
            )
        }
        Spacer(Modifier.height(10.dp))

        val fuel = fmt1(s?.fuelLiters)
        val fuelFull = s?.fuelFullKm?.let { "" + Math.round(it) } ?: "--"
        val avgFuel = fmt1(s?.avgFuel)
        val mile = s?.mileageKm?.let { "" + Math.round(it) } ?: "--"
        val soc = s?.soc?.let { "" + Math.round(it) } ?: "--"
        val evFull = s?.evRangeKm?.let { "" + Math.round(it) } ?: "--"
        val avgElec = fmt1(s?.avgElec)

        if (hybrid) {
            // 混动：电量一排 → 油量一排 → 总里程单独一排
            MetricRow(listOf(
                Metric("剩余电量", soc, "%"),
                Metric("预计满电续航", evFull, "km"),
                Metric("平均电耗", avgElec, "kWh/100")
            ))
            Spacer(Modifier.height(12.dp))
            MetricRow(listOf(
                Metric("剩余油量", fuel, "L"),
                Metric("预计满油续航", fuelFull, "km"),
                Metric("平均油耗", avgFuel, "L/100")
            ))
            Spacer(Modifier.height(12.dp))
            MetricRow(listOf(Metric("总里程", mile, "km")))
        } else {
            MetricRow(listOf(
                Metric("剩余油量", fuel, "L"),
                Metric("预计满油续航", fuelFull, "km")
            ), two = true)
            Spacer(Modifier.height(12.dp))
            MetricRow(listOf(
                Metric("平均油耗", avgFuel, "L/100km"),
                Metric("总里程", mile, "km")
            ), two = true)
        }

        val chg = when {
            s?.chargeOn == true -> buildString {
                append("充电中")
                s.soc?.let { append(" · ").append(Math.round(it)).append("%") }
                s.chargeLeftMin?.takeIf { it > 0 }?.let { append(" · 约 ").append(Math.round(it)).append(" 分钟充满") }
            }
            s?.chargeGunIn == true -> "已插枪 · 未充电"
            else -> ""
        }
        if (chg.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(6.dp).clip(CircleShape)
                        .background(if (s?.chargeOn == true) AccentC else InkFaint)
                )
                Spacer(Modifier.width(7.dp))
                Text(chg, fontSize = 11.sp, color = if (s?.chargeOn == true) AccentC else InkDim)
            }
        }
    }
}

private fun fmt1(d: Double?): String =
    d?.let { String.format(java.util.Locale.CHINA, "%.1f", it) } ?: "--"

private data class Metric(val label: String, val value: String, val unit: String)

@Composable
private fun MetricRow(items: List<Metric>, two: Boolean = false) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        items.forEach { m ->
            Column(Modifier.weight(1f)) {
                Text(m.label, fontSize = 9.5.sp, color = InkFaint, maxLines = 1)
                Spacer(Modifier.height(2.dp))
                Row(verticalAlignment = Alignment.Bottom) {
                    Text(
                        m.value, fontSize = 19.sp, fontWeight = FontWeight.SemiBold,
                        color = Ink, maxLines = 1
                    )
                    Spacer(Modifier.width(2.dp))
                    Text(
                        m.unit, fontSize = 10.sp, color = InkFaint,
                        modifier = Modifier.padding(bottom = 2.dp)
                    )
                }
            }
        }
        if (two && items.size == 1) {
            Spacer(Modifier.weight(1f))
            Spacer(Modifier.weight(1f))
        }
    }
}

/* ---------------- 5. 座舱气候 ---------------- */

@Composable
private fun AirCard(s: CarSnapshot?, loading: Boolean, onRefresh: () -> Unit) {
    val ctx = LocalContext.current
    var busy by remember { mutableStateOf(false) }
    var showDetail by remember { mutableStateOf(false) }
    var acTemp by remember { mutableStateOf(SxPrefs.acTemp(ctx)) }
    var acMode by remember { mutableStateOf(SxPrefs.acMode(ctx)) }
    var acWind by remember { mutableStateOf(SxPrefs.acWind(ctx)) }
    val scope = rememberCoroutineScope()
    val acModes = listOf("自动", "制冷", "制热", "通风")
    val acOn = s?.acOn == true

    // 车端回读温度：车端改过就同步过来；下发中不动，避免覆盖用户刚点下的值
    LaunchedEffect(s?.acSetTemp, busy) {
        val t = s?.acSetTemp?.takeIf { it >= 18.0 && it <= 32.0 }?.let { Math.round(it).toInt() }
            ?: return@LaunchedEffect
        if (!busy && t != acTemp) {
            acTemp = t
            SxPrefs.setAc(ctx, acTemp, acMode, acWind)
        }
    }

    fun push(on: Boolean) {
        scope.launch {
            busy = true
            if (on && SxPrefs.pin(ctx).isEmpty()) toast(ctx, "提示：还没设控车码，若车端要求会校验失败")
            SxPrefs.setAc(ctx, acTemp, acMode, acWind)
            val r = CarApi.air(ctx, on, acTemp, acMode, acWind)
            busy = false
            if (r.optBoolean("ok", false)) {
                toast(ctx, if (on) "空调已开：" + acModes[acMode] + " · " + acTemp + "°C · 风量 " + acWind + " 档" else "空调已关")
                onRefresh()
            } else toast(ctx, "失败：" + jstr(r, "msg", "error"))
        }
    }

    GlassCard {
        CardTitle("座舱气候") {
            Text(
                s?.inTemp?.let { "车内 " + Math.round(it) + "°C" } ?: "车内 --",
                fontSize = 10.sp, color = InkFaint
            )
        }
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).clickable { showDetail = true }) {
                Text(
                    if (loading && s == null) "读取中…"
                    else if (acOn) acModes[acMode] + " · " + acTemp + "°C" else "空调已关闭",
                    fontSize = 16.5.sp, fontWeight = FontWeight.SemiBold,
                    color = if (acOn) Ink else Ink.copy(alpha = 0.72f)
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    if (acOn)
                        "风量 " + acWind + " 档 · 车外 " +
                            (s?.outTemp?.let { String.format(java.util.Locale.CHINA, "%.1f°C", it) } ?: "--")
                    else "点这里调模式、温度与风量",
                    fontSize = 10.5.sp, color = InkDim.copy(alpha = 0.62f)
                )
            }
            Box(
                Modifier.size(44.dp).clip(CircleShape)
                    .background(if (acOn) Color(0x226EF2C8) else Color(0x0DFFFFFF))
                    .drawBehind {
                        drawCircle(
                            color = if (acOn) Color(0x556EF2C8) else Color(0x17FFFFFF),
                            radius = size.minDimension / 2f - 0.5f,
                            style = Stroke(width = 1f)
                        )
                    }
                    .clickable(enabled = !busy) { push(!acOn) },
                contentAlignment = Alignment.Center
            ) {
                PowerGlyph(if (acOn) AccentC else InkDim.copy(alpha = 0.6f))
            }
        }
    }

    if (showDetail) {
        AirDetailDialog(
            acOn = acOn, busy = busy, modes = acModes,
            mode = acMode, temp = acTemp, wind = acWind,
            onMode = { acMode = it; SxPrefs.setAc(ctx, acTemp, acMode, acWind); if (acOn) push(true) },
            onTemp = { acTemp = it; SxPrefs.setAc(ctx, acTemp, acMode, acWind); if (acOn) push(true) },
            onWind = { acWind = it; SxPrefs.setAc(ctx, acTemp, acMode, acWind); if (acOn) push(true) },
            onDismiss = { showDetail = false }
        )
    }
}

@Composable
private fun AirDetailDialog(
    acOn: Boolean, busy: Boolean, modes: List<String>,
    mode: Int, temp: Int, wind: Int,
    onMode: (Int) -> Unit, onTemp: (Int) -> Unit, onWind: (Int) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF10151C),
        title = { Text("座舱气候", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = Ink) },
        text = {
            Column {
                Text(
                    if (acOn) "运行中 · 改动会立即下发" else "已关闭 · 改动只存本机，下次开启带上",
                    fontSize = 11.sp, color = InkDim
                )
                Spacer(Modifier.height(14.dp))
                Text("模式", fontSize = 10.sp, color = InkFaint)
                Spacer(Modifier.height(7.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    var i = 0
                    while (i < modes.size) {
                        Box(
                            Modifier.weight(1f).height(34.dp).clip(RoundedCornerShape(9.dp))
                                .background(if (i == mode) Color(0x226EF2C8) else Color(0x0DFFFFFF))
                                .clickable(enabled = !busy) { onMode(i) },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(modes[i], fontSize = 12.sp, color = if (i == mode) AccentC else InkDim)
                        }
                        i++
                    }
                }
                Spacer(Modifier.height(14.dp))
                StepperRow("温度", temp.toString() + "°C", temp > 18, temp < 32, busy,
                    { onTemp(temp - 1) }, { onTemp(temp + 1) })
                Spacer(Modifier.height(10.dp))
                StepperRow("风量", wind.toString() + " 档", wind > 1, wind < 8, busy,
                    { onWind(wind - 1) }, { onWind(wind + 1) })
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("完成") } }
    )
}

@Composable
private fun StepperRow(
    label: String, value: String,
    minusEnabled: Boolean, plusEnabled: Boolean, busy: Boolean,
    onMinus: () -> Unit, onPlus: () -> Unit
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, fontSize = 11.sp, color = InkDim)
        Spacer(Modifier.weight(1f))
        Box(
            Modifier.size(30.dp).clip(CircleShape).background(Color(0x0DFFFFFF))
                .clickable(enabled = minusEnabled && !busy) { onMinus() },
            contentAlignment = Alignment.Center
        ) { Text("−", fontSize = 15.sp, color = if (minusEnabled) Ink else InkFaint) }
        Text(
            value, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Ink,
            modifier = Modifier.padding(horizontal = 12.dp)
        )
        Box(
            Modifier.size(30.dp).clip(CircleShape).background(Color(0x0DFFFFFF))
                .clickable(enabled = plusEnabled && !busy) { onPlus() },
            contentAlignment = Alignment.Center
        ) { Text("+", fontSize = 15.sp, color = if (plusEnabled) Ink else InkFaint) }
    }
}

/* ---------------- 图标（Canvas 手绘 24×24，不依赖图标包） ---------------- */

private enum class VitalIcon { Lock, Door, Window, Trunk, Engine, Tire }

@Composable
private fun VitalIconView(kind: VitalIcon, tint: Color, size: Dp = 15.dp) {
    Canvas(Modifier.size(size)) {
        val u = this.size.minDimension / 24f
        val strokeWidth = 1.8f * u
        val st = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round)
        fun o(x: Float, y: Float) = Offset(x * u, y * u)
        fun line(x1: Float, y1: Float, x2: Float, y2: Float) =
            drawLine(tint, o(x1, y1), o(x2, y2), strokeWidth = strokeWidth, cap = StrokeCap.Round)
        fun rect(x: Float, y: Float, w: Float, h: Float, r: Float) =
            drawRoundRect(tint, o(x, y), Size(w * u, h * u), CornerRadius(r * u), style = st)
        fun circle(cx: Float, cy: Float, radius: Float) =
            drawCircle(tint, radius * u, o(cx, cy), style = st)
        fun dot(cx: Float, cy: Float, radius: Float) =
            drawCircle(tint, radius * u, o(cx, cy))
        fun path(block: Path.() -> Unit) {
            drawPath(Path().apply(block), tint, style = st)
        }

        when (kind) {
            VitalIcon.Lock -> {
                rect(4.5f, 10.5f, 15f, 9.5f, 2.4f)
                path {
                    moveTo(8f * u, 10.5f * u)
                    lineTo(8f * u, 7.8f * u)
                    cubicTo(8f * u, 4.4f * u, 16f * u, 4.4f * u, 16f * u, 7.8f * u)
                    lineTo(16f * u, 10.5f * u)
                }
                dot(12f, 15.2f, 1.1f)
            }
            VitalIcon.Door -> {
                rect(6f, 3.5f, 12f, 17f, 1.6f)
                line(4f, 20.5f, 20f, 20.5f)
                dot(14.4f, 12f, 0.95f)
            }
            VitalIcon.Window -> {
                rect(4f, 5f, 16f, 14f, 2f)
                line(4f, 12f, 20f, 12f)
            }
            VitalIcon.Trunk -> {
                rect(3f, 4f, 18f, 4.2f, 1.2f)
                path {
                    moveTo(5f * u, 8.2f * u)
                    lineTo(5f * u, 18.4f * u)
                    quadraticTo(5f * u, 20f * u, 6.6f * u, 20f * u)
                    lineTo(17.4f * u, 20f * u)
                    quadraticTo(19f * u, 20f * u, 19f * u, 18.4f * u)
                    lineTo(19f * u, 8.2f * u)
                }
                line(10f, 12.3f, 14f, 12.3f)
            }
            VitalIcon.Engine -> {
                line(10f, 5.5f, 14f, 5.5f)
                line(12f, 5.5f, 12f, 8.5f)
                rect(6f, 8.5f, 10f, 8.5f, 2f)
                path {
                    moveTo(16f * u, 11.5f * u)
                    lineTo(19f * u, 11.5f * u)
                    lineTo(19f * u, 14.5f * u)
                    lineTo(16f * u, 14.5f * u)
                }
                line(4f, 12.75f, 6f, 12.75f)
            }
            VitalIcon.Tire -> {
                circle(12f, 12f, 8.3f)
                circle(12f, 12f, 3.1f)
            }
        }
    }
}

@Composable
private fun PowerGlyph(tint: Color) {
    Canvas(Modifier.size(20.dp)) {
        val u = this.size.minDimension / 24f
        val st = Stroke(width = 1.8f * u, cap = StrokeCap.Round)
        drawLine(
            tint, Offset(12 * u, 4 * u), Offset(12 * u, 11 * u),
            strokeWidth = 1.8f * u, cap = StrokeCap.Round
        )
        val p = Path().apply {
            moveTo(7.2f * u, 6.8f * u)
            cubicTo(3.4f * u, 9.6f * u, 3.9f * u, 15.2f * u, 7.7f * u, 17.4f * u)
            cubicTo(9.8f * u, 18.6f * u, 12.6f * u, 18.6f * u, 14.7f * u, 17.4f * u)
            cubicTo(18.5f * u, 15.2f * u, 19f * u, 9.6f * u, 15.2f * u, 6.8f * u)
        }
        drawPath(p, tint, style = st)
    }
}

/* ---------------- 资源加载 ---------------- */

private fun loadAssetBitmap(ctx: Context, path: String): ImageBitmap? = runCatching {
    ctx.assets.open(path).use { BitmapFactory.decodeStream(it) }
}.getOrNull()?.asImageBitmap()

@Composable
private fun rememberAsset(ctx: Context, path: String): ImageBitmap? =
    remember(path) { loadAssetBitmap(ctx, path) }
