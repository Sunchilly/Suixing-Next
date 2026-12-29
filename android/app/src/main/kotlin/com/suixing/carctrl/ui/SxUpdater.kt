package com.suixing.carctrl.ui

import com.suixing.carctrl.SxLog

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * 应用内更新：读取仓库里的 update/update.json → 比对 versionCode → 下载 APK 校验 sha256 → 交系统安装器。
 * 更新清单多源依次尝试（jsDelivr 优先，raw.githubusercontent 兜底），APK 走 GitHub Release 资产地址。
 */
object SxUpdater {
    /**
     * 星驭独立版本线使用本仓库 main 分支的 update/update.json 与 GitHub Release 资产，
     * 清单和 APK 均由正式发布流程回填，可启用启动静默检查与手动检查。
     */
    const val LINK_READY = true

    private const val TAG = "sxupdate"
    private const val OWNER = "Sunchilly"
    private const val REPO = "Suixing-Next"
    private const val PREFS = "sx_update"

    /** 无需登录、可公开读取的清单地址，任一可用即可（国内网络对境外域名常被重置，故带多家加速镜像） */
    val MANIFEST_URLS = listOf(
        // github.com 的 blob?raw=true 走网页路由回源，镜像层不做长缓存，发版后立刻可读
        "https://ghproxy.net/https://github.com/$OWNER/$REPO/blob/main/update/update.json?raw=true",
        "https://cdn.jsdelivr.net/gh/$OWNER/$REPO@main/update/update.json",
        "https://ghfast.top/https://raw.githubusercontent.com/$OWNER/$REPO/main/update/update.json",
        "https://gh-proxy.com/https://raw.githubusercontent.com/$OWNER/$REPO/main/update/update.json",
        "https://ghproxy.net/https://raw.githubusercontent.com/$OWNER/$REPO/main/update/update.json",
        "https://raw.githubusercontent.com/$OWNER/$REPO/main/update/update.json"
    )

    /** 安装包的加速前缀：直连失败时依次套用（GitHub Release 资产同样会被网络重置） */
    private val MIRRORS = listOf(
        "https://ghfast.top/",
        "https://gh-proxy.com/",
        "https://ghproxy.net/"
    )

    data class Info(
        val versionCode: Int,
        val versionName: String,
        val apkUrl: String,
        val sizeBytes: Long,
        val sha256: String,
        val notes: List<String>,
        val pageUrl: String
    )

    data class Result(val ok: Boolean, val info: Info?, val msg: String)

    fun currentCode(ctx: Context): Int = runCatching {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).let {
            @Suppress("DEPRECATION") it.versionCode
        }
    }.getOrDefault(0)

    fun currentName(ctx: Context): String = runCatching {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "-"
    }.getOrDefault("-")

    /**
     * 拉清单并解析；阻塞调用，请放在 IO 线程。
     * 多源并行、单源 3 秒超时：哪个源先给出「比本机新」的清单就直接用；
     * 若先回来的源显示没有新版本，再多等最多 1.2 秒确认没有更新的源——镜像缓存更新有延迟，
     * 不能让一份旧清单把新版本挡掉。
     */
    fun check(ctx: Context): Result {
        // 更新源未接入时按“无需更新”处理，避免“我的”页手动检查误报网络失败。
        if (!LINK_READY) return Result(true, null, "")
        val got = java.util.concurrent.LinkedBlockingQueue<Info>()
        val errs = java.util.Collections.synchronizedList(ArrayList<String>())
        val done = java.util.concurrent.atomic.AtomicInteger(0)
        for (u in MANIFEST_URLS) {
            Thread {
                try {
                    val info = parseInfo(httpGet(u, 3000))
                    SxLog.i(TAG, "check ok src=$u vc=${info.versionCode} name=${info.versionName}")
                    got.offer(info)
                } catch (e: Exception) {
                    errs.add(e.message ?: e.javaClass.simpleName)
                    SxLog.w(TAG, "check fail src=$u : ${e.message ?: e.javaClass.simpleName}")
                } finally {
                    done.incrementAndGet()
                }
            }.apply { isDaemon = true; name = "sx-update"; start() }
        }
        val now = currentCode(ctx)
        val deadline = System.currentTimeMillis() + 3500L   // 单源 3 秒，留 0.5 秒收尾
        val grace = System.currentTimeMillis() + 1200L      // 旧清单的确认窗口
        var best: Info? = null
        while (System.currentTimeMillis() < deadline) {
            val info = got.poll(100, java.util.concurrent.TimeUnit.MILLISECONDS)
            if (info != null) {
                val b = best
                if (b == null || info.versionCode > b.versionCode) best = info
            }
            val cur = best
            if (cur != null && cur.versionCode > now) return Result(true, cur, "")
            if (done.get() >= MANIFEST_URLS.size) break
            if (cur != null && System.currentTimeMillis() > grace) break
        }
        best?.let { return Result(true, it, "") }
        return Result(false, null, errs.firstOrNull() ?: "网络不可用")
    }

    private fun parseInfo(txt: String): Info {
        val j = JSONObject(txt)
        val vc = j.optInt("versionCode", 0)
        require(vc > 0) { "清单缺少 versionCode" }
        val notes = ArrayList<String>()
        val arr = j.optJSONArray("notes") ?: JSONArray()
        for (i in 0 until arr.length()) notes.add(arr.optString(i))
        return Info(
            versionCode = vc,
            versionName = j.optString("versionName", "v$vc"),
            apkUrl = j.optString("apkUrl", ""),
            sizeBytes = j.optLong("sizeBytes", 0L),
            sha256 = j.optString("sha256", "").lowercase(),
            notes = notes,
            pageUrl = j.optString("pageUrl", "https://github.com/$OWNER/$REPO/releases")
        )
    }

    fun isNewer(ctx: Context, info: Info): Boolean = info.versionCode > currentCode(ctx)

    /**
     * 下载到 cacheDir/updates/app.apk，严格校验大小与 sha256。
     * 已下好且校验通过直接复用；下到一半中断的残留留在 app.apk.part，下次带 Range 续传，39MB 不用从头再来。
     */
    fun download(ctx: Context, info: Info, onProgress: (Int) -> Unit): File {
        val dir = File(ctx.cacheDir, "updates").apply { mkdirs() }
        val out = File(dir, "app.apk")
        val part = File(dir, "app.apk.part")
        if (okFile(out, info)) {
            SxLog.i(TAG, "download reuse cache ${out.length()}")
            onProgress(100)
            return out
        }
        require(info.apkUrl.startsWith("https://") || info.apkUrl.startsWith("http://")) { "清单 apkUrl 非法" }
        val candidates = ArrayList<String>()
        candidates.add(info.apkUrl)
        for (m in MIRRORS) candidates.add(m + info.apkUrl)
        var lastErr: Exception? = null
        for (u in candidates) {
            try {
                fetchTo(u, part, info.sizeBytes, onProgress)
                verify(part, info)
                if (out.exists()) out.delete()
                if (!part.renameTo(out)) {
                    part.copyTo(out, overwrite = true)
                    part.delete()
                }
                SxLog.i(TAG, "download ok size=${out.length()} sha256=${info.sha256.ifEmpty { "skip" }}")
                onProgress(100)
                return out
            } catch (e: Exception) {
                lastErr = e
                SxLog.w(TAG, "download fail src=$u : ${e.message ?: e.javaClass.simpleName}")
                if (e is BadPayload) part.delete()   // 内容不对就别留着，免得下次续传出垃圾
            }
        }
        throw lastErr ?: IllegalStateException("下载失败")
    }

    /** 大小 / 摘要不符即视为废包 */
    private class BadPayload(msg: String) : Exception(msg)

    private fun verify(f: File, info: Info) {
        if (!f.exists() || f.length() <= 0) throw BadPayload("下载内容为空")
        if (info.sizeBytes > 0 && f.length() != info.sizeBytes) {
            throw BadPayload("大小不符 got=${f.length()} want=${info.sizeBytes}")
        }
        if (info.sha256.isNotEmpty()) {
            val got = sha256(f)
            if (got != info.sha256) throw BadPayload("校验不通过（sha256 不一致）")
        }
    }

    /** 缓存包可用：大小对得上、摘要对得上才算数，缺字段就按已知信息判 */
    private fun okFile(f: File, info: Info): Boolean {
        if (!f.exists() || f.length() <= 0) return false
        if (info.sizeBytes > 0 && f.length() != info.sizeBytes) {
            f.delete()
            return false
        }
        if (info.sha256.isNotEmpty() && sha256(f) != info.sha256) {
            f.delete()
            return false
        }
        return true
    }

    /** 单次抓取到 .part，已存在则从断点续传；不支持 Range 的服务端自动退回整包重下 */
    private fun fetchTo(url: String, part: File, sizeHint: Long, onProgress: (Int) -> Unit) {
        var have = if (part.exists()) part.length() else 0L
        if (sizeHint > 0 && have >= sizeHint) {
            part.delete()
            have = 0L
        }
        val conn = openFollowing(url, 30000, if (have > 0) have else -1L)
        try {
            if (have > 0 && conn.responseCode != 206) {
                SxLog.w(TAG, "server no range, restart from 0")
                have = 0L
            }
            val total = when {
                sizeHint > 0 -> sizeHint
                conn.contentLengthLong > 0 -> conn.contentLengthLong + have
                else -> 0L
            }
            conn.inputStream.use { ins ->
                FileOutputStream(part, have > 0).use { fos ->
                    val buf = ByteArray(256 * 1024)
                    var done = have
                    var lastPct = -1
                    while (true) {
                        val n = ins.read(buf)
                        if (n <= 0) break
                        fos.write(buf, 0, n)
                        done += n
                        if (total > 0) {
                            val pct = ((done * 100) / total).toInt().coerceIn(0, 100)
                            if (pct != lastPct) {
                                lastPct = pct
                                onProgress(pct)
                            }
                        }
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    /** 拉起系统安装器；未授予「安装未知应用」时先跳到授权页。返回是否已拉起安装器。 */
    fun install(ctx: Context, apk: File): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !ctx.packageManager.canRequestPackageInstalls()) {
            SxLog.i(TAG, "install need permission")
            runCatching {
                ctx.startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
            toast(ctx, "请允许「星驭」安装应用，然后回来再点一次更新")
            return false
        }
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", apk)
        val i = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        ctx.startActivity(i)
        SxLog.i(TAG, "install launch ${apk.absolutePath}")
        return true
    }

    fun markChecked(ctx: Context, code: Int) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong("lastCheckAt", System.currentTimeMillis())
            .putInt("lastSeenCode", code).apply()
    }

    fun lastCheckAt(ctx: Context): Long =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong("lastCheckAt", 0L)

    fun lastSeenCode(ctx: Context): Int =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("lastSeenCode", 0)

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { ins ->
            val buf = ByteArray(256 * 1024)
            while (true) {
                val n = ins.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        val sb = StringBuilder()
        for (b in md.digest()) sb.append(String.format("%02x", b))
        return sb.toString()
    }

    private fun httpGet(url: String, timeoutMs: Int): String {
        val c = openFollowing(url, timeoutMs)
        try {
            val code = c.responseCode
            if (code !in 200..299) throw IllegalStateException("HTTP $code")
            return c.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            c.disconnect()
        }
    }

    /** 手动跟随重定向（Release 资产会 302 到 CDN，跨域时默认不会自动跟随）；rangeFrom>0 时带上断点续传头 */
    private fun openFollowing(rawUrl: String, timeoutMs: Int, rangeFrom: Long = -1L): HttpURLConnection {
        var cur = rawUrl
        var hop = 0
        while (true) {
            val c = (URL(cur).openConnection() as HttpURLConnection).apply {
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "Suixing-Updater")
                setRequestProperty("Accept", "*/*")
                if (rangeFrom > 0) setRequestProperty("Range", "bytes=$rangeFrom-")
            }
            val code = c.responseCode
            if (code in 300..399 && hop < 5) {
                val loc = c.getHeaderField("Location")
                c.disconnect()
                if (loc.isNullOrEmpty()) throw IllegalStateException("重定向缺少 Location")
                cur = if (loc.startsWith("http")) loc else URL(URL(cur), loc).toString()
                hop++
                continue
            }
            if (code !in 200..299) {
                c.disconnect()
                throw IllegalStateException("HTTP $code")
            }
            return c
        }
    }
}

/** 更新提示弹窗：版本号 + 更新说明 + 下载进度，确认后直接拉起安装器 */
@Composable
fun SxUpdateDialog(
    info: SxUpdater.Info,
    currentCode: Int,
    onDismiss: () -> Unit,
    onInstalled: () -> Unit = {}
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var pct by remember { mutableStateOf(0) }
    var failed by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = {
            Text("发现新版本 " + info.versionName, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
        },
        text = {
            Column {
                Text(
                    "当前 " + SxUpdater.currentName(ctx) + "（" + currentCode + "） → " + info.versionName + "（" + info.versionCode + "）",
                    fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(8.dp))
                if (info.notes.isEmpty()) {
                    // 清单没带公告时也要说一句，不能只剩版本号干瞪着
                    Text("本次为常规更新，安装后即可使用", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface)
                    Spacer(Modifier.height(4.dp))
                }
                info.notes.take(8).forEach { line ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.Top) {
                        Text("· ", fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                        Text(line, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface)
                    }
                }
                if (info.sizeBytes > 0) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        String.format(java.util.Locale.CHINA, "安装包 %.1f MB", info.sizeBytes / 1048576.0),
                        fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (busy) {
                    Spacer(Modifier.height(12.dp))
                    LinearProgressIndicator(progress = { pct / 100f }, modifier = Modifier.fillMaxWidth())
                    Spacer(Modifier.height(6.dp))
                    Text("正在下载 $pct%", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (failed.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Text(failed, fontSize = 11.sp, color = SxTokens.statusAccent)
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy,
                onClick = {
                    busy = true
                    failed = ""
                    pct = 0
                    scope.launch {
                        try {
                            val apk = withContext(Dispatchers.IO) {
                                SxUpdater.download(ctx, info) { p -> pct = p }
                            }
                            val launched = SxUpdater.install(ctx, apk)
                            busy = false
                            if (launched) onInstalled()
                        } catch (e: Exception) {
                            busy = false
                            failed = "下载失败：" + (e.message ?: e.javaClass.simpleName)
                        }
                    }
                }
            ) { Text(if (busy) "下载中…" else "下载并安装") }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text("以后再说") } }
    )
}
