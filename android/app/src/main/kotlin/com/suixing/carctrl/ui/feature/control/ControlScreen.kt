package com.suixing.carctrl.ui.feature.control

import com.suixing.carctrl.ui.*
import com.suixing.carctrl.ui.feature.status.*
import com.suixing.carctrl.ui.feature.photo.*
import com.suixing.carctrl.ui.feature.trace.*
import com.suixing.carctrl.ui.feature.maint.*
import com.suixing.carctrl.ui.feature.mine.*

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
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
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import org.json.JSONObject
import kotlin.math.hypot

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

/** 默认宫格顺序：常用指令在前，其余按能力目录顺序追加 */
private val quickOrder = listOf("unlock", "lock", "winOpen", "winClose", "search", "trunkOpen")
private val quickIds = quickOrder.toSet()
private const val CONTROL_PREFS = "carctrl"
private const val CONTROL_ORDER_KEY = "control_button_order_v1"

private class GridDragState {
    var dragId by mutableStateOf<String?>(null)
    var deltaX by mutableStateOf(0f)
    var deltaY by mutableStateOf(0f)
    var suppressClick by mutableStateOf(false)
    var startPointerRoot = Offset.Zero
    var pointerRoot = Offset.Zero
    val bounds = mutableStateMapOf<String, Rect>()
}

private fun loadControlOrder(ctx: android.content.Context): List<String> =
    ctx.getSharedPreferences(CONTROL_PREFS, android.content.Context.MODE_PRIVATE)
        .getString(CONTROL_ORDER_KEY, null)
        ?.split(',')
        ?.map { it.trim() }
        ?.filter { it.isNotEmpty() }
        ?: emptyList()

private fun saveControlOrder(ctx: android.content.Context, ids: List<String>) {
    ctx.getSharedPreferences(CONTROL_PREFS, android.content.Context.MODE_PRIVATE)
        .edit()
        .putString(CONTROL_ORDER_KEY, ids.joinToString(","))
        .apply()
}

private fun Modifier.reorderableGridItem(
    id: String,
    busy: String,
    state: GridDragState,
    onMove: (String, String) -> Unit,
    onDragEnd: () -> Unit
): Modifier = this
    .onGloballyPositioned { state.bounds[id] = it.boundsInRoot() }
    .pointerInput(id, busy) {
        detectDragGesturesAfterLongPress(
            onDragStart = { offset ->
                if (busy.isNotEmpty()) return@detectDragGesturesAfterLongPress
                val bounds = state.bounds[id] ?: return@detectDragGesturesAfterLongPress
                state.dragId = id
                state.deltaX = 0f
                state.deltaY = 0f
                state.suppressClick = true
                state.startPointerRoot = bounds.topLeft + offset
                state.pointerRoot = state.startPointerRoot
            },
            onDragEnd = { onDragEnd() },
            onDragCancel = { onDragEnd() },
            onDrag = { change, amount ->
                if (state.dragId != id) return@detectDragGesturesAfterLongPress
                change.consume()
                state.deltaX += amount.x
                state.deltaY += amount.y
                state.pointerRoot = state.startPointerRoot + Offset(state.deltaX, state.deltaY)
                if (hypot(state.deltaX, state.deltaY) > 12f) state.suppressClick = true
                val target = state.bounds.entries.firstOrNull { (key, rect) ->
                    key != id && rect.contains(state.pointerRoot)
                }?.key
                if (target != null) onMove(id, target)
            }
        )
    }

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
    var supportedCmds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var buttonOrder by remember { mutableStateOf(loadControlOrder(ctx)) }
    val drag = remember { GridDragState() }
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
        val cmds = r?.optJSONArray("cmds")
        val supported = HashSet<String>()
        if (cmds != null) for (i in 0 until cmds.length()) {
            val s = cmds.optString(i, "").trim()
            if (s.isNotEmpty()) supported.add(s)
        }
        supportedCmds = supported
    }

    val runCmd: (Cmd) -> Unit = { c ->
        if (busy.isEmpty()) {
            busy = c.id
            scope.launch {
                val r = CarApi.control(ctx, c.cmd, c.params)
                busy = ""
                val ok = r.optBoolean("ok", false)
                val timeout = r.optBoolean("timeout", false)
                val msg = jstr(r, "msg", "error").ifEmpty { "车辆未响应" }
                toast(
                    ctx,
                    when {
                        ok -> "${c.label}已下发"
                        timeout -> "${c.label}未确认：$msg"
                        r.optBoolean("busy", false) -> msg
                        else -> "${c.label}失败：$msg"
                    }
                )
            }
        }
    }

    // 能力位过滤之后是「能用的」，本车没有的一律不渲染，不留灰按钮
    val groups = CapCatalog.grouped(caps, mode == "ble", supportedCmds)
    val usable = groups.flatMap { it.second }
        .filterNot { shared || it.cmd in invalid }
    val visibleIds = usable.map { it.id }
    val defaultOrder = quickOrder.filter { it in visibleIds } +
        visibleIds.filterNot { it in quickIds }
    val baseOrder = if (buttonOrder.isEmpty()) defaultOrder else buttonOrder
    val mergedOrder = (baseOrder.filter { it in visibleIds } +
        visibleIds.filterNot { it in baseOrder }).distinct()
    LaunchedEffect(visibleIds.joinToString(",")) {
        if (mergedOrder.isNotEmpty() && mergedOrder != buttonOrder) buttonOrder = mergedOrder
    }
    val orderedNodes = mergedOrder.mapNotNull { id -> usable.firstOrNull { it.id == id } }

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

        SxGlassCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "控车操作",
                    modifier = Modifier.combinedClickable(
                        onClick = {},
                        onLongClick = { capsDlg = true }
                    ),
                    fontSize = 10.5.sp, letterSpacing = 1.7.sp, color = SxUi.InkDim
                )
                Spacer(Modifier.weight(1f))
                Text("长按拖动排序", fontSize = 10.sp, color = SxUi.InkFaint)
            }
            Spacer(Modifier.height(12.dp))
            if (orderedNodes.isEmpty()) {
                Text(
                    "本车功能配置还没取到，先回车况页刷新一次；打开功能后这里会自动出现对应指令。",
                    fontSize = 11.5.sp, color = SxUi.InkDim
                )
            } else {
                orderedNodes.map { CapCatalog.toCmd(it) }.chunked(3).forEachIndexed { i, row ->
                    if (i > 0) Spacer(Modifier.height(9.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                        row.forEach { c ->
                            val dragging = drag.dragId == c.id
                            SxGlyphCell(
                                cmd = c.cmd,
                                label = c.label,
                                warn = c.warn,
                                busy = busy == c.id,
                                enabled = busy.isEmpty(),
                                dragging = dragging,
                                modifier = Modifier
                                    .weight(1f)
                                    .graphicsLayer {
                                        if (dragging) {
                                            translationX = drag.deltaX
                                            translationY = drag.deltaY
                                            scaleX = 1.04f
                                            scaleY = 1.04f
                                            shadowElevation = 12f
                                        }
                                    }
                                    .reorderableGridItem(
                                        id = c.id,
                                        busy = busy,
                                        state = drag,
                                        onMove = { from, to ->
                                            val current = buttonOrder.toMutableList()
                                            val fromIndex = current.indexOf(from)
                                            val toIndex = current.indexOf(to)
                                            if (fromIndex >= 0 && toIndex >= 0) {
                                                current.removeAt(fromIndex)
                                                current.add(toIndex, from)
                                                buttonOrder = current
                                            }
                                        },
                                        onDragEnd = {
                                            if (drag.dragId != null) saveControlOrder(ctx, buttonOrder)
                                            drag.dragId = null
                                            drag.deltaX = 0f
                                            drag.deltaY = 0f
                                            drag.bounds.clear()
                                            android.os.Handler(android.os.Looper.getMainLooper())
                                                .postDelayed({ drag.suppressClick = false }, 250)
                                        }
                                    )
                            ) {
                                if (drag.suppressClick) {
                                    drag.suppressClick = false
                                    return@SxGlyphCell
                                }
                                if (c.warn) pending = c else runCmd(c)
                            }
                        }
                        repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }

            Spacer(Modifier.height(14.dp))
            Box(Modifier.fillMaxWidth().height(1.dp).background(SxUi.InnerLine))
            Spacer(Modifier.height(12.dp))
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
            SwitchRow("离车自动关窗", ui.autoWindow) { v ->
                scope.launch {
                    if (!vm.setAutoWindow(ctx, v)) toast(ctx, "设置失败：未生效")
                    if (v && !CarApi.powerStatus(ctx).optBoolean("ignored", false)) {
                        CarApi.powerRequest(ctx)
                        toast(ctx, "关窗要在后台执行，请在弹窗里允许本应用忽略电池优化")
                    }
                }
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
                TextButton(
                    enabled = busy.isEmpty(),
                    onClick = { pending = null; runCmd(p) }
                ) { Text(if (busy.isNotEmpty()) "指令下发中" else "确认下发") }
            },
            dismissButton = {
                TextButton(onClick = { pending = null }) { Text("取消") }
            }
        )
    }
}
