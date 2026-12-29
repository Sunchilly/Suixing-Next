package com.suixing.carctrl.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 全局视觉层：与车况页同一套色板与卡片质感。
 * 车况页是「整幅背景 + 车图」的特例，其余页统一走 SxPage / SxGlassCard，
 * 保证四个 tab 在底色、卡片、字阶、强调色上完全一致，不出现一片白一片黑。
 */
object SxUi {
    val Page = Color(0xFF060B13)
    val Ink = Color(0xFFF2F6FB)
    val InkDim = Color(0xFF8792A1)
    val InkFaint = Color(0x668792A1)
    val Accent = Color(0xFF6EF2C8)
    val AccentDim = Color(0x1F6EF2C8)
    val LineAccent = Color(0x4D6EF2C8)
    val Warn = Color(0xFFF0C070)
    val Danger = Color(0xFFE47070)

    val GlassTop = Color(0x12FFFFFF)
    val GlassBottom = Color(0x08FFFFFF)
    val GlassLine = Color(0x1A6EF2C8)
    val Inner = Color(0x0BFFFFFF)
    val InnerLine = Color(0x126EF2C8)

    val cardShape = RoundedCornerShape(20.dp)
    val innerShape = RoundedCornerShape(14.dp)
    val microShape = RoundedCornerShape(10.dp)
}

val LocalSxDark = staticCompositionLocalOf { true }

/** 统一玻璃卡：渐变填充 + 1px 描边，深色主题下全站一致 */
@Composable
fun SxGlassCard(
    modifier: Modifier = Modifier,
    padding: Dp = 15.dp,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(
        modifier
            .fillMaxWidth()
            .clip(SxUi.cardShape)
            .background(
                Brush.verticalGradient(listOf(SxUi.GlassTop, SxUi.GlassBottom))
            )
            .border(1.dp, SxUi.GlassLine, SxUi.cardShape)
            .padding(padding),
        content = content
    )
}

/** 卡片内的次级块（设置行、状态条）：比卡片再深一档 */
@Composable
fun SxInset(
    modifier: Modifier = Modifier,
    shape: RoundedCornerShape = SxUi.innerShape,
    onClick: (() -> Unit)? = null,
    content: @Composable RowScope.() -> Unit
) {
    Row(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(SxUi.Inner)
            .border(1.dp, SxUi.InnerLine, shape)
            .then(if (onClick != null) Modifier.clickable { onClick() } else Modifier)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = content
    )
}

/**
 * 列表页骨架：纯黑底 + 顶部一层极淡青蓝光，背景固定不随内容滚动，
 * 内容区自己滚动 —— 与车况页「背景和车图一起走」形成一致的层次感又不打架。
 */
@Composable
fun SxPage(
    title: String,
    subtitle: String = "",
    trailing: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    Box(
        Modifier
            .fillMaxSize()
            .background(SxUi.Page)
            .drawBehind {
                val w = size.width
                val h = size.height
                drawRect(
                    Brush.radialGradient(
                        colors = listOf(Color(0x106EF2C8), Color(0x00000000)),
                        center = Offset(w / 2f, -h * 0.04f),
                        radius = w * 1.15f
                    ),
                    size = Size(w, h * 0.72f)
                )
            }
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
        ) {
            Spacer(Modifier.height(14.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        title, fontSize = 27.sp, fontWeight = FontWeight.Bold,
                        letterSpacing = (-0.6).sp, color = SxUi.Ink
                    )
                    if (subtitle.isNotEmpty()) {
                        Spacer(Modifier.height(6.dp))
                        Text(subtitle, fontSize = 11.sp, color = SxUi.InkDim)
                    }
                }
                trailing?.invoke()
            }
            Spacer(Modifier.height(16.dp))
            Column(
                Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                content()
            }
            Spacer(Modifier.height(26.dp))
        }
    }
}

/**
 * 固定首屏骨架：标题与分段控件常驻，内容区自己滚动（调用方给内容加 weight(1f)）。
 * 服务页这种「上面一条分段、下面一块长列表」的页面用它，避免外层滚动与列表滚动互相打架。
 */
@Composable
fun SxPageFixed(
    title: String,
    subtitle: String = "",
    trailing: (@Composable () -> Unit)? = null,
    header: (@Composable ColumnScope.() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    Box(
        Modifier
            .fillMaxSize()
            .background(SxUi.Page)
            .drawBehind {
                val w = size.width
                val h = size.height
                drawRect(
                    Brush.radialGradient(
                        colors = listOf(Color(0x106EF2C8), Color(0x00000000)),
                        center = Offset(w / 2f, -h * 0.04f),
                        radius = w * 1.15f
                    ),
                    size = Size(w, h * 0.72f)
                )
            }
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .padding(horizontal = 20.dp)
        ) {
            Spacer(Modifier.height(14.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        title, fontSize = 27.sp, fontWeight = FontWeight.Bold,
                        letterSpacing = (-0.6).sp, color = SxUi.Ink
                    )
                    if (subtitle.isNotEmpty()) {
                        Spacer(Modifier.height(6.dp))
                        Text(subtitle, fontSize = 11.sp, color = SxUi.InkDim)
                    }
                }
                trailing?.invoke()
            }
            Spacer(Modifier.height(14.dp))
            header?.invoke(this)
            if (header != null) Spacer(Modifier.height(12.dp))
            content()
        }
    }
}

/** 状态小圆点 + 文案（标题下的副标题用） */@Composable
fun SxDotLine(text: String, color: Color = SxUi.Accent) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(5.dp).clip(CircleShape).background(color))
        Spacer(Modifier.size(7.dp))
        Text(text, fontSize = 11.sp, color = SxUi.InkDim)
    }
}

/** 通道胶囊：远程 / 近场 */
@Composable
fun SxPill(text: String, active: Boolean = true, onClick: (() -> Unit)? = null) {
    Row(
        Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(if (active) SxUi.AccentDim else Color(0x0FFFFFFF))
            .border(
                1.dp,
                if (active) Color(0x4D6EF2C8) else SxUi.GlassLine,
                RoundedCornerShape(999.dp)
            )
            .then(if (onClick != null) Modifier.clickable { onClick() } else Modifier)
            .padding(horizontal = 11.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier.size(5.dp).clip(CircleShape)
                .background(if (active) SxUi.Accent else SxUi.InkDim)
        )
        Spacer(Modifier.size(6.dp))
        Text(
            text, fontSize = 11.sp, fontWeight = FontWeight.SemiBold,
            color = if (active) SxUi.Accent else SxUi.InkDim
        )
    }
}

/** 等宽玻璃分段控件（服务页 / 我的页共用） */
@Composable
fun SxSeg(items: List<String>, index: Int, modifier: Modifier = Modifier, onPick: (Int) -> Unit) {
    Row(
        modifier
            .fillMaxWidth()
            .clip(SxUi.innerShape)
            .background(Color(0x0BFFFFFF))
            .border(1.dp, SxUi.GlassLine, SxUi.innerShape)
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        items.forEachIndexed { i, s ->
            val on = i == index
            Box(
                Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(11.dp))
                    .background(if (on) SxUi.AccentDim else Color.Transparent)
                    .clickable { onPick(i) }
                    .padding(vertical = 8.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    s, fontSize = 12.sp,
                    fontWeight = if (on) FontWeight.SemiBold else FontWeight.Medium,
                    color = if (on) SxUi.Accent else SxUi.InkDim
                )
            }
        }
    }
}

/** 图标按钮格栅单元：图标在上、文案在下，按下时青绿描边 */
@Composable
fun SxGlyphCell(
    cmd: String,
    label: String,
    modifier: Modifier = Modifier,
    busy: Boolean = false,
    warn: Boolean = false,
    enabled: Boolean = true,
    dragging: Boolean = false,
    onClick: () -> Unit
) {
    Box(
        modifier
            .clip(SxUi.innerShape)
            .background(
                when {
                    busy -> SxUi.AccentDim
                    dragging -> Color(0x266EF2C8)
                    else -> Color(0x0AFFFFFF)
                }
            )
            .border(
                1.dp,
                when {
                    busy -> Color(0x7A6EF2C8)
                    dragging -> SxUi.Accent
                    else -> SxUi.InnerLine
                },
                SxUi.innerShape
            )
            .clickable(enabled = enabled && !busy) { onClick() }
            .padding(vertical = 12.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            SxGlyph(
                cmd,
                tint = when {
                    busy || dragging -> SxUi.Accent
                    enabled -> SxUi.Ink
                    else -> SxUi.InkFaint
                },
                modifier = Modifier.size(21.dp)
            )
            Spacer(Modifier.height(7.dp))
            Text(
                if (busy) "下发中…" else label,
                fontSize = 11.5.sp,
                color = when {
                    busy || dragging -> SxUi.Accent
                    enabled -> SxUi.Ink
                    else -> SxUi.InkFaint
                }
            )
        }
        if (warn && !busy && enabled) {
            Box(
                Modifier.align(Alignment.TopEnd).padding(top = 8.dp, end = 9.dp)
                    .size(4.dp).clip(CircleShape).background(Color(0x80F0C070))
            )
        }
    }
}

/** 指令图标：按指令语义画一套线性符号，不引第三方图标库 */
@Composable
fun SxGlyph(cmd: String, tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val sw = w * 0.075f
        val stroke = Stroke(width = sw, cap = StrokeCap.Round)
        fun arc(cx: Float, cy: Float, r: Float, a0: Float, sweep: Float) {
            drawArc(
                color = tint, startAngle = a0, sweepAngle = sweep,
                useCenter = false,
                topLeft = Offset(cx - r, cy - r), size = Size(r * 2, r * 2),
                style = stroke
            )
        }
        when (glyphOf(cmd)) {
            Glyph.Lock -> {
                drawRoundRect(
                    tint, topLeft = Offset(w * 0.22f, h * 0.42f),
                    size = Size(w * 0.56f, h * 0.42f), cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * 0.1f),
                    style = stroke
                )
                arc(w * 0.5f, h * 0.42f, w * 0.2f, 180f, 180f)
                drawLine(tint, Offset(w * 0.3f, h * 0.42f), Offset(w * 0.3f, h * 0.34f), sw)
                drawLine(tint, Offset(w * 0.7f, h * 0.42f), Offset(w * 0.7f, h * 0.34f), sw)
            }
            Glyph.Unlock -> {
                drawRoundRect(
                    tint, topLeft = Offset(w * 0.22f, h * 0.42f),
                    size = Size(w * 0.56f, h * 0.42f), cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * 0.1f),
                    style = stroke
                )
                arc(w * 0.55f, h * 0.42f, w * 0.2f, 180f, 140f)
            }
            Glyph.WindowUp -> {
                drawRoundRect(
                    tint, topLeft = Offset(w * 0.14f, h * 0.14f),
                    size = Size(w * 0.72f, h * 0.72f),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * 0.12f), style = stroke
                )
                drawLine(tint, Offset(w * 0.5f, h * 0.66f), Offset(w * 0.5f, h * 0.3f), sw)
                drawLine(tint, Offset(w * 0.34f, h * 0.45f), Offset(w * 0.5f, h * 0.28f), sw)
                drawLine(tint, Offset(w * 0.66f, h * 0.45f), Offset(w * 0.5f, h * 0.28f), sw)
            }
            Glyph.WindowDown -> {
                drawRoundRect(
                    tint, topLeft = Offset(w * 0.14f, h * 0.14f),
                    size = Size(w * 0.72f, h * 0.72f),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * 0.12f), style = stroke
                )
                drawLine(tint, Offset(w * 0.5f, h * 0.3f), Offset(w * 0.5f, h * 0.66f), sw)
                drawLine(tint, Offset(w * 0.34f, h * 0.55f), Offset(w * 0.5f, h * 0.72f), sw)
                drawLine(tint, Offset(w * 0.66f, h * 0.55f), Offset(w * 0.5f, h * 0.72f), sw)
            }
            Glyph.Light -> {
                val p = Path().apply {
                    moveTo(w * 0.36f, h * 0.2f); lineTo(w * 0.62f, h * 0.2f)
                    lineTo(w * 0.7f, h * 0.36f); lineTo(w * 0.7f, h * 0.66f)
                    lineTo(w * 0.36f, h * 0.8f); close()
                }
                drawPath(p, tint, style = stroke)
                drawLine(tint, Offset(w * 0.22f, h * 0.42f), Offset(w * 0.3f, h * 0.5f), sw)
                drawLine(tint, Offset(w * 0.22f, h * 0.58f), Offset(w * 0.3f, h * 0.5f), sw)
            }
            Glyph.Horn -> {
                val p = Path().apply {
                    moveTo(w * 0.14f, h * 0.4f); lineTo(w * 0.34f, h * 0.4f)
                    lineTo(w * 0.56f, h * 0.24f); lineTo(w * 0.56f, h * 0.76f)
                    lineTo(w * 0.34f, h * 0.6f); lineTo(w * 0.14f, h * 0.6f); close()
                }
                drawPath(p, tint, style = stroke)
                arc(w * 0.72f, h * 0.5f, w * 0.18f, -50f, 100f)
            }
            Glyph.Power -> {
                arc(w * 0.5f, h * 0.56f, w * 0.3f, -60f, 300f)
                drawLine(tint, Offset(w * 0.5f, h * 0.12f), Offset(w * 0.5f, h * 0.44f), sw)
            }
            Glyph.Trunk -> {
                val p = Path().apply {
                    moveTo(w * 0.1f, h * 0.62f); lineTo(w * 0.22f, h * 0.38f)
                    lineTo(w * 0.78f, h * 0.38f); lineTo(w * 0.9f, h * 0.62f)
                    lineTo(w * 0.9f, h * 0.78f); lineTo(w * 0.1f, h * 0.78f); close()
                }
                drawPath(p, tint, style = stroke)
                drawLine(tint, Offset(w * 0.22f, h * 0.62f), Offset(w * 0.3f, h * 0.62f), sw)
            }
            Glyph.Seat -> {
                val p = Path().apply {
                    moveTo(w * 0.34f, h * 0.18f); lineTo(w * 0.34f, h * 0.6f)
                    lineTo(w * 0.74f, h * 0.6f); lineTo(w * 0.74f, h * 0.78f)
                }
                drawPath(p, tint, style = stroke)
                drawLine(tint, Offset(w * 0.34f, h * 0.44f), Offset(w * 0.62f, h * 0.44f), sw)
            }
            Glyph.Wind -> {
                arc(w * 0.5f, h * 0.5f, w * 0.3f, 0f, 360f)
                arc(w * 0.5f, h * 0.5f, w * 0.1f, 0f, 360f)
                drawLine(tint, Offset(w * 0.5f, h * 0.2f), Offset(w * 0.5f, h * 0.9f), sw)
            }
            Glyph.Sunroof -> {
                drawRoundRect(
                    tint, topLeft = Offset(w * 0.14f, h * 0.26f),
                    size = Size(w * 0.72f, h * 0.48f),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * 0.12f), style = stroke
                )
                drawLine(tint, Offset(w * 0.14f, h * 0.52f), Offset(w * 0.86f, h * 0.52f), sw)
            }
        }
    }
}

private enum class Glyph { Lock, Unlock, WindowUp, WindowDown, Light, Horn, Power, Trunk, Seat, Wind, Sunroof }

private fun glyphOf(cmd: String): Glyph = when (cmd) {
    "UnLockDoor" -> Glyph.Unlock
    "LockDoor" -> Glyph.Lock
    "OpenWindow" -> Glyph.WindowDown
    "CloseWindow" -> Glyph.WindowUp
    "OpenTrunk", "CloseTrunk" -> Glyph.Trunk
    "FlashLight", "SmartCarSearch", "lightsShow" -> Glyph.Light
    "Whistle", "RemoteSearchCar" -> Glyph.Horn
    "OpenEngine", "CloseEngine", "carPrepare" -> Glyph.Power
    "OpenDormer", "CloseDormer" -> Glyph.Sunroof
    else -> when {
        cmd.contains("Seat", true) || cmd.contains("Massage", true) || cmd.contains("Heat", true) -> Glyph.Seat
        cmd.contains("Air", true) || cmd.contains("Wind", true) || cmd.contains("Fan", true) -> Glyph.Wind
        cmd.contains("Charge", true) || cmd.contains("Battery", true) -> Glyph.Power
        else -> Glyph.Light
    }
}

/** 键值行：左标题、右值，末尾箭头 */
@Composable
fun SxKeyRow(
    label: String,
    value: String,
    onClick: (() -> Unit)? = null,
    valueColor: Color = SxUi.InkDim,
    labelColor: Color = SxUi.Ink,
    showDivider: Boolean = true
) {
    Column(
        Modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable { onClick() } else Modifier)
    ) {
        if (showDivider) {
            Box(Modifier.fillMaxWidth().height(1.dp).background(Color(0x0DFFFFFF)))
        }
        Row(
            Modifier.fillMaxWidth().padding(vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(label, fontSize = 13.sp, color = labelColor)
            Spacer(Modifier.weight(1f))
            Text(value, fontSize = 12.sp, color = valueColor, maxLines = 1)
            if (onClick != null) {
                Spacer(Modifier.size(6.dp))
                Text("›", fontSize = 14.sp, color = Color(0xFF5B6672))
            }
        }
    }
}
