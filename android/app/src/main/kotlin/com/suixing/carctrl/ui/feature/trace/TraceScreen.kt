package com.suixing.carctrl.ui.feature.trace

import com.suixing.carctrl.ui.*
import com.suixing.carctrl.ui.feature.status.*
import com.suixing.carctrl.ui.feature.control.*
import com.suixing.carctrl.ui.feature.photo.*
import com.suixing.carctrl.ui.feature.maint.*
import com.suixing.carctrl.ui.feature.mine.*

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.time.LocalDate
import java.util.Locale

@Composable
internal fun TraceContent() {
    val ctx = LocalContext.current
    val vm = remember {
        androidx.lifecycle.ViewModelProvider(ctx as androidx.activity.ComponentActivity)
            .get(TraceViewModel::class.java)
    }
    val ui by vm.state.collectAsState()
    LaunchedEffect(Unit) { vm.start(ctx) }

    val trips = ui.all
    val today = LocalDate.now()
    var selectionStart by remember { mutableStateOf<LocalDate?>(null) }
    var selectionEnd by remember { mutableStateOf<LocalDate?>(null) }
    val rangeStart = selectionStart?.let { start ->
        selectionEnd?.let { end -> minOf(start, end) } ?: start
    }
    val rangeEnd = selectionStart?.let { start ->
        selectionEnd?.let { end -> maxOf(start, end) } ?: start
    }
    val carModel = remember(ctx) { CarModels.selected(ctx) }
    val showElectric = carModel.power != "fuel"
    val week = remember(trips) { lastSevenDays(trips, today) }
    val weekDates = remember(week) { week.map { it.first }.toSet() }

    val selectedTrips = remember(trips, rangeStart, rangeEnd, weekDates) {
        trips.filter { trip ->
            val date = tripDate(trip) ?: return@filter false
            if (rangeStart == null || rangeEnd == null) {
                date in weekDates
            } else {
                !date.isBefore(rangeStart) && !date.isAfter(rangeEnd)
            }
        }
    }
    val effectiveKm = selectedTrips.sumOf { jnum(it, "km", "mileage", "distance") ?: 0.0 }
    val effectiveOil = selectedTrips.sumOf { jnum(it, "oil", "fuelCost", "oilCost") ?: 0.0 }
    val fuelPer100 = if (effectiveKm > 0.5 && effectiveOil > 0.0) {
        effectiveOil / effectiveKm * 100.0
    } else {
        ui.snapshot?.avgFuel
    }
    val latestTrip = remember(trips) {
        // 接口顺序不保证始终最新；时间字符串为 yyyy-MM-dd HH:mm:ss，可直接按字典序比较。
        trips.maxByOrNull { trip ->
            jstr(trip, "endTime").ifEmpty { jstr(trip, "startTime") }
        }
    }
    val vehicleLocation = remember(ui.snapshot, latestTrip) {
        resolveVehicleLocation(ui.snapshot, latestTrip)
            ?: VehicleLocation(
                address = "暂无车辆位置",
                timeText = "登录并同步车况后获取",
                coords = null,
                hasData = false
            )
    }
    var showNavigationPicker by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize()) {
        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            DrivingOverviewCard(
                title = if (rangeStart != null && rangeEnd != null) {
                    rangeTitle(rangeStart, rangeEnd)
                } else {
                    "近 7 天行驶"
                },
                totalKm = effectiveKm,
                week = week,
                rangeStart = rangeStart,
                rangeEnd = rangeEnd,
                showElectric = showElectric,
                avgFuel = fuelPer100,
                avgElectric = ui.snapshot?.avgElec,
                onSelectDate = { date ->
                    if (rangeStart == date && rangeEnd == date) {
                        selectionStart = null
                        selectionEnd = null
                    } else {
                        selectionStart = date
                        selectionEnd = date
                    }
                },
                onDragSelect = { date, isStart ->
                    if (isStart) {
                        selectionStart = date
                        selectionEnd = date
                    } else {
                        selectionEnd = date
                    }
                },
                onClearSelection = {
                    selectionStart = null
                    selectionEnd = null
                }
            )

            VehicleLocationCard(vehicleLocation) {
                if (vehicleLocation.hasData) {
                    showNavigationPicker = true
                } else {
                    vm.reload(ctx)
                }
            }

            RecentTripsCard(
                trips = selectedTrips,
                countLabel = "${selectedTrips.size} 条 · ${
                    if (rangeStart != null && rangeEnd != null) {
                        rangeShortLabel(rangeStart, rangeEnd)
                    } else {
                        rangeShortLabel(week.first().first, week.last().first)
                    }
                }",
                loading = ui.loading,
                error = ui.err
            )

            Spacer(Modifier.height(4.dp))
        }
    }

    if (showNavigationPicker) {
        NavigationPickerDialog(
            location = vehicleLocation,
            onDismiss = { showNavigationPicker = false }
        )
    }
}

@Composable
private fun DrivingOverviewCard(
    title: String,
    totalKm: Double,
    week: List<Pair<LocalDate, Double>>,
    rangeStart: LocalDate?,
    rangeEnd: LocalDate?,
    showElectric: Boolean,
    avgFuel: Double?,
    avgElectric: Double?,
    onSelectDate: (LocalDate) -> Unit,
    onDragSelect: (LocalDate, Boolean) -> Unit,
    onClearSelection: () -> Unit
) {
    SxGlassCard {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                title,
                fontSize = 10.5.sp,
                letterSpacing = 1.7.sp,
                color = SxUi.InkDim
            )
            if (rangeStart != null && rangeEnd != null) {
                Text(
                    "清除选择",
                    fontSize = 10.5.sp,
                    color = SxUi.Accent,
                    modifier = Modifier.clickable(onClick = onClearSelection)
                )
            } else {
                Text(
                    "拖动柱图选日期",
                    fontSize = 10.5.sp,
                    color = SxUi.InkFaint
                )
            }
        }

        Spacer(Modifier.height(14.dp))
        Row(verticalAlignment = Alignment.Bottom) {
            Text(
                formatKm(totalKm),
                fontSize = 42.sp,
                fontWeight = FontWeight.Bold,
                color = SxUi.Ink
            )
            Spacer(Modifier.width(6.dp))
            Text(
                "km",
                fontSize = 12.sp,
                color = SxUi.InkDim,
                modifier = Modifier.padding(bottom = 7.dp)
            )
        }

        Spacer(Modifier.height(16.dp))
        WeekMileageChart(week, rangeStart, rangeEnd, onSelectDate, onDragSelect)
        Spacer(Modifier.height(18.dp))

        Row(Modifier.fillMaxWidth()) {
            OverviewMetric(
                label = "平均油耗",
                value = avgFuel?.let { "${formatOneDecimal(it)} L/100km" } ?: "--",
                modifier = Modifier.weight(1f)
            )
            if (showElectric) {
                Spacer(Modifier.width(24.dp))
                OverviewMetric(
                    label = "平均电耗",
                    value = avgElectric?.let { "${formatOneDecimal(it)} kWh/100km" } ?: "--",
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
private fun OverviewMetric(label: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(label, fontSize = 10.5.sp, color = SxUi.InkDim)
        Spacer(Modifier.height(5.dp))
        Text(
            value,
            fontSize = 18.sp,
            fontWeight = FontWeight.SemiBold,
            color = SxUi.Ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun WeekMileageChart(
    data: List<Pair<LocalDate, Double>>,
    rangeStart: LocalDate?,
    rangeEnd: LocalDate?,
    onSelectDate: (LocalDate) -> Unit,
    onDragSelect: (LocalDate, Boolean) -> Unit
) {
    val maxValue = data.maxOfOrNull { it.second }?.takeIf { it > 0.0 } ?: 1.0
    val today = LocalDate.now()
    val spacing = 8.dp
    Row(
        Modifier
            .fillMaxWidth()
            .height(104.dp)
            .pointerInput(data) {
                val spacingPx = spacing.toPx()
                fun dateAt(x: Float): LocalDate? {
                    if (size.width <= 0 || data.isEmpty()) return null
                    val columnWidth = (size.width - spacingPx * (data.size - 1)) / data.size
                    val index = ((x + spacingPx / 2f) / (columnWidth + spacingPx))
                        .toInt()
                        .coerceIn(0, data.lastIndex)
                    return data[index].first
                }
                detectHorizontalDragGestures(
                    onDragStart = { offset ->
                        dateAt(offset.x)?.let { onDragSelect(it, true) }
                    },
                    onDragEnd = {},
                    onDragCancel = {},
                    onHorizontalDrag = { change, _ ->
                        dateAt(change.position.x)?.let { onDragSelect(it, false) }
                    }
                )
            },
        horizontalArrangement = Arrangement.spacedBy(spacing),
        verticalAlignment = Alignment.Bottom
    ) {
        data.forEach { (date, km) ->
            val selected = rangeStart != null && rangeEnd != null &&
                !date.isBefore(rangeStart) && !date.isAfter(rangeEnd)
            val highest = km >= maxValue * 0.55
            val barHeight = if (km <= 0.0) {
                7.dp
            } else {
                18.dp + 58.dp * (km / maxValue).toFloat().coerceIn(0f, 1f)
            }
            Column(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(8.dp))
                    .clickable { onSelectDate(date) },
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Bottom
            ) {
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentAlignment = Alignment.BottomCenter
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth(0.72f)
                            .height(barHeight)
                            .clip(RoundedCornerShape(SxTokens.radiusMicro))
                            .background(
                                when {
                                    selected -> SxUi.Accent
                                    highest -> SxUi.InkFaint.copy(alpha = 0.42f)
                                    else -> SxUi.InkFaint.copy(alpha = 0.26f)
                                }
                            )
                    )
                }
                Spacer(Modifier.height(5.dp))
                Text(
                    chartDateLabel(date, today),
                    fontSize = 8.5.sp,
                    maxLines = 1,
                    color = if (selected) SxUi.Accent else SxUi.InkFaint.copy(alpha = 0.72f)
                )
            }
        }
    }
}

private fun chartDateLabel(date: LocalDate, today: LocalDate): String = when (date) {
    today -> "今天"
    today.minusDays(1) -> "昨天"
    else -> "${date.monthValue}/${date.dayOfMonth}"
}

@Composable
private fun RecentTripsCard(
    trips: List<JSONObject>,
    countLabel: String,
    loading: Boolean,
    error: String
) {
    SxGlassCard {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "最近行程",
                fontSize = 10.5.sp,
                letterSpacing = 1.7.sp,
                color = SxUi.InkDim
            )
            Text(countLabel, fontSize = 10.5.sp, color = SxUi.InkFaint)
        }
        Spacer(Modifier.height(8.dp))

        when {
            trips.isNotEmpty() -> {
                trips.take(3).forEachIndexed { index, trip ->
                    if (index > 0) {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .height(1.dp)
                                .background(SxUi.GlassLine.copy(alpha = 0.45f))
                        )
                    }
                    RecentTripRow(trip)
                }
            }
            loading -> Text(
                "行程记录同步中，请稍候",
                fontSize = 12.sp,
                color = SxUi.InkDim,
                modifier = Modifier.padding(vertical = 14.dp)
            )
            error.isNotEmpty() -> Text(
                error,
                fontSize = 12.sp,
                color = SxUi.InkDim,
                modifier = Modifier.padding(vertical = 14.dp)
            )
            else -> Text(
                "该分类暂无行程记录",
                fontSize = 12.sp,
                color = SxUi.InkFaint,
                modifier = Modifier.padding(vertical = 14.dp)
            )
        }
    }
}

@Composable
private fun RecentTripRow(trip: JSONObject) {
    val start = jstr(trip, "startAddr").ifEmpty { "起点" }
    val end = jstr(trip, "endAddr").ifEmpty { "终点" }
    val km = jnum(trip, "km", "mileage", "distance")
    val minutes = jnum(trip, "spend", "duration", "spendTime")?.toInt()
    val meta = buildList {
        add("${formatKm(km)} km")
        if (minutes != null && minutes > 0) add("$minutes 分钟")
    }.joinToString(" · ")

    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            "$start → $end",
            fontSize = 14.sp,
            color = SxUi.Ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .weight(1f)
                .padding(end = 12.dp)
        )
        Text(
            meta,
            fontSize = 12.sp,
            color = SxUi.InkDim,
            maxLines = 1
        )
    }
}

private data class VehicleLocation(
    val address: String,
    val timeText: String,
    val coords: Pair<Double, Double>?,
    val coordSystem: CoordSystem = CoordSystem.GCJ02,
    val hasData: Boolean = true
)

@Composable
private fun VehicleLocationCard(location: VehicleLocation, onClick: () -> Unit) {
    SxGlassCard(
        modifier = Modifier.clickable(onClick = onClick),
        padding = 0.dp
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(178.dp)
        ) {
            ParkingMapCanvas(Modifier.matchParentSize(), active = location.hasData)
            Box(
                Modifier
                    .matchParentSize()
                    .background(
                        Brush.verticalGradient(
                            listOf(
                                Color.Transparent,
                                SxUi.Page.copy(alpha = 0.92f)
                            )
                        )
                    )
            )
            Row(
                Modifier
                    .align(Alignment.BottomStart)
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "车辆最后位置 · ${location.address}",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = SxUi.Ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.height(5.dp))
                    Text(
                        when {
                            !location.hasData -> location.timeText
                            location.coords != null -> "${location.timeText} · 点击导航到车"
                            else -> "${location.timeText} · 点击搜索位置"
                        },
                        fontSize = 10.5.sp,
                        color = SxUi.InkFaint,
                        maxLines = 1
                    )
                }
                Spacer(Modifier.width(12.dp))
                NavigationButton(
                    label = if (location.hasData) "导航" else "刷新",
                    onClick = onClick
                )
            }
        }
    }
}

@Composable
private fun NavigationPickerDialog(
    location: VehicleLocation,
    onDismiss: () -> Unit
) {
    val ctx = LocalContext.current
    val options = remember(location) { buildNavigationOptions(ctx, location) }

    Dialog(onDismissRequest = onDismiss) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .clip(RoundedCornerShape(22.dp))
                .background(
                    Brush.verticalGradient(
                        listOf(Color(0xFF121C2A), Color(0xFF080F1A))
                    )
                )
                .border(1.dp, Color(0x3D6EF2C8), RoundedCornerShape(22.dp))
                .padding(20.dp)
        ) {
            Text(
                "导航到车辆位置",
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
                color = SxUi.Ink
            )
            Spacer(Modifier.height(8.dp))
            Text(
                location.address,
                fontSize = 12.sp,
                color = SxUi.InkDim,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(12.dp))

            if (options.isEmpty()) {
                Text(
                    "未找到可用地图应用",
                    fontSize = 12.sp,
                    color = SxUi.InkFaint,
                    modifier = Modifier.padding(vertical = 12.dp)
                )
            } else {
                options.forEachIndexed { index, option ->
                    if (index > 0) {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .height(1.dp)
                                .background(SxUi.GlassLine.copy(alpha = 0.45f))
                        )
                    }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable {
                                launchNavigation(ctx, option.intent)
                                onDismiss()
                            }
                            .padding(vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            option.label,
                            fontSize = 14.sp,
                            color = SxUi.Ink,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            "驾车路线",
                            fontSize = 11.sp,
                            color = SxUi.Accent
                        )
                    }
                }
            }

            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                Text(
                    "取消",
                    fontSize = 13.sp,
                    color = SxUi.InkDim,
                    modifier = Modifier
                        .clickable(onClick = onDismiss)
                        .padding(horizontal = 8.dp, vertical = 6.dp)
                )
            }
        }
    }
}

@Composable
private fun ParkingMapCanvas(modifier: Modifier, active: Boolean = true) {
    Canvas(modifier) {
        drawRect(SxUi.Page)
        val markerColor = if (active) SxUi.Accent else SxUi.InkFaint
        val gridColor = SxUi.GlassLine.copy(alpha = 0.22f)
        val step = 42.dp.toPx()

        var x = 0f
        while (x <= size.width) {
            drawLine(gridColor, Offset(x, 0f), Offset(x, size.height), 1f)
            x += step
        }
        var y = 0f
        while (y <= size.height) {
            drawLine(gridColor, Offset(0f, y), Offset(size.width, y), 1f)
            y += step
        }

        val roadColor = SxUi.GlassLine.copy(alpha = 0.34f)
        drawLine(
            roadColor,
            Offset(-20f, size.height * 0.74f),
            Offset(size.width * 0.74f, -20f),
            2f
        )
        drawLine(
            roadColor,
            Offset(size.width * 0.18f, size.height + 20f),
            Offset(size.width + 20f, size.height * 0.20f),
            2f
        )

        val center = Offset(size.width * 0.52f, size.height * 0.40f)
        drawCircle(markerColor.copy(alpha = 0.08f), radius = 36.dp.toPx(), center = center)
        drawCircle(markerColor.copy(alpha = 0.16f), radius = 21.dp.toPx(), center = center)
        drawCircle(markerColor, radius = 6.dp.toPx(), center = center)
    }
}

@Composable
private fun NavigationButton(label: String = "导航", onClick: () -> Unit) {
    Box(
        Modifier
            .clip(CircleShape)
            .background(SxUi.AccentDim)
            .border(1.dp, SxUi.LineAccent, CircleShape)
            .clickable(onClick = onClick)
            .padding(horizontal = 17.dp, vertical = 9.dp)
    ) {
        Text(
            label,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            color = SxUi.Accent
        )
    }
}

private fun rangeTitle(start: LocalDate, end: LocalDate): String {
    if (start == end) return dateTitle(start)
    val days = end.toEpochDay() - start.toEpochDay() + 1
    return "${start.monthValue}月${start.dayOfMonth}日 - ${end.monthValue}月${end.dayOfMonth}日 · ${days}天行驶"
}

private fun rangeShortLabel(start: LocalDate, end: LocalDate): String =
    if (start == end) shortDate(start) else "${shortDate(start)}-${shortDate(end)}"

private fun dateTitle(date: LocalDate): String {
    val weekdays = arrayOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")
    return "${date.monthValue}月${date.dayOfMonth}日 · ${weekdays[date.dayOfWeek.value - 1]}行驶"
}

private fun shortDate(date: LocalDate): String = "${date.monthValue}/${date.dayOfMonth}"

private fun tripDate(trip: JSONObject): LocalDate? = runCatching {
    LocalDate.parse(jstr(trip, "startTime").take(10))
}.getOrNull()

private fun lastSevenDays(
    trips: List<JSONObject>,
    today: LocalDate
): List<Pair<LocalDate, Double>> {
    val byDate = HashMap<String, Double>()
    trips.forEach { trip ->
        val day = jstr(trip, "startTime").take(10)
        if (day.length == 10) {
            val km = jnum(trip, "km", "mileage", "distance") ?: 0.0
            byDate[day] = (byDate[day] ?: 0.0) + km
        }
    }
    return (6 downTo 0).map { offset ->
        val date = today.minusDays(offset.toLong())
        date to (byDate[date.toString()] ?: 0.0)
    }
}

private fun parsePoi(raw: String): Pair<Double, Double>? {
    val parts = raw.split(",", "，")
        .mapNotNull { it.trim().toDoubleOrNull() }
    if (parts.size < 2) return null
    val first = parts[0]
    val second = parts[1]
    val lat = if (kotlin.math.abs(first) <= 90.0 && kotlin.math.abs(second) > 90.0) first else second
    val lng = if (lat == first) second else first
    if (kotlin.math.abs(lat) > 90.0 || kotlin.math.abs(lng) > 180.0) return null
    return lat to lng
}

private data class NavigationOption(
    val label: String,
    val intent: Intent
)

private fun resolveVehicleLocation(
    snapshot: CarSnapshot?,
    trip: JSONObject?
): VehicleLocation? {
    val snapshotCoords = if (snapshot?.lat != null && snapshot.lng != null) {
        snapshot.lat to snapshot.lng
    } else {
        null
    }
    val tripCoords = trip?.let {
        parsePoi(jstr(it, "endPoi").ifEmpty { jstr(it, "startPoi") })
    }
    val coords = snapshotCoords ?: tripCoords
    val coordSystem = if (snapshotCoords != null) {
        snapshot?.coordSystem ?: CoordSystem.GCJ02
    } else {
        CoordSystem.GCJ02
    }
    val address = snapshot?.address?.takeIf { it.isNotBlank() }
        ?: trip?.let {
            jstr(it, "endAddr").ifEmpty { jstr(it, "startAddr") }
        }?.takeIf { it.isNotBlank() }
        ?: ""
    val timeText = snapshot?.updatedAt?.takeIf { it.isNotBlank() }?.let {
        "车辆上报 $it"
    } ?: trip?.let {
        relativeTime(jstr(it, "endTime").ifEmpty { jstr(it, "startTime") })
    }?.takeIf { it.isNotEmpty() } ?: "位置时间未知"

    if (coords == null && address.isBlank()) return null
    return VehicleLocation(
        address = address.ifBlank { "车辆最后位置" },
        timeText = timeText,
        coords = coords,
        coordSystem = coordSystem
    )
}

private fun buildNavigationOptions(
    ctx: Context,
    location: VehicleLocation
): List<NavigationOption> {
    val options = mutableListOf<NavigationOption>()
    val coords = location.coords

    if (coords != null) {
        val source = location.coordSystem
        val gcj = GeoCoords.convert(coords.first, coords.second, source, CoordSystem.GCJ02)
        val bd = GeoCoords.convert(coords.first, coords.second, source, CoordSystem.BD09)
        val wgs = GeoCoords.convert(coords.first, coords.second, source, CoordSystem.WGS84)
        fun coord(value: Double): String = String.format(Locale.US, "%.8f", value)

        fun amapIntent(scheme: String): Intent {
            val uri = Uri.parse(scheme).buildUpon()
                .appendQueryParameter("sourceApplication", "suixing")
                .appendQueryParameter("dlat", coord(gcj.lat))
                .appendQueryParameter("dlon", coord(gcj.lng))
                .appendQueryParameter("dname", location.address)
                .appendQueryParameter("dev", "0")
                .appendQueryParameter("t", "0")
                .build()
            return Intent(Intent.ACTION_VIEW, uri).setPackage("com.autonavi.minimap")
        }

        val amapPrimary = amapIntent("amapuri://route/plan/")
        val amapFallback = amapIntent("androidamap://route")
        val amapIntent = listOf(amapPrimary, amapFallback).firstOrNull { intent ->
            runCatching { ctx.packageManager.resolveActivity(intent, 0) != null }
                .getOrDefault(false)
        } ?: amapPrimary
        options += NavigationOption("高德地图", amapIntent)

        val baiduUri = Uri.parse("baidumap://map/direction").buildUpon()
            .appendQueryParameter(
                "destination",
                "latlng:${coord(bd.lat)},${coord(bd.lng)}|name:${location.address}"
            )
            .appendQueryParameter("coord_type", "bd09ll")
            .appendQueryParameter("mode", "driving")
            .appendQueryParameter("src", "com.suixing.carctrl")
            .build()
        options += NavigationOption(
            "百度地图",
            Intent(Intent.ACTION_VIEW, baiduUri).setPackage("com.baidu.BaiduMap")
        )

        val tencentUri = Uri.parse("qqmap://map/routeplan").buildUpon()
            .appendQueryParameter("type", "drive")
            .appendQueryParameter("to", location.address)
            .appendQueryParameter("tocoord", "${coord(gcj.lat)},${coord(gcj.lng)}")
            .appendQueryParameter("referer", "Suixing")
            .build()
        options += NavigationOption(
            "腾讯地图",
            Intent(Intent.ACTION_VIEW, tencentUri).setPackage("com.tencent.map")
        )

        // 系统 geo Intent 标准坐标为 WGS84；有地址时优先地址检索，避免不同系统地图对 geo 坐标系解释不一致。
        val geoUri = if (location.address.isNotBlank()) {
            Uri.parse("geo:0,0").buildUpon()
                .appendQueryParameter("q", location.address)
                .build()
        } else {
            Uri.parse("geo:${coord(wgs.lat)},${coord(wgs.lng)}").buildUpon()
                .appendQueryParameter("q", "${coord(wgs.lat)},${coord(wgs.lng)}")
                .build()
        }
        options += NavigationOption("系统地图", Intent(Intent.ACTION_VIEW, geoUri))
    } else {
        val geoUri = Uri.parse("geo:0,0").buildUpon()
            .appendQueryParameter("q", location.address)
            .build()
        options += NavigationOption("系统地图", Intent(Intent.ACTION_VIEW, geoUri))
    }

    return options.filter { option ->
        option.intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching {
            ctx.packageManager.resolveActivity(option.intent, 0) != null
        }.getOrDefault(false)
    }
}

private fun launchNavigation(ctx: Context, intent: Intent) {
    runCatching { ctx.startActivity(intent) }
        .onFailure { toast(ctx, "未找到可用地图应用") }
}

private fun relativeTime(raw: String): String {
    if (raw.isBlank()) return ""
    val format = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA)
    val date = runCatching { format.parse(raw) }.getOrNull() ?: return ""
    val minutes = (System.currentTimeMillis() - date.time) / 60000L
    return when {
        minutes < 1 -> "刚刚"
        minutes < 60 -> "${minutes}分钟前"
        minutes < 1440 -> "${minutes / 60}小时前"
        else -> "${minutes / 1440}天前"
    }
}

private fun formatKm(value: Double?): String {
    if (value == null) return "--"
    return if (value >= 100.0) {
        String.format(Locale.US, "%.0f", value)
    } else {
        String.format(Locale.US, "%.1f", value)
    }
}

private fun formatOneDecimal(value: Double): String =
    String.format(Locale.US, "%.1f", value)

/* ============================ 维保 ============================ */

internal fun chkLabel(s: String): String = when (s.lowercase()) {
    "normal" -> "正常"; "risk", "warning" -> "风险"; "fault", "error" -> "故障"; else -> "--"
}

@Composable
internal fun chkColor(s: String): Color = when (s.lowercase()) {
    "fault", "error" -> SxTokens.statusAccent
    "risk", "warning" -> SxTokens.warn
    "normal" -> SxTokens.ok
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}
