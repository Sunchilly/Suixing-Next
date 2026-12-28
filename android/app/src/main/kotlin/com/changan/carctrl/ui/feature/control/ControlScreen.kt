package com.changan.carctrl.ui.feature.control

import com.changan.carctrl.ui.*
import com.changan.carctrl.ui.feature.status.*
import com.changan.carctrl.ui.feature.photo.*
import com.changan.carctrl.ui.feature.trace.*
import com.changan.carctrl.ui.feature.maint.*
import com.changan.carctrl.ui.feature.mine.*

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import org.json.JSONObject

internal data class Cmd(
    val cmd: String,
    val label: String,
    val warn: Boolean = false,
    /** 指令参数：云端按 URL query 拼，值统一字符串 */
    val params: JSONObject? = null,
    /** 按钮唯一键：同一指令的「开/关」两个按钮靠它区分高亮 */
    val id: String = cmd
)

/** 蓝牙直连协议只认这 7 条，其余能力必须走云端，别在近场模式下摆一排按不动的按钮 */
internal val bleCapable = setOf(
    "UnLockDoor", "LockDoor", "OpenWindow", "CloseWindow",
    "RemoteSearchCar", "OpenTrunk", "CloseTrunk"
)

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ControlPage(
    mode: String,
    onSwitchMode: () -> Unit = {},
    onOpenLogin: () -> Unit = {}
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf("") }
    var macPicker by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<Cmd?>(null) }

    // 与车/云端相关的状态在 ViewModel；正在下发的按钮高亮是纯交互态，留在本地
    val vm = remember {
        androidx.lifecycle.ViewModelProvider(ctx as androidx.activity.ComponentActivity)
            .get(ControlViewModel::class.java)
    }
    val ui by vm.state.collectAsState()
    LaunchedEffect(Unit) { vm.start(ctx) }

    // 车辆功能配置（#能力位 0/1）：进页面拉一次，拿不到就按全支持处理
    var caps by remember { mutableStateOf<JSONObject?>(null) }
    // 无硬件预览：粘贴别的车的配置后，按钮完全按那份配置渲染，用来验证「他的车会看到什么」
    var preview by remember { mutableStateOf(false) }
    var reload by remember { mutableStateOf(0) }
    var capsDlg by remember { mutableStateOf(false) }
    var capsTxt by remember { mutableStateOf("") }
    // 共享车只读 + 未开通指令置灰：两道闸都在 capabilities 里一次带回来
    var shared by remember { mutableStateOf(false) }
    var invalid by remember { mutableStateOf<Set<String>>(emptySet()) }
    LaunchedEffect(reload) {
        val r = runCatching { CarApi.capabilities(ctx) }.getOrNull()
        caps = r?.optJSONObject("caps")
        preview = r?.optBoolean("preview", false) ?: false
        shared = r?.optString("perm", "owner") == "shared"
        val arr = r?.optJSONArray("invalid")
        val bad = HashSet<String>()
        if (arr != null) for (i in 0 until arr.length()) {
            val s = arr.optString(i, "").trim()
            if (s.isNotEmpty()) bad.add(s)
        }
        invalid = bad
    }

    val runCmd: (Cmd) -> Unit = { c ->
        busy = c.id
        scope.launch {
            val r = CarApi.control(ctx, c.cmd, c.params)
            busy = ""
            val ok = r.optBoolean("ok", false)
            // 灯类指令下发成功就同步车模：开灯/闪灯/灯光秀能让车况页的 3D 车灯跟着亮
            if (ok) SxLights.noteCommand(ctx, c.cmd, c.params)
            toast(ctx, if (ok) "${c.label}已下发" else "${c.label}失败：" +
                jstr(r, "msg", "error").ifEmpty { "车辆未响应" })
        }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        SxCard {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (mode == "ble") "近场控车" else "远程控车",
                    fontSize = 10.5.sp, letterSpacing = 1.6.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.combinedClickable(
                        onClick = {},
                        onLongClick = { capsDlg = true }
                    )
                )
                if (preview) {
                    Spacer(Modifier.size(6.dp))
                    Text("预览", fontSize = 9.5.sp, color = MaterialTheme.colorScheme.primary)
                }
                Spacer(Modifier.weight(1f))
                ChannelPill(mode, onSwitchMode)
            }
            Spacer(Modifier.height(14.dp))
            if (shared) {
                Text(
                    "共享车辆 · 仅可查看车况，控车已锁定",
                    fontSize = 10.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(8.dp))
            }
            // 能力位过滤：一台车摆哪些按钮完全由车辆功能配置决定，换账号/换车自动跟着变
            val groups = CapCatalog.grouped(caps, mode == "ble")
            val hidden = CapCatalog.deniedCount(caps, mode == "ble")
            val noCaps = (caps?.length() ?: 0) == 0
            if (noCaps) {
                Text(
                    "未取到本车功能配置，先只显示基础指令；到车况页刷新一次即可恢复",
                    fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(8.dp))
            } else if (hidden > 0) {
                Text(
                    "本车配置未开放 $hidden 项指令，已隐藏",
                    fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(8.dp))
            }
            if (groups.isEmpty()) {
                Text(
                    "本车未下发可控能力，先刷新车况或稍后重试；长按标题可粘贴其它车辆配置预览",
                    fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            groups.forEach { (group, nodes) ->
                Text(
                    group.title, fontSize = 10.5.sp, letterSpacing = 1.4.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(8.dp))
                nodes.map { CapCatalog.toCmd(it) }.chunked(3).forEach { row ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        row.forEach { c ->
                            val lock = shared || c.cmd in invalid
                            CmdButton(c, busy == c.id, Modifier.weight(1f), enabled = !lock) {
                                if (lock) {
                                    toast(ctx, if (shared) "共享车辆不可控车" else "${c.label}未开通")
                                } else if (c.warn) pending = c else runCmd(c)
                            }
                        }
                        repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                    Spacer(Modifier.height(10.dp))
                }
            }
        }

        SxCard {
            SxSectionTitle("控车码", if (SxPrefs.pin(ctx).isEmpty()) "未设置" else "已设置")
            Spacer(Modifier.height(10.dp))
            var pinDlg by remember { mutableStateOf(false) }
            Row(
                Modifier.fillMaxWidth().clickable { pinDlg = true }.padding(vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("修改控车码", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface)
                Text(
                    if (SxPrefs.pin(ctx).isEmpty()) "点此设置  ›" else "••••（已设置）  ›",
                    fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.height(4.dp))
            Text("与长安汽车 App 里设置的 4~6 位数字一致，云端控车会随指令校验", fontSize = 10.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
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
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    },
                    confirmButton = {
                        TextButton(enabled = !busyPin, onClick = {
                            if (txt.length < 4) { toast(ctx, "控车码至少 4 位") } else {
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

        SxCard {
            SxSectionTitle("蓝牙数字钥匙", if (ui.bleOn) "已开通" else "未开通")
            Spacer(Modifier.height(10.dp))
            BleStatusBar(onBind = { macPicker = true })
            Spacer(Modifier.height(10.dp))
            Row(
                Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(SxTokens.radiusSmall))
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
                    .clickable { macPicker = true }
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("车机蓝牙地址", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface)
                    Text(
                        if (ui.macBound.isEmpty()) "未绑定 · 上方「连接」可自动找车，或点此手填"
                        else "已绑定车机地址 · 点按可改",
                        fontSize = 10.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Text(if (ui.macBound.isEmpty()) "找车 ›" else "填写 ›",
                    fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.height(10.dp))
            Text(ui.bleText, fontSize = 10.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(10.dp))
            var provisioning by remember { mutableStateOf(false) }
            SxWideButton(
                if (provisioning) "正在申请钥匙…" else if (ui.bleOn) "更新蓝牙钥匙" else "下载蓝牙钥匙",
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
                        vm.markProvisioned()
                    } else if (needLogin) {
                        // 本地没有任何登录凭据时才回登录页；账号态已登录一律直接用
                        onOpenLogin()
                    }
                }
            }
            if (macPicker) MacPicker(ctx, ui.macBound) { picked ->
                macPicker = false
                scope.launch {
                    if (picked != null) {
                        val r = CarApi.bleBindMac(ctx, picked)
                        val ok = r.optBoolean("ok", false)
                        toast(ctx, jstr(r, "msg", "error").ifEmpty { if (ok) "已绑定" else "绑定失败" })
                    }
                    // 绑定 / 清除 / 取消 之后都重新读一次真实状态，避免界面停在旧地址上
                    vm.refreshMac(ctx)
                }
            }
        }

        SxCard {
            SxSectionTitle("无感控车")
            Spacer(Modifier.height(6.dp))
            SwitchRow("近车自动解锁", ui.autoUnlock) { v ->
                scope.launch {
                    if (!vm.setAutoUnlock(ctx, v)) toast(ctx, "设置失败：云端未确认")
                    if (v && !CarApi.powerStatus(ctx).optBoolean("ignored", false)) {
                        CarApi.powerRequest(ctx)
                        toast(ctx, "感应要在后台常驻，请在弹窗里允许本应用忽略电池优化")
                    }
                }
            }
            SwitchRow("离车自动上锁", ui.autoLock) { v ->
                scope.launch {
                    if (!vm.setAutoLock(ctx, v)) toast(ctx, "设置失败：云端未确认")
                    if (v && !CarApi.powerStatus(ctx).optBoolean("ignored", false)) {
                        CarApi.powerRequest(ctx)
                        toast(ctx, "感应要在后台常驻，请在弹窗里允许本应用忽略电池优化")
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            var powerOk by remember { mutableStateOf<Boolean?>(null) }
            LaunchedEffect(Unit) {
                powerOk = CarApi.powerStatus(ctx).optBoolean("ignored", false)
            }
            Row(
                Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(SxTokens.radiusSmall))
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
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
                    }
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("后台保活", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface)
                    Text(
                        when (powerOk) {
                            true -> "已加白 · 点此为「自启动」授权"
                            false -> "未加白 · 点此允许后台运行"
                            else -> "检查中…"
                        },
                        fontSize = 10.5.sp,
                        color = if (powerOk == false) SxTokens.danger
                        else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Text(
                    if (powerOk == true) "自启动 ›" else "去设置 ›",
                    fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(
                if (mode == "ble") "当前走蓝牙直连（车内近场更稳）" else "当前走云端网关（远程也可下发）",
                fontSize = 10.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(Modifier.height(4.dp))
    }

    if (capsDlg) {
        AlertDialog(
            onDismissRequest = { capsDlg = false },
            title = { Text("车辆能力配置", fontSize = 16.sp) },
            text = {
                Column {
                    Text(
                        "粘贴任意一台车的车辆档案 json（官方车辆列表接口里每台车的 json 字段原文），" +
                            "控车页会完全按它的能力位渲染按钮，用来验证别人账号登录后能看到哪些功能。" +
                            "留空保存即恢复正常。",
                        fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = capsTxt, onValueChange = { capsTxt = it },
                        modifier = Modifier.fillMaxWidth().height(180.dp),
                        placeholder = { Text("{\"#doorBtn\":1,\"#sunroofOpen\":0,…}", fontSize = 11.sp) },
                        textStyle = androidx.compose.ui.text.TextStyle(fontSize = 11.sp)
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val t = capsTxt.trim()
                    capsDlg = false
                    scope.launch {
                        val r = runCatching { CarApi.capsPreview(ctx, t) }.getOrNull()
                        val ok = r?.optBoolean("ok", false) ?: false
                        if (ok) {
                            val n = r?.optJSONObject("caps")?.length() ?: 0
                            toast(ctx, if (t.isEmpty()) "已恢复正常配置" else "预览已保存：识别 $n 个能力位")
                            reload++
                        } else toast(ctx, "保存失败：" + jstr(r, "msg", "error").ifEmpty { "配置无法解析" })
                    }
                }) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { capsDlg = false }) { Text("取消") }
            }
        )
    }

    val p = pending
    if (p != null) {
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text(p.label, fontSize = 16.sp) },
            text = {
                Text(
                    "这条指令会立即作用于车辆，确认现在执行？",
                    fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            },
            confirmButton = {
                TextButton(onClick = { pending = null; runCmd(p) }) { Text("确认下发") }
            },
            dismissButton = {
                TextButton(onClick = { pending = null }) { Text("取消") }
            }
        )
    }
}

/* ============================ 蓝牙连接状态栏 ============================ */

/**
 * 蓝牙链路状态栏：常驻控车页顶部，直接回答「连上没 / 信号多强 / 车在不在附近」。
 * 每 2 秒读一次本机状态（纯内存读取，不发网络），点一下立即刷新。
 * 亮点：广播在场与建链状态分开表达 —— 车机广播地址多为未解析占位地址，
 * 能证明车在附近但连不上，必须用绑定过的真实地址直连。
 */

