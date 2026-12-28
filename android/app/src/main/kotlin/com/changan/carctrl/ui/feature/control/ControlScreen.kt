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
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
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
import androidx.compose.ui.text.font.FontWeight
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

/** 首页宫格：只留每台车最常用的六条，其余按能力分组往下排 */
private val quickIds = setOf("unlock", "lock", "winOpen", "winClose", "search", "trunkOpen")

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
    // 共享车只读 + 未开通指令隐藏：两道闸都在 capabilities 里一次带回来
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
            // 灯类指令下发成功就同步车模：开灯/闪灯/灯光秀能让车况页的车灯跟着亮
            if (ok) SxLights.noteCommand(ctx, c.cmd, c.params)
            toast(ctx, if (ok) "${c.label}已下发" else "${c.label}失败：" +
                jstr(r, "msg", "error").ifEmpty { "车辆未响应" })
        }
    }

    // 能力位过滤之后是「能用的」，本车没有的一律不渲染，不留灰按钮
    val groups = CapCatalog.grouped(caps, mode == "ble")
    val usable = groups.flatMap { it.second }
        .filterNot { shared || it.cmd in invalid }
    val quick = usable.filter { it.id in quickIds }
    val rest = groups
        .map { g -> g.first to g.second.filterNot { it.id in quickIds || shared || it.cmd in invalid } }
        .filter { it.second.isNotEmpty() }

    val subtitle = when {
        shared -> "共享车辆 · 仅可查看车况"
        preview -> "按他车配置预览"
        mode == "ble" -> "近场直连 · 车内下发"
        else -> "远程网关 · 任意距离"
    }

    SxPage(
        title = "控车",
        subtitle = subtitle,
        trailing = {
            SxPill(
                if (mode == "ble") "近场" else "远程",
                active = true,
                onClick = onSwitchMode
            )
        }
    ) {
        if (shared) {
            SxGlassCard {
                Text(
                    "这辆车分享给你查看，控车功能由车主授权，这里不提供指令入口。",
                    fontSize = 11.5.sp, color = SxUi.InkDim
                )
            }
            return@SxPage
        }

        if (quick.isNotEmpty()) {
            SxGlassCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "快捷控车",
                        modifier = Modifier.combinedClickable(
                            onClick = {},
                            onLongClick = { capsDlg = true }
                        ),
                        fontSize = 10.5.sp, letterSpacing = 1.7.sp, color = SxUi.InkDim
                    )
                    Spacer(Modifier.weight(1f))
                    Text("长按可预览", fontSize = 10.sp, color = SxUi.InkFaint)
                }
                Spacer(Modifier.height(12.dp))
                quick.map { CapCatalog.toCmd(it) }.chunked(3).forEachIndexed { i, row ->
                    if (i > 0) Spacer(Modifier.height(9.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                        row.forEach { c ->
                            SxGlyphCell(
                                cmd = c.cmd, label = c.label, warn = c.warn,
                                busy = busy == c.id,
                                modifier = Modifier.weight(1f)
                            ) {
                                if (c.warn) pending = c else runCmd(c)
                            }
                        }
                        repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
        }

        if (rest.isEmpty() && quick.isEmpty()) {
            SxGlassCard {
                Text(
                    "本车功能配置还没取到，先回车况页刷新一次；打开功能后这里会自动出现对应指令。",
                    fontSize = 11.5.sp, color = SxUi.InkDim
                )
            }
        }

        rest.forEach { (group, nodes) ->
            SxGlassCard {
                Text(group.title, fontSize = 10.5.sp, letterSpacing = 1.7.sp, color = SxUi.InkDim)
                Spacer(Modifier.height(12.dp))
                nodes.map { CapCatalog.toCmd(it) }.chunked(3).forEachIndexed { i, row ->
                    if (i > 0) Spacer(Modifier.height(9.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                        row.forEach { c ->
                            SxGlyphCell(
                                cmd = c.cmd, label = c.label, warn = c.warn,
                                busy = busy == c.id,
                                modifier = Modifier.weight(1f)
                            ) {
                                if (c.warn) pending = c else runCmd(c)
                            }
                        }
                        repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
        }

        // 蓝牙数字钥匙
        SxGlassCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("蓝牙数字钥匙", fontSize = 10.5.sp, letterSpacing = 1.7.sp, color = SxUi.InkDim)
                Spacer(Modifier.weight(1f))
                Text(
                    if (ui.bleOn) "已开通" else "未开通",
                    fontSize = 10.5.sp,
                    color = if (ui.bleOn) SxUi.Accent else SxUi.InkFaint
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
                        if (ui.macBound.isEmpty()) "未绑定 · 点此手填地址"
                        else "已绑定 · 点按可改",
                        fontSize = 10.5.sp, color = SxUi.InkFaint
                    )
                }
                Text(
                    if (ui.macBound.isEmpty()) "找车 ›" else "填写 ›",
                    fontSize = 11.5.sp, color = SxUi.InkDim
                )
            }
            Spacer(Modifier.height(8.dp))
            Text(ui.bleText, fontSize = 10.5.sp, color = SxUi.InkDim)
            Spacer(Modifier.height(11.dp))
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
                        onOpenLogin()
                    }
                }
            }
        }

        // 无感控车
        SxGlassCard {
            Text("无感控车", fontSize = 10.5.sp, letterSpacing = 1.7.sp, color = SxUi.InkDim)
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
            Spacer(Modifier.height(8.dp))
            var powerOk by remember { mutableStateOf<Boolean?>(null) }
            LaunchedEffect(Unit) {
                powerOk = CarApi.powerStatus(ctx).optBoolean("ignored", false)
            }
            SxInset(onClick = {
                scope.launch {
                    if (powerOk == true) {
                        CarApi.openAutoStart(ctx)
                    } else {
                        CarApi.powerRequest(ctx)
                        kotlinx.coroutines.delay(800)
                        powerOk = CarApi.powerStatus(ctx).optBoolean("ignored", false)
                    }
                }
            }) {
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
                value = if (SxPrefs.pin(ctx).isEmpty()) "未设置 ›" else "已设置 ›",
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

        if (macPicker) MacPicker(ctx, ui.macBound) { picked ->
            macPicker = false
            scope.launch {
                if (picked != null) {
                    val r = CarApi.bleBindMac(ctx, picked)
                    val ok = r.optBoolean("ok", false)
                    toast(ctx, jstr(r, "msg", "error").ifEmpty { if (ok) "已绑定" else "绑定失败" })
                }
                vm.refreshMac(ctx)
            }
        }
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
                        fontSize = 12.sp, color = SxUi.InkDim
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
                Text("这条指令会立即作用于车辆，确认现在执行？", fontSize = 13.sp, color = SxUi.InkDim)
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
