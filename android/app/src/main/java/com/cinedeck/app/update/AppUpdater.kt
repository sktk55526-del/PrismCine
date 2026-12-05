package com.cinedeck.app.update

import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.cinedeck.app.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

data class ReleaseUpdateInfo(
    val versionName: String,
    val versionCode: Int,
    val apkUrl: String,
    val notes: String,
    val hasUpdate: Boolean
)

/**
 * GitHub Releases / 自定义 version.json 云端 OTA 自动更新引擎：
 * - 支持直接填写 "用户名/仓库名"（自动查 GitHub Releases latest API）
 * - 也支持填写任意自定义 version.json 链接（兼容国内镜像/自建服务器）
 * - 支持带进度下载并通过 FileProvider 拉起系统安装器原地覆盖升级
 */
object AppUpdater {
    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    fun normalizeUpdateUrl(input: String): String {
        val raw = input.trim()
        if (raw.isEmpty()) return ""
        if (raw.startsWith("http://") || raw.startsWith("https://")) {
            // 如果用户直接贴了 GitHub 仓库主页链接 https://github.com/user/repo
            val ghRepo = Regex("""https?://github\.com/([^/]+)/([^/?#]+)""").find(raw)
            if (ghRepo != null && !raw.contains("/releases") && !raw.endsWith(".json")) {
                return "https://api.github.com/repos/${ghRepo.groupValues[1]}/${ghRepo.groupValues[2]}/releases/latest"
            }
            return raw
        }
        // 支持简写：owner/repo
        if (raw.contains("/") && !raw.contains(" ")) {
            val clean = raw.removePrefix("/").removeSuffix("/")
            return "https://api.github.com/repos/$clean/releases/latest"
        }
        return raw
    }

    suspend fun checkForUpdate(feedInput: String): Result<ReleaseUpdateInfo> = withContext(Dispatchers.IO) {
        val url = normalizeUpdateUrl(feedInput)
        if (url.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("请先填写 GitHub 仓库（如 用户名/PrismCine）或 version.json 链接"))
        }
        runCatching {
            val req = Request.Builder()
                .url(url)
                .header("Accept", "application/vnd.github+json, application/json")
                .header("User-Agent", "PrismCine/${BuildConfig.VERSION_NAME}")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IllegalStateException("检查更新失败 (HTTP ${resp.code})")
                }
                val root = JSONObject(resp.body?.string().orEmpty())
                // 兼容 GitHub Releases API 与自定义 version.json
                if (root.has("tag_name")) {
                    val tag = root.optString("tag_name").trim().removePrefix("v").removePrefix("V")
                    val notes = root.optString("body").ifBlank { "包含性能优化与体验升级" }
                    val assets = root.optJSONArray("assets")
                    var apkUrl = ""
                    if (assets != null) {
                        for (i in 0 until assets.length()) {
                            val asset = assets.optJSONObject(i) ?: continue
                            val name = asset.optString("name").lowercase()
                            if (name.endsWith(".apk")) {
                                apkUrl = asset.optString("browser_download_url")
                                break
                            }
                        }
                    }
                    if (apkUrl.isBlank()) {
                        throw IllegalStateException("该 Release 中未找到 .apk 安装包附件")
                    }
                    val newer = isNewerVersion(tag, BuildConfig.VERSION_NAME)
                    ReleaseUpdateInfo(
                        versionName = tag,
                        versionCode = BuildConfig.VERSION_CODE + if (newer) 1 else 0,
                        apkUrl = apkUrl,
                        notes = notes,
                        hasUpdate = newer
                    )
                } else {
                    val verName = root.optString("versionName").trim().removePrefix("v").removePrefix("V")
                    val verCode = root.optInt("versionCode", 0)
                    val apkUrl = root.optString("apkUrl").trim()
                    val notes = root.optString("notes").ifBlank { "包含性能优化与体验升级" }
                    if (apkUrl.isBlank()) {
                        throw IllegalStateException("version.json 缺少 apkUrl 字段")
                    }
                    val newer = (verCode > BuildConfig.VERSION_CODE) || isNewerVersion(verName, BuildConfig.VERSION_NAME)
                    ReleaseUpdateInfo(
                        versionName = verName.ifBlank { "v$verCode" },
                        versionCode = verCode,
                        apkUrl = apkUrl,
                        notes = notes,
                        hasUpdate = newer
                    )
                }
            }
        }
    }

    /**
     * 国内 GitHub 加速镜像列表（实测可用优先，最后自动回退直连，下载速度提升 5~20 倍）
     */
    private fun buildDownloadCandidates(rawUrl: String): List<String> {
        val u = rawUrl.trim()
        if (!u.startsWith("https://github.com/") && !u.startsWith("https://objects.githubusercontent.com/")) {
            return listOf(u)
        }
        return listOf(
            "https://ghfast.top/$u",
            "https://gh-proxy.com/$u",
            u
        )
    }

    suspend fun downloadApk(
        context: Context,
        apkUrl: String,
        onProgress: (Int) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val dir = File(context.cacheDir, "updates").apply { mkdirs() }
            val outFile = File(dir, "PrismCine-update.apk")
            val candidates = buildDownloadCandidates(apkUrl)
            var lastError: Throwable? = null

            for (candidateUrl in candidates) {
                if (outFile.exists()) outFile.delete()
                val attempt = runCatching {
                    val req = Request.Builder()
                        .url(candidateUrl)
                        .header("User-Agent", "PrismCine/${BuildConfig.VERSION_NAME}")
                        .build()

                    client.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
                        val contentType = resp.header("Content-Type").orEmpty().lowercase()
                        if (contentType.contains("text/html")) {
                            throw IllegalStateException("镜像返回网页而非安装包")
                        }
                        val body = resp.body ?: throw IllegalStateException("下载内容为空")
                        val total = body.contentLength()
                        var downloaded = 0L
                        body.byteStream().use { input ->
                            FileOutputStream(outFile).use { output ->
                                val buf = ByteArray(64 * 1024)
                                var n: Int
                                var lastPct = -1
                                while (input.read(buf).also { n = it } != -1) {
                                    output.write(buf, 0, n)
                                    downloaded += n
                                    if (total > 0) {
                                        val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                                        if (pct != lastPct) {
                                            lastPct = pct
                                            onProgress(pct)
                                        }
                                    }
                                }
                                output.flush()
                            }
                        }
                        if (total > 0 && outFile.length() != total) {
                            throw IllegalStateException("安装包下载不完整")
                        }
                    }
                    if (outFile.length() < 1_000_000L) {
                        throw IllegalStateException("下载的安装包异常偏小")
                    }
                    onProgress(100)
                    outFile
                }
                if (attempt.isSuccess) {
                    return@runCatching attempt.getOrThrow()
                }
                lastError = attempt.exceptionOrNull()
            }
            throw IllegalStateException("下载失败：${lastError?.message ?: "所有节点均不可用，请稍后重试"}")
        }
    }

    fun triggerSystemInstall(context: Context, apkFile: File): Result<Unit> = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
            val permIntent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                data = android.net.Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(permIntent)
            throw IllegalStateException("请先在系统弹窗中允许 PrismCine 安装未知来源应用，再点一次「立即更新」")
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(intent)
    }

    private fun isNewerVersion(remote: String, local: String): Boolean {
        val r = remote.split(".").map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
        val l = local.split(".").map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
        val max = maxOf(r.size, l.size)
        for (i in 0 until max) {
            val rv = r.getOrElse(i) { 0 }
            val lv = l.getOrElse(i) { 0 }
            if (rv != lv) return rv > lv
        }
        return false
    }
}
