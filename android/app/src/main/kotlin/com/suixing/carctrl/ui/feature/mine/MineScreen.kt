package com.suixing.carctrl.ui.feature.mine

import com.suixing.carctrl.ui.*
import com.suixing.carctrl.ui.feature.control.BleStatusBar
import com.suixing.carctrl.ui.feature.control.ControlViewModel

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * 我的：账号 / 车辆 / 能量参数 / 关于。
 * 没有头像体系，账号就是「登录态 + 账号标识 + 一个动作按钮」；
 * 车漆、换色这类本应用不提供的入口一律不摆出来，只留真实能改的项。
 */
@Composable
fun MinePage(onOpenLogin: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val vm = remember {
        androidx.lifecycle.ViewModelProvider(ctx as androidx.activity.ComponentActivity)
            .get(MineViewModel::class.java)
    }
    val controlVm = remember {
        androidx.lifecycle.ViewModelProvider(ctx as androidx.activity.ComponentActivity)
            .get(ControlViewModel::class.java)
    }
    val ui by vm.state.collectAsState()
    val controlUi by controlVm.state.collectAsState()
    val info = ui.info
    val app = ui.app
    var model by remember { mutableStateOf(CarModels.selected(ctx)) }
    var pickingModel by remember { mutableStateOf(false) }
    var macPicker by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        vm.start(ctx)
        vm.ensureUid(ctx)
        controlVm.start(ctx)
    }

    val logged = info?.optBoolean("hasToken", false) == true

    SxPage(
        title = "我的",
        subtitle = if (logged) "账号 · 车辆 · 关于" else "登录后可读取车况、控车与钥匙"
    ) {
        // 账号：无头像，只有登录态与账号标识
        SxGlassCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier.size(6.dp)
                                .clip(androidx.compose.foundation.shape.CircleShape)
                                .background(if (logged) SxUi.Accent else SxUi.InkFaint)
                        )
                        Spacer(Modifier.size(7.dp))
                        Text(
                            if (logged) "已登录" else "未登录",
                            fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                            color = if (logged) SxUi.Ink else SxUi.InkDim
                        )
                    }
                    Spacer(Modifier.height(5.dp))
                    Text(
                        if (logged) {
                            val u = jstr(info, "uid")
                            val ph = jstr(info, "phone")
                            when {
                                ph.isNotEmpty() -> maskPhone(ph)
                                u.isNotEmpty() -> "UID " + u
                                else -> "账号已登录 · 云端未下发标识"
                            }
                        } else "登录后同步车辆与控车钥匙",
                        fontSize = 11.sp, color = SxUi.InkFaint
                    )
                }
                Row(
                    Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(if (logged) Color0FFFFFFF else SxUi.AccentDim)
                        .border(
                            1.dp,
                            if (logged) SxUi.GlassLine else SxUi.LineAccent,
                            RoundedCornerShape(999.dp)
                        )
                        .clickable { onOpenLogin() }
                        .padding(horizontal = 13.dp, vertical = 7.dp)
                ) {
                    Text(
                        if (logged) "重新登录" else "立即登录",
                        fontSize = 11.5.sp, fontWeight = FontWeight.Medium,
                        color = if (logged) SxUi.InkDim else SxUi.Accent
                    )
                }
            }
        }

        // 车辆
        SxGlassCard(padding = 15.dp) {
            Text("车辆", fontSize = 10.5.sp, letterSpacing = 1.7.sp, color = SxUi.InkDim)
            Spacer(Modifier.height(2.dp))
            SxKeyRow("车辆昵称", SxPrefs.carNick(ctx), showDivider = false)
            SxKeyRow("车牌", SxPrefs.plate(ctx).ifEmpty { "云端未下发" })
            SxKeyRow(
                "车辆图片",
                model.name + (if (CarModels.isManual(ctx)) " · 手动" else " · 自动"),
                onClick = { pickingModel = true }
            )
        }

        // 蓝牙数字钥匙
        SxGlassCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("蓝牙数字钥匙", fontSize = 10.5.sp, letterSpacing = 1.7.sp, color = SxUi.InkDim)
                Spacer(Modifier.weight(1f))
                Text(
                    if (controlUi.bleOn) "已开通" else "未开通",
                    fontSize = 10.5.sp,
                    color = if (controlUi.bleOn) SxUi.Accent else SxUi.InkFaint
                )
            }
            Spacer(Modifier.height(11.dp))
            BleStatusBar(onBind = { macPicker = true })
            Spacer(Modifier.height(10.dp))
            SxInset(onClick = { macPicker = true }) {
                Column(Modifier.weight(1f)) {
                    Text("车机蓝牙地址", fontSize = 12.5.sp, color = SxUi.Ink)
                    Spacer(Modifier.height(3.dp))
                    Text(
                        if (controlUi.macBound.isEmpty()) "未绑定 · 点此手填地址"
                        else "已绑定 · 点按可改",
                        fontSize = 10.5.sp, color = SxUi.InkFaint
                    )
                }
                Text(
                    if (controlUi.macBound.isEmpty()) "找车 ›" else "填写 ›",
                    fontSize = 11.5.sp, color = SxUi.InkDim
                )
            }
            Spacer(Modifier.height(8.dp))
            Text(controlUi.bleText, fontSize = 10.5.sp, color = SxUi.InkDim)
            Spacer(Modifier.height(11.dp))
            var provisioning by remember { mutableStateOf(false) }
            SxWideButton(
                if (provisioning) "正在申请钥匙…" else if (controlUi.bleOn) "更新蓝牙钥匙" else "下载蓝牙钥匙",
                enabled = !provisioning
            ) {
                provisioning = true
                scope.launch {
                    toast(ctx, "正在申请车钥匙，请稍候…")
                    val r = CarApi.bleProvision(ctx)
                    provisioning = false
                    val ok = r.optBoolean("ok", false)
                    val needLogin = r.optBoolean("needKcLogin", false)
                    toast(ctx, if (ok) "钥匙已就绪" else "开通失败：" + jstr(r, "msg", "error").ifEmpty { "云端未签发" })
                    if (ok) {
                        controlVm.markProvisioned()
                    } else if (needLogin) {
                        onOpenLogin()
                    }
                }
            }
        }

        // 后台保活
        SxGlassCard {
            var powerOk by remember { mutableStateOf<Boolean?>(null) }
            LaunchedEffect(Unit) {
                powerOk = CarApi.powerStatus(ctx).optBoolean("ignored", false)
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable {
                        scope.launch {
                            if (powerOk == true) {
                                CarApi.openAutoStart(ctx)
                            } else {
                                CarApi.powerRequest(ctx)
                                kotlinx.coroutines.delay(800)
                                powerOk = CarApi.powerStatus(ctx).optBoolean("ignored", false)
                            }
                        }
                    },
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("后台保活", fontSize = 12.5.sp, color = SxUi.Ink)
                    Spacer(Modifier.height(3.dp))
                    Text(
                        when (powerOk) {
                            true -> "已加白 · 点此为「自启动」授权"
                            false -> "未加白 · 点此允许后台运行"
                            else -> "检查中…"
                        },
                        fontSize = 10.5.sp,
                        color = if (powerOk == false) SxUi.Warn else SxUi.InkFaint
                    )
                }
                Text(
                    if (powerOk == true) "自启动 ›" else "去设置 ›",
                    fontSize = 11.5.sp, color = SxUi.InkDim
                )
            }
        }

        // 控车码
        SxGlassCard {
            var pinDlg by remember { mutableStateOf(false) }
            Text("控车码", fontSize = 10.5.sp, letterSpacing = 1.7.sp, color = SxUi.InkDim)
            SxKeyRow(
                label = "云端校验码",
                value = if (SxPrefs.pin(ctx).isEmpty()) "未设置" else "已设置",
                onClick = { pinDlg = true },
                showDivider = true
            )
            Text(
                "与长安汽车 App 里设置的 4~6 位数字一致，云端控车会随指令校验",
                fontSize = 10.sp, color = SxUi.InkFaint
            )
            if (pinDlg) {
                var txt by remember { mutableStateOf("") }
                var busyPin by remember { mutableStateOf(false) }
                AlertDialog(
                    onDismissRequest = { pinDlg = false },
                    title = { Text("设置控车码") },
                    text = {
                        Column {
                            OutlinedTextField(
                                value = txt, onValueChange = { txt = it.filter { c -> c.isDigit() }.take(6) },
                                singleLine = true, label = { Text("4~6 位数字") },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword)
                            )
                            Spacer(Modifier.height(8.dp))
                            Text("同时会写入本机并同步到云端（setPin）", fontSize = 10.sp,
                                color = SxUi.InkDim)
                        }
                    },
                    confirmButton = {
                        TextButton(enabled = !busyPin, onClick = {
                            if (txt.length < 4) {
                                toast(ctx, "控车码至少 4 位")
                            } else {
                                busyPin = true
                                scope.launch {
                                    SxPrefs.setPin(ctx, txt)
                                    val r = CarApi.setPin(ctx, txt)
                                    busyPin = false
                                    pinDlg = false
                                    toast(ctx, if (r.optBoolean("ok", true)) "控车码已设置" else
                                        "已存本机，云端返回：" + jstr(r, "msg", "error").ifEmpty { "未知" })
                                }
                            }
                        }) { Text("保存") }
                    },
                    dismissButton = { TextButton(onClick = { pinDlg = false }) { Text("取消") } }
                )
            }
        }

        // 能量参数
        SxGlassCard {
            val cloudTank = SxPrefs.cloudTank(ctx)
            val manualTank = SxPrefs.tank(ctx)
            val builtinTank = SxPrefs.builtinTank(ctx)
            val fromCloud = cloudTank in 20f..150f
            var tankDlg by remember { mutableStateOf(false) }
            Text("能量参数", fontSize = 10.5.sp, letterSpacing = 1.7.sp, color = SxUi.InkDim)
            Spacer(Modifier.height(2.dp))
            SxKeyRow(
                "油箱容量",
                if (fromCloud) String.format(java.util.Locale.CHINA, "%.0f L · 云端", cloudTank)
                else if (manualTank > 0f) String.format(java.util.Locale.CHINA, "%.0f L · 手动", manualTank)
                else if (builtinTank > 0f) String.format(java.util.Locale.CHINA, "%.0f L · 内置", builtinTank)
                else "未填写",
                onClick = if (fromCloud) null else ({ tankDlg = true }),
                showDivider = false
            )
            Text(
                if (fromCloud) "容量由云端按车型下发，油量百分比与满油续航按它折算"
                else if (builtinTank > 0f) "云端未下发容量，当前按车型内置值折算；点上方填入实际升数更准"
                else "云端未下发容量，填入本车油箱升数后按它折算百分比",
                fontSize = 10.sp, color = SxUi.InkFaint
            )
            if (tankDlg) {
                var txt by remember {
                    mutableStateOf(if (manualTank > 0f) String.format(java.util.Locale.CHINA, "%.0f", manualTank) else "")
                }
                AlertDialog(
                    onDismissRequest = { tankDlg = false },
                    title = { Text("油箱容量") },
                    text = {
                        Column {
                            OutlinedTextField(
                                value = txt, onValueChange = { txt = it.filter { c -> c.isDigit() }.take(3) },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                label = { Text("升（20~150）") }
                            )
                        }
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            val v = txt.toFloatOrNull()
                            if (v == null || v < 20f || v > 150f) toast(ctx, "请输入 20~150 之间的数字")
                            else {
                                SxPrefs.setTank(ctx, v)
                                tankDlg = false
                                toast(ctx, "油箱容量已设为 ${v.toInt()} L")
                            }
                        }) { Text("保存") }
                    },
                    dismissButton = { TextButton(onClick = { tankDlg = false }) { Text("取消") } }
                )
            }
        }

        // 关于
        SxGlassCard {
            Text("关于", fontSize = 10.5.sp, letterSpacing = 1.7.sp, color = SxUi.InkDim)
            Spacer(Modifier.height(2.dp))
            SxKeyRow(
                "版本",
                jstr(app, "versionName").ifEmpty { "-" } + "（" + (jnum(app, "versionCode")?.toInt() ?: 0) + "）",
                showDivider = false
            )
            var checking by remember { mutableStateOf(false) }
            var pending by remember { mutableStateOf<SxUpdater.Info?>(null) }
            SxKeyRow(
                "检查更新",
                if (checking) "检查中…" else if (!SxUpdater.LINK_READY) "独立版本线" else "",
                onClick = {
                    if (!checking) {
                        if (!SxUpdater.LINK_READY) {
                            toast(ctx, "独立版本线 " + SxUpdater.currentName(ctx) + "：更新由测试包手工分发")
                            return@SxKeyRow
                        }
                        checking = true
                        scope.launch {
                            val r = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                SxUpdater.check(ctx)
                            }
                            checking = false
                            val got = r.info
                            when {
                                !r.ok -> toast(ctx, "检查失败：" + r.msg)
                                got != null && SxUpdater.isNewer(ctx, got) -> {
                                    SxUpdater.markChecked(ctx, got.versionCode)
                                    pending = got
                                }
                                else -> toast(ctx, "已是最新版本 " + SxUpdater.currentName(ctx))
                            }
                        }
                    }
                }
            )
            pending?.let { got ->
                SxUpdateDialog(
                    info = got,
                    currentCode = SxUpdater.currentCode(ctx),
                    onDismiss = { pending = null }
                )
            }
            var feedbackOpen by remember { mutableStateOf(false) }
            SxKeyRow("意见反馈", "", onClick = { feedbackOpen = true })
            if (feedbackOpen) FeedbackDialog(ctx, onClose = { feedbackOpen = false })
            if (logged) {
                SxKeyRow(
                    "退出登录", "",
                    onClick = {
                        scope.launch {
                            CarApi.logout(ctx)
                            vm.reload(ctx)
                            toast(ctx, "已退出登录")
                        }
                    },
                    labelColor = SxUi.Warn
                )
            }
        }
    }

    if (macPicker) {
        MacPicker(ctx, controlUi.macBound) { picked ->
            macPicker = false
            scope.launch {
                if (picked != null) {
                    val r = CarApi.bleBindMac(ctx, picked)
                    val ok = r.optBoolean("ok", false)
                    toast(ctx, jstr(r, "msg", "error").ifEmpty { if (ok) "已绑定" else "绑定失败" })
                }
                controlVm.refreshMac(ctx)
            }
        }
    }

    if (pickingModel) {
        val manual = CarModels.isManual(ctx)
        AlertDialog(
            onDismissRequest = { pickingModel = false },
            title = { Text("车辆外观") },
            text = {
                Column(
                    Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())
                ) {
                    Text(
                        if (manual) "当前为手动指定，按车辆档案自动识别已暂停"
                        else "按车辆档案自动识别；识别不准时可在这里指定，只影响车况页显示的车图，不影响控车与钥匙",
                        fontSize = 10.5.sp, color = SxUi.InkDim
                    )
                    Spacer(Modifier.height(8.dp))
                    CarModels.all.filter { it.image != null }.forEach { m ->
                        Row(
                            Modifier.fillMaxWidth()
                                .clickable {
                                    CarModels.select(ctx, m)
                                    model = m
                                    pickingModel = false
                                    toast(ctx, "车辆图片：${m.name}（只改显示，不影响控车）")
                                }
                                .padding(vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(m.name, fontSize = 13.sp, color = SxUi.Ink)
                            Spacer(Modifier.weight(1f))
                            if (model.key == m.key) Text("●", fontSize = 11.sp, color = SxUi.Accent)
                        }
                    }
                    if (manual) {
                        Spacer(Modifier.height(4.dp))
                        Row(
                            Modifier.fillMaxWidth()
                                .clickable {
                                    CarModels.resetAuto(ctx)
                                    model = CarModels.selected(ctx)
                                    pickingModel = false
                                    toast(ctx, "已恢复自动识别，下次刷新车况时重算")
                                }
                                .padding(vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("恢复自动识别", fontSize = 13.sp, color = SxUi.Accent)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { pickingModel = false }) { Text("关闭") } }
        )
    }
}

/** 手机号只显示前三后四位，界面上不出现完整号码 */
private fun maskPhone(p: String): String {
    val d = p.filter { it.isDigit() }
    if (d.length < 7) return p
    return d.substring(0, 3) + "****" + d.substring(d.length - 4)
}

/** 胶囊底：半透明白，与胶囊描边配套 */
private val Color0FFFFFFF = androidx.compose.ui.graphics.Color(0x0FFFFFFF)

/** 车机蓝牙地址：支持自动找车（扫描 + 逐个地址确认），也可手填真实地址。 */
/** 车机蓝牙地址：支持自动找车（扫描 + 逐个地址确认），也可手填真实地址。 */
@Composable
internal fun MacPicker(ctx: Context, bound: String, onPick: (String?) -> Unit) {
    var manual by remember { mutableStateOf(bound) }
    var finding by remember { mutableStateOf(false) }
    var findNote by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val ok = isValidMac(manual.trim())

    AlertDialog(
        onDismissRequest = { onPick(null) },
        title = { Text("车机蓝牙地址", fontSize = 16.sp, fontWeight = FontWeight.SemiBold) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    "车在附近时点「自动找车」：应用会扫一遍周边广播，并逐个地址下发一次车机识别请求，有应答的直接绑定。也可以手填车机「蓝牙设置」里显示的地址。",
                    fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(10.dp))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        when {
                            finding -> "正在找车…"
                            findNote.isNotEmpty() -> findNote
                            else -> "自动找车"
                        },
                        fontSize = 12.sp, fontWeight = FontWeight.Medium,
                        color = if (finding) MaterialTheme.colorScheme.onSurfaceVariant else SxTokens.bleAccent,
                        modifier = Modifier
                            .clip(RoundedCornerShape(SxTokens.radiusSmall))
                            .background(SxTokens.bleAccent.copy(alpha = 0.12f))
                            .clickable(enabled = !finding) {
                                finding = true
                                findNote = ""
                                scope.launch {
                                    CarApi.bleAutoFind(ctx)
                                    var n = 0
                                    while (n++ < 80) {
                                        kotlinx.coroutines.delay(1500)
                                        val s = CarApi.bleStatus(ctx)
                                        if (!s.optBoolean("autoFindRunning", false)) {
                                            findNote = jstr(s, "autoFindNote")
                                            val mac = jstr(s, "vehicleMac")
                                            if (mac.isNotEmpty()) onPick(null)
                                            break
                                        }
                                        findNote = jstr(s, "autoFindNote")
                                    }
                                    finding = false
                                }
                            }
                            .padding(horizontal = 12.dp, vertical = 7.dp)
                    )
                }
                Spacer(Modifier.height(10.dp))
                if (bound.isNotEmpty()) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("当前已绑定", fontSize = 12.sp, fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface)
                            Text(bound, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Text("清除", fontSize = 11.sp, color = SxTokens.statusAccent,
                            modifier = Modifier.clickable {
                                scope.launch {
                                    CarApi.bleClearMac(ctx)
                                    onPick(null)
                                }
                            }.padding(6.dp))
                    }
                    Spacer(Modifier.height(12.dp))
                }
                OutlinedTextField(
                    value = manual,
                    onValueChange = { manual = it.uppercase().filter { c -> c.isDigit() || c in "ABCDEF:" } },
                    singleLine = true,
                    label = { Text("车机真实地址 XX:XX:XX:XX:XX:XX", fontSize = 11.sp) },
                    isError = manual.isNotEmpty() && !ok,
                    supportingText = {
                        Text(
                            if (manual.isEmpty()) "地址来源：车机屏「蓝牙设置」页，或随车应用里的车辆蓝牙信息"
                            else if (ok) "格式正确，保存后到控车页点连接验证"
                            else "格式不对：需要 12 位十六进制，写成 XX:XX:XX:XX:XX:XX",
                            fontSize = 10.5.sp
                        )
                    },
                    modifier = Modifier.fillMaxWidth()
                )

            }
        },
        confirmButton = {
            TextButton(
                enabled = ok,
                onClick = { onPick(manual.trim().uppercase()) }
            ) { Text(if (bound.isNotEmpty() && manual.trim().equals(bound, true)) "已是该地址" else "保存并使用") }
        },
        dismissButton = { TextButton(onClick = { onPick(null) }) { Text("取消") } }
    )
}

/** 12 位十六进制、冒号分隔的地址格式校验。 */
private fun isValidMac(s: String): Boolean {
    if (!s.matches(Regex("^[0-9A-F]{2}(:[0-9A-F]{2}){5}$"))) return false
    return s != "00:00:00:00:00:00" && s != "FF:FF:FF:FF:FF:FF"
}

/** 意见反馈：已配置匿名通道时直接提交，否则给浏览器预填链接。 */
@Composable
internal fun FeedbackDialog(ctx: Context, onClose: () -> Unit) {
    var title by remember { mutableStateOf("") }
    var text by remember { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf("") }
    var webUrl by remember { mutableStateOf<String?>(null) }
    var anonymous by remember { mutableStateOf(true) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(Unit) {
        runCatching { CarApi.feedbackEnv(ctx) }.onSuccess { anonymous = it.optBoolean("anonymous", false) }
    }

    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("意见反馈", fontSize = 16.sp, fontWeight = FontWeight.SemiBold) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    "写下遇到的问题或想要的功能。提交只带机型、系统版本和应用版本，不含账号、车牌与位置。",
                    fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = title,
                    onValueChange = { if (it.length <= 80) title = it },
                    label = { Text("标题", fontSize = 12.sp) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = text,
                    onValueChange = { if (it.length <= 4000) text = it },
                    label = { Text("详细描述", fontSize = 12.sp) },
                    modifier = Modifier.fillMaxWidth().height(160.dp)
                )
                if (note.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    Text(note, fontSize = 12.sp, color = SxTokens.statusAccent)
                }
                webUrl?.let { u ->
                    TextButton(onClick = {
                        runCatching {
                            ctx.startActivity(
                                android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(u))
                                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        }.onFailure { toast(ctx, "没有可用的浏览器") }
                    }) { Text("改用浏览器提交", fontSize = 12.sp) }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                if (sending) return@TextButton
                if (text.isBlank()) { toast(ctx, "请先填写描述"); return@TextButton }
                sending = true
                note = "提交中…"
                scope.launch {
                    val r = CarApi.feedback(ctx, title, text)
                    sending = false
                    if (r.optBoolean("ok", false)) {
                        note = jstr(r, "msg").ifEmpty { "反馈已提交" }
                        webUrl = null
                        toast(ctx, "反馈已提交，感谢")
                    } else {
                        note = jstr(r, "msg").ifEmpty { "提交失败" }
                        webUrl = jstr(r, "webUrl").ifEmpty { null }
                    }
                }
            }) { Text(if (sending) "提交中…" else if (anonymous) "匿名提交" else "提交", fontSize = 13.sp) }
        },
        dismissButton = { TextButton(onClick = onClose) { Text("关闭") } }
    )
}
