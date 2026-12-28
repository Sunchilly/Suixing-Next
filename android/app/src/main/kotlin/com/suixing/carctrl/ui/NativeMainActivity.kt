package com.suixing.carctrl.ui

import com.suixing.carctrl.SxLog
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suixing.carctrl.ui.feature.status.StatusPage
import com.suixing.carctrl.ui.feature.control.ControlPage
import com.suixing.carctrl.ui.feature.service.ServicePage
import com.suixing.carctrl.ui.feature.mine.MinePage
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.cos
import kotlin.math.sin

/**
 * 随行 · 原生主界面（Kotlin + Compose；3D 走 C++/NDK 的 sx_gl 内核）
 * 令牌与 docs/设计规范.md 一致；业务能力全部复用 ApiBridge/BleBridge，不另开通道。
 */
data class SxTab(val key: String, val label: String)

private val tabs = listOf(
    SxTab("status", "车况"),
    SxTab("control", "控车"),
    SxTab("service", "服务"),
    SxTab("me", "我的")
)

class NativeMainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 日志级别按设置同步一次；顺手挂上崩溃兜底，闪退至少留得下栈
        com.suixing.carctrl.SxLog.init(this)
        com.suixing.carctrl.CrashGuard.install(this)
        // 近车服务自愈：两个开关任一开着，但服务不在（被系统回收 / 被强制停止 / 重启后没赶上广播），
        // 打开 App 就把它拉回来。否则一旦被杀，不手动拨开关它就永远不会自己恢复。
        try {
            val sp = getSharedPreferences("dk_vkey", MODE_PRIVATE)
            if (sp.getBoolean(com.suixing.carctrl.ble.NearUnlockService.PREF_ENABLED, false) ||
                sp.getBoolean(com.suixing.carctrl.ble.NearUnlockService.PREF_AUTO_LOCK, false)
            ) {
                com.suixing.carctrl.ble.NearUnlockService.start(this)
                // 装了就用：没加白就弹一次系统「允许后台运行」，普通人不用连电脑敲命令
                if (!com.suixing.carctrl.PowerOpt.ignored(this)) {
                    window.decorView.postDelayed({
                        try {
                            com.suixing.carctrl.PowerOpt.askOnce(this, false)
                        } catch (_: Throwable) {
                        }
                    }, 1200L)
                }
            }
        } catch (_: Throwable) {
        }
        // 沉浸式：内容自己画到状态栏/导航栏区域下面，栏本身透明
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        window.navigationBarColor = android.graphics.Color.TRANSPARENT
        setContent { SxTheme(dark = true) { SxApp() } }
    }
}

@Composable
fun SxApp() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val dark = true   // 全局固定深色：车况页是沉浸式暗场，其他页必须同一套明暗层级
    var current by remember { mutableStateOf("status") }
    var ctrlMode by remember { mutableStateOf("cloud") }
    var updInfo by remember { mutableStateOf<SxUpdater.Info?>(null) }
    var showLogin by remember { mutableStateOf(false) }
    var epoch by remember { mutableStateOf(0) }          // 登录态变化后强制刷新页面数据

    LaunchedEffect(Unit) {
        ctrlMode = jstr(CarApi.bleStatus(ctx), "ctrlMode").ifEmpty { "cloud" }
    }

    // 启动即主动申请蓝牙相关权限。缺权限时系统只会静默拒绝扫描/连接，
    // 界面上表现为「附近没搜到车机」，用户完全看不出是权限问题，所以必须在这里主动弹。
    var permBlocked by remember { mutableStateOf(false) }
    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val ok = com.suixing.carctrl.ble.BlePermissions.hasAll(ctx)
        permBlocked = !ok
        SxLog.i("Permissions", "申请结果=" + grants + " 蓝牙权限全授予=" + ok)
    }
    LaunchedEffect(Unit) {
        val miss = sxMissingPerms(ctx)
        if (miss.isNotEmpty()) {
            permBlocked = true
            permLauncher.launch(miss)
        }
    }

    // 启动静默检查更新：六小时内只查一次，命中新版本才弹窗
    LaunchedEffect(Unit) {
        if (!SxUpdater.LINK_READY) return@LaunchedEffect
        if (System.currentTimeMillis() - SxUpdater.lastCheckAt(ctx) < 6L * 3600_000L) return@LaunchedEffect
        val r = withContext(Dispatchers.IO) { SxUpdater.check(ctx) }
        if (r.ok) {
            SxUpdater.markChecked(ctx, r.info?.versionCode ?: 0)
            val info = r.info
            if (info != null && SxUpdater.isNewer(ctx, info)) updInfo = info
        }
    }

    // 状态栏 / 手势条上的图标颜色跟着主题走（浅色底用深色图标），不跟主题就会白字压白底看不清
    SideEffect {
        val act = ctx as? android.app.Activity ?: return@SideEffect
        val c = WindowInsetsControllerCompat(act.window, act.window.decorView)
        c.isAppearanceLightStatusBars = !dark
        c.isAppearanceLightNavigationBars = !dark
    }

    fun switchMode(m: String) {
        ctrlMode = m
        scope.launch { CarApi.setCtrlMode(ctx, m) }
        toast(ctx, if (m == "ble") "已切到蓝牙通道" else "已切到云端通道")
    }

    // 登录页：全屏覆盖，登录成功回到主界面并让各页重新取数
    if (showLogin) {
        LoginPage(
            onClose = { showLogin = false },
            onLoggedIn = {
                showLogin = false
                epoch += 1
                toast(ctx, "已登录")
                // 登录成功瞬间强制获取一次车辆信息（carId/VIN/funCode 落盘），
                // 新令牌在云端偶有短暂同步窗口，按短退避补拉；拿到 carId 后唤醒车况并重建页面刷新。
                scope.launch(Dispatchers.IO) {
                    var gotCar = false
                    for (i in 0 until 6) {
                        runCatching { CarApi.cars(ctx) }
                        gotCar = runCatching { CarApi.call(ctx, "state").optString("carId") }
                            .getOrDefault("").isNotEmpty()
                        if (gotCar) break
                        delay(400L * (i + 1))
                    }
                    if (gotCar) runCatching { CarApi.status(ctx, true) }
                    SxLog.i("ApiBridge", "登录后强制同步车辆信息 gotCar=$gotCar")
                    withContext(Dispatchers.Main) { epoch += 1 }
                }
            }
        )
        return
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        // 内容区自己负责状态栏内边距，这样每页的整幅背景能一直画到状态栏后面，不在顶部留一条断色
        contentWindowInsets = WindowInsets(0),
        topBar = {
            // 四个 tab 都是「大标题写进页面内」的沉浸式布局，不再套统一顶栏
        },
        bottomBar = {
            SxBottomBar(current) { current = it }
        }
    ) { pad ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(pad)
                // 背景铺满屏幕两侧，横向内边距交给各页自己控制
                .padding(horizontal = 0.dp)
        ) {
            Box(Modifier.fillMaxSize()) {
                androidx.compose.runtime.key(epoch) {
                    when (current) {
                        "status" -> StatusPage(onOpenLogin = { showLogin = true })
                        "control" -> ControlPage(ctrlMode,
                            onSwitchMode = { switchMode(if (ctrlMode == "ble") "cloud" else "ble") },
                            onOpenLogin = { showLogin = true })
                        "service" -> ServicePage()
                        else -> MinePage(onOpenLogin = { showLogin = true })
                    }
                }
            }
        }
    }

    updInfo?.let { info ->
        SxUpdateDialog(
            info = info,
            currentCode = SxUpdater.currentCode(ctx),
            onDismiss = { updInfo = null }
        )
    }

    // 权限没给全就一直说明白，给两个出口：再申请一次 / 直接跳系统设置
    if (permBlocked) {
        AlertDialog(
            onDismissRequest = { },
            title = { Text("需要蓝牙权限", fontSize = 16.sp, fontWeight = FontWeight.SemiBold) },
            text = {
                Column {
                    Text(
                        "随行靠蓝牙直接连车：按已填的车机地址直连认证、判断靠近与离开、下发开锁上锁与升降窗指令，全部依赖「附近设备」权限。",
                        fontSize = 12.5.sp, color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(Modifier.height(9.dp))
                    Text(
                        "请在系统弹窗里选择「允许」。如果点下面按钮后没有任何弹窗，说明之前被永久拒绝，只能到系统设置里把「附近设备」打开，再回到随行。",
                        fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val miss = sxMissingPerms(ctx)
                    if (miss.isEmpty()) permBlocked = false else permLauncher.launch(miss)
                }) { Text("申请权限") }
            },
            dismissButton = {
                TextButton(onClick = { sxOpenAppSettings(ctx) }) { Text("打开系统设置") }
            }
        )
    }
}

/** 当前缺失、且值得主动申请的权限：附近设备（扫描/连接）、定位（部分机型扫描仍要）、通知（前台服务可见） */
private fun sxMissingPerms(ctx: android.content.Context): Array<String> {
    val out = mutableListOf<String>()
    fun deny(p: String) = ctx.checkSelfPermission(p) != android.content.pm.PackageManager.PERMISSION_GRANTED
    if (android.os.Build.VERSION.SDK_INT >= 31) {
        if (deny(android.Manifest.permission.BLUETOOTH_SCAN)) out += android.Manifest.permission.BLUETOOTH_SCAN
        if (deny(android.Manifest.permission.BLUETOOTH_CONNECT)) out += android.Manifest.permission.BLUETOOTH_CONNECT
        // 车机广播带 iBeacon 段，没有定位权限时系统不把这些扫描结果交出来
        if (deny(android.Manifest.permission.ACCESS_FINE_LOCATION)) out += android.Manifest.permission.ACCESS_FINE_LOCATION
    } else if (deny(android.Manifest.permission.ACCESS_FINE_LOCATION)) {
        out += android.Manifest.permission.ACCESS_FINE_LOCATION
    }
    if (android.os.Build.VERSION.SDK_INT >= 33
        && deny("android.permission.POST_NOTIFICATIONS")) {
        out += "android.permission.POST_NOTIFICATIONS"
    }
    return out.toTypedArray()
}

/** 跳到本应用的系统设置页（权限被永久拒绝时唯一的手动出口） */
private fun sxOpenAppSettings(ctx: android.content.Context) {
    try {
        ctx.startActivity(
            android.content.Intent(
                android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                android.net.Uri.parse("package:" + ctx.packageName)
            ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    } catch (_: Throwable) {
    }
}

/** 顶部栏：大标题左对齐，右侧留给页面自己的快捷操作（控车页用来切通道） */
@Composable
private fun SxTopBar(title: String, trailing: (@Composable () -> Unit)? = null) {
    Row(
        Modifier.fillMaxWidth().statusBarsPadding().padding(start = 20.dp, end = 16.dp, top = 10.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                title, fontSize = 23.sp, fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
        Box(Modifier.height(32.dp), contentAlignment = Alignment.CenterEnd) {
            trailing?.invoke()
        }
    }
}

/** 底部导航：自绘线性图标 + 文字；深色玻璃底 + 顶部 1px 描边，跟车况页同一套暗场语言 */
@Composable
private fun SxBottomBar(current: String, onPick: (String) -> Unit) {
    Row(
        Modifier.fillMaxWidth()
            .background(Color(0xF2070A10))
            .drawBehind {
                drawLine(Color(0x14FFFFFF), Offset(0f, 0f), Offset(size.width, 0f), 1f)
            }
            .navigationBarsPadding()
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        tabs.forEach { tab ->
            val on = current == tab.key
            val col = if (on) Color(0xFFF3F6FA) else Color(0xFF79828F)
            Column(
                Modifier.weight(1f)
                    .clip(RoundedCornerShape(SxTokens.radiusInner))
                    .clickable { onPick(tab.key) }
                    .padding(vertical = 7.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Canvas(Modifier.size(21.dp)) { sxIcon(tab.key, col) }
                Spacer(Modifier.height(4.dp))
                Text(
                    tab.label, fontSize = 10.sp,
                    fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                    color = col
                )
            }
        }
    }
}

/** 四个页签的线性图标（车 / 方向盘 / 服务方格 / 人），统一 1.7dp 描边、圆角端点 */
private fun DrawScope.sxIcon(key: String, color: Color) {
    val w = size.width
    val h = size.height
    val cx = w / 2f
    val cy = h / 2f
    val sw = h * 0.085f
    val st = Stroke(width = sw, cap = androidx.compose.ui.graphics.StrokeCap.Round, join = androidx.compose.ui.graphics.StrokeJoin.Round)
    when (key) {
        "status" -> {
            val p = Path().apply {
                moveTo(w * 0.10f, cy + h * 0.06f)
                lineTo(w * 0.24f, cy - h * 0.16f)
                lineTo(w * 0.76f, cy - h * 0.16f)
                lineTo(w * 0.90f, cy + h * 0.06f)
                lineTo(w * 0.90f, cy + h * 0.20f)
                lineTo(w * 0.10f, cy + h * 0.20f)
                close()
            }
            drawPath(p, color, style = st)
            drawCircle(color, h * 0.085f, Offset(w * 0.29f, cy + h * 0.22f))
            drawCircle(color, h * 0.085f, Offset(w * 0.71f, cy + h * 0.22f))
        }
        "control" -> {
            drawCircle(color, h * 0.34f, Offset(cx, cy), style = st)
            drawCircle(color, h * 0.09f, Offset(cx, cy), style = st)
            drawLine(color, Offset(cx, cy - h * 0.09f), Offset(cx, cy - h * 0.34f), sw, androidx.compose.ui.graphics.StrokeCap.Round)
            drawLine(color, Offset(cx - w * 0.08f, cy + h * 0.06f), Offset(cx - w * 0.28f, cy + h * 0.25f), sw, androidx.compose.ui.graphics.StrokeCap.Round)
            drawLine(color, Offset(cx + w * 0.08f, cy + h * 0.06f), Offset(cx + w * 0.28f, cy + h * 0.25f), sw, androidx.compose.ui.graphics.StrokeCap.Round)
        }
        "service" -> {
            // 2×2 圆角方格：轨迹 / 维保 / 拍照 / 相册四个子功能合一
            val gap = w * 0.10f
            val bw = (w * 0.78f - gap) / 2f
            val bh = (h * 0.72f - gap) / 2f
            val corner = androidx.compose.ui.geometry.CornerRadius(h * 0.09f)
            val sz = androidx.compose.ui.geometry.Size(bw, bh)
            for (row in 0..1) {
                for (col in 0..1) {
                    drawRoundRect(
                        color,
                        topLeft = Offset(w * 0.11f + col * (bw + gap), h * 0.14f + row * (bh + gap)),
                        size = sz, cornerRadius = corner, style = st
                    )
                }
            }
        }
        else -> {
            drawCircle(color, h * 0.145f, Offset(cx, cy - h * 0.13f), style = st)
            val p = Path().apply {
                moveTo(w * 0.24f, cy + h * 0.32f)
                cubicTo(w * 0.27f, cy + h * 0.02f, w * 0.73f, cy + h * 0.02f, w * 0.76f, cy + h * 0.32f)
            }
            drawPath(p, color, style = st)
        }
    }
}

/** 控车通道胶囊：点一下在云端 / 蓝牙之间切（现挂在控车卡片头右侧） */
@Composable
internal fun ChannelPill(mode: String, onToggle: () -> Unit) {
    val ble = mode == "ble"
    Row(
        Modifier
            .clip(CircleShape)
            .background(
                if (ble) SxTokens.bleAccentSoft else MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
            )
            .clickable { onToggle() }
            .padding(horizontal = 9.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier.size(5.dp).clip(CircleShape)
                .background(if (ble) SxTokens.bleAccent else SxTokens.brand)
        )
        Spacer(Modifier.size(5.dp))
        Text(
            if (ble) "蓝牙" else "云端",
            fontSize = 10.sp, fontWeight = FontWeight.Medium,
            color = if (ble) SxTokens.bleAccent else SxTokens.brand
        )
        Text(" ⇄", fontSize = 9.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
