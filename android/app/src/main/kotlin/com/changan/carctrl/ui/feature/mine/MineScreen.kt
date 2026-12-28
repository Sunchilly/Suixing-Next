package com.changan.carctrl.ui.feature.mine

import com.changan.carctrl.ui.*
import com.changan.carctrl.ui.feature.status.*
import com.changan.carctrl.ui.feature.control.*
import com.changan.carctrl.ui.feature.photo.*
import com.changan.carctrl.ui.feature.trace.*
import com.changan.carctrl.ui.feature.maint.*

import android.content.Context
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import org.json.JSONObject

@Composable
fun MinePage(onOpenLogin: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val vm = remember {
        androidx.lifecycle.ViewModelProvider(ctx as androidx.activity.ComponentActivity)
            .get(MineViewModel::class.java)
    }
    val ui by vm.state.collectAsState()
    val info = ui.info
    val app = ui.app
    var paint by remember { mutableStateOf(SxPrefs.paint(ctx)) }
    var pickingPaint by remember { mutableStateOf(false) }
    var model by remember { mutableStateOf(CarModels.selected(ctx)) }
    var pickingModel by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { vm.start(ctx); vm.ensureUid(ctx) }

    val logged = info?.optBoolean("hasToken", false) == true

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        SxCard {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        if (logged) "已登录" else "未登录", fontSize = 16.sp, fontWeight = FontWeight.SemiBold,
                        color = if (logged) SxTokens.ok else SxTokens.statusAccent
                    )
                    Text(
                        if (logged) {
                            val u = jstr(info, "uid")
                            val p = jstr(info, "phone")
                            when {
                                u.isNotEmpty() -> "uid：" + u
                                p.isNotEmpty() -> "账号：" + p
                                else -> "账号已登录 · 云端未下发 ID"
                            }
                        }
                        else "登录后可读取车况、控车与钥匙",
                        fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                SxChip(if (logged) "重新登录" else "登录") { onOpenLogin() }
            }
        }


        SxCard {
            val cloudTank = SxPrefs.cloudTank(ctx)
            val manualTank = SxPrefs.tank(ctx)
            val builtinTank = SxPrefs.builtinTank(ctx)
            val fromCloud = cloudTank in 20f..150f
            SxSectionTitle("能量参数", if (fromCloud) "云端下发" else "手动填写")
            Spacer(Modifier.height(10.dp))
            var tankDlg by remember { mutableStateOf(false) }
            Row(
                Modifier.fillMaxWidth().clickable(enabled = !fromCloud) { tankDlg = true }
                    .padding(vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("油箱容量", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface)
                Text(
                    if (fromCloud) String.format(java.util.Locale.CHINA, "%.0f L", cloudTank)
                    else if (manualTank > 0f) String.format(java.util.Locale.CHINA, "%.0f L  ›", manualTank)
                    else if (builtinTank > 0f) String.format(java.util.Locale.CHINA, "%.0f L  ›", builtinTank)
                    else "未填写  ›",
                    fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(
                if (fromCloud) "容量由云端按车型下发，油量百分比与满油续航都按它折算"
                else if (builtinTank > 0f) "云端没有下发容量，当前按车型内置值折算；点上方可改成实际升数"
                else "云端没有下发容量，填入本车油箱升数后按它折算百分比",
                fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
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

        SxCard {
            SxSectionTitle("外观")
            Spacer(Modifier.height(10.dp))
            Row(
                Modifier.fillMaxWidth().clickable { pickingModel = true }
                    .padding(vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("车模", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface)
                Text(
                    model.name + (if (CarModels.isManual(ctx)) "  ·  手动" else "  ·  自动") + "  ›",
                    fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.height(6.dp))
            Row(
                Modifier.fillMaxWidth().clickable { pickingPaint = true }
                    .padding(vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("车漆", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface)
                Text(SxPrefs.paintName(paint) + "  ›", fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.height(6.dp))
            Row(
                Modifier.fillMaxWidth().padding(vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("车牌", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface)
                Text(
                    SxPrefs.plate(ctx).ifEmpty { "云端未下发" } + "  ·  自动",
                    fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        SxCard {
            SxSectionTitle("关于")
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("版本", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface)
                Text(
                    jstr(app, "versionName").ifEmpty { "-" } + "（" + (jnum(app, "versionCode")?.toInt() ?: 0) + "）",
                    fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.height(10.dp))
            var checking by remember { mutableStateOf(false) }
            var pending by remember { mutableStateOf<SxUpdater.Info?>(null) }
            Row(
                Modifier.fillMaxWidth().clickable {
                    if (checking) return@clickable
                    checking = true
                    scope.launch {
                        val r = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            SxUpdater.check(ctx)
                        }
                        checking = false
                        val info = r.info
                        when {
                            !r.ok -> toast(ctx, "检查失败：" + r.msg)
                            info != null && SxUpdater.isNewer(ctx, info) -> {
                                SxUpdater.markChecked(ctx, info.versionCode)
                                pending = info
                            }
                            else -> toast(ctx, "已是最新版本 " + SxUpdater.currentName(ctx))
                        }
                    }
                },
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("检查更新", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface)
                Text(
                    if (checking) "检查中…" else "›",
                    fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            pending?.let { info ->
                SxUpdateDialog(
                    info = info,
                    currentCode = SxUpdater.currentCode(ctx),
                    onDismiss = { pending = null }
                )
            }
            Spacer(Modifier.height(10.dp))
            var feedbackOpen by remember { mutableStateOf(false) }
            Row(
                Modifier.fillMaxWidth().clickable { feedbackOpen = true },
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("意见反馈", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface)
                Text("›", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (feedbackOpen) FeedbackDialog(ctx, onClose = { feedbackOpen = false })
            Spacer(Modifier.height(10.dp))
            Row(
                Modifier.fillMaxWidth().clickable {
                    scope.launch {
                        CarApi.logout(ctx)
                        vm.reload(ctx)
                        toast(ctx, "已退出登录")
                    }
                },
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("退出登录", fontSize = 13.sp, color = SxTokens.statusAccent)
                Text("›", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Spacer(Modifier.height(4.dp))
    }

    if (pickingPaint) {
        AlertDialog(
            onDismissRequest = { pickingPaint = false },
            title = { Text("选择车漆") },
            text = {
                Column {
                    SxPrefs.paints.forEach { (name, hex) ->
                        Row(
                            Modifier.fillMaxWidth()
                                .clickable {
                                    paint = hex
                                    SxPrefs.setPaint(ctx, hex)
                                    pickingPaint = false
                                    toast(ctx, "车漆：$name（车况页立即生效）")
                                }
                                .padding(vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                Modifier.size(18.dp)
                                    .clip(androidx.compose.foundation.shape.CircleShape)
                                    .background(Color(0xFF000000 or hex.toLong()))
                            )
                            Spacer(Modifier.size(12.dp))
                            Text(name, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface)
                            Spacer(Modifier.weight(1f))
                            if (paint == hex) Text("●", fontSize = 11.sp, color = SxTokens.brand)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { pickingPaint = false }) { Text("关闭") } }
        )
    }

    if (pickingModel) {
        val manual = CarModels.isManual(ctx)
        AlertDialog(
            onDismissRequest = { pickingModel = false },
            title = { Text("车模外观") },
            text = {
                Column(
                    Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())
                ) {
                    Text(
                        if (manual) "当前为手动指定，按车辆档案自动识别已暂停"
                        else "按车辆档案自动识别；识别不准时可在这里指定，只影响 3D 显示，不影响控车与钥匙",
                        fontSize = 10.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(8.dp))
                    CarModels.all.filter { it.file != null }.forEach { m ->
                        Row(
                            Modifier.fillMaxWidth()
                                .clickable {
                                    CarModels.select(ctx, m)
                                    model = m
                                    pickingModel = false
                                    toast(ctx, "车模：${m.name}（只改显示，不影响控车）")
                                }
                                .padding(vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(m.name, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface)
                            Spacer(Modifier.weight(1f))
                            if (model.key == m.key) Text("●", fontSize = 11.sp, color = SxTokens.brand)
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
                            Text("恢复自动识别", fontSize = 13.sp, color = SxTokens.brand)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { pickingModel = false }) { Text("关闭") } }
        )
    }
}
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
