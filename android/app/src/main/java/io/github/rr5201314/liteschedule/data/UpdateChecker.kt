package io.github.rr5201314.liteschedule.data

import android.content.Context
import io.github.rr5201314.liteschedule.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** 发现的新版本信息 */
data class UpdateInfo(
    val version: String,
    val tag: String,
    val notes: String,
    val releaseUrl: String,
    val apkUrl: String,
)

/**
 * 检测 GitHub Release 是否有新版本。
 * 走公开的 releases/latest 接口，不需要 token；未登录限额 60 次/小时，够用。
 */
object UpdateChecker {

    private const val OWNER = "rr5201314"
    private const val REPO = "lite-schedule"
    private const val UA = "LiteSchedule-Android"
    private const val WEB_URL = "https://github.com/$OWNER/$REPO/releases"

    // 国内直连 GitHub API 经常不通，先试 jsDelivr 上的 version.json（国内可直连），
    // 再退回 raw.githubusercontent.com，最后才用 GitHub API。
    private val MANIFEST_URLS = listOf(
        // @latest 指向最新 tag，发版后立即可见；@main 有 12 小时缓存，只做兜底
        "https://cdn.jsdelivr.net/gh/$OWNER/$REPO@latest/version.json",
        "https://fastly.jsdelivr.net/gh/$OWNER/$REPO@latest/version.json",
        "https://cdn.jsdelivr.net/gh/$OWNER/$REPO@main/version.json",
        "https://raw.githubusercontent.com/$OWNER/$REPO/main/version.json",
    )
    private const val API = "https://api.github.com/repos/$OWNER/$REPO/releases/latest"

    /** 自动检查间隔：6 小时 */
    private const val CHECK_INTERVAL_MS = 6 * 60 * 60 * 1000L

    fun currentVersion(): String = BuildConfig.VERSION_NAME

    fun releasesPage(): String = WEB_URL

    /**
     * 查一次。force=false 时 6 小时内不重复请求。
     * 返回 null 表示没有新版本、请求失败或被用户跳过。
     */
    suspend fun checkForUpdate(ctx: Context, force: Boolean = false): UpdateInfo? =
        withContext(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            if (!force && now - Store.getLastUpdateCheck(ctx) < CHECK_INTERVAL_MS) {
                return@withContext null
            }

            // 1) 先查 version.json（快、国内可用）
            val manifest = fetchManifest()
            if (manifest != null) {
                Store.setLastUpdateCheck(ctx, now)
                if (compareVersions(manifest.version, currentVersion()) <= 0) return@withContext null
                if (Store.getSkippedVersion(ctx) == manifest.version) return@withContext null
                return@withContext manifest
            }

            // 2) 清单拿不到再退回 GitHub API
            val json = runCatching { fetch(API) }.getOrNull() ?: return@withContext null
            Store.setLastUpdateCheck(ctx, now)

            val obj = runCatching { JSONObject(json) }.getOrNull() ?: return@withContext null
            val tag = obj.optString("tag_name").trim()
            val version = tag.removePrefix("v").removePrefix("V")
            if (version.isBlank()) return@withContext null

            if (compareVersions(version, currentVersion()) <= 0) return@withContext null
            if (Store.getSkippedVersion(ctx) == version) return@withContext null

            // 优先直接给 APK 资产链接，没有就退回 Release 页面
            var apkUrl = ""
            val assets = obj.optJSONArray("assets")
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val a = assets.optJSONObject(i) ?: continue
                    val name = a.optString("name")
                    if (name.endsWith(".apk", ignoreCase = true)) {
                        apkUrl = a.optString("browser_download_url")
                        break
                    }
                }
            }
            val releaseUrl = obj.optString("html_url").ifBlank { WEB_URL }

            UpdateInfo(
                version = version,
                tag = tag,
                notes = obj.optString("body", ""),
                releaseUrl = releaseUrl,
                apkUrl = apkUrl,
            )
        }

    /** 逐段比较版本号，a>b 返回正数 */
    fun compareVersions(a: String, b: String): Int {
        fun parts(s: String): List<Int> = s.split(".", "-", "+")
            .mapNotNull { seg -> seg.takeWhile { it.isDigit() }.toIntOrNull() }
        val pa = parts(a)
        val pb = parts(b)
        val n = maxOf(pa.size, pb.size)
        for (i in 0 until n) {
            val va = pa.getOrElse(i) { 0 }
            val vb = pb.getOrElse(i) { 0 }
            if (va != vb) return va - vb
        }
        return 0
    }

    /** 读仓库里的 version.json，返回 null 表示这几个地址都拿不到 */
    private fun fetchManifest(): UpdateInfo? {
        for (url in MANIFEST_URLS) {
            val text = runCatching { fetch(url) }.getOrNull() ?: continue
            val obj = runCatching { JSONObject(text) }.getOrNull() ?: continue
            val version = obj.optString("version").trim().removePrefix("v")
            if (version.isBlank()) continue
            return UpdateInfo(
                version = version,
                tag = obj.optString("tag").ifBlank { "v$version" },
                notes = obj.optString("notes", ""),
                releaseUrl = obj.optString("url").ifBlank { WEB_URL },
                apkUrl = obj.optString("apk", ""),
            )
        }
        return null
    }

    private fun fetch(url: String): String? = runCatching {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 6000
            readTimeout = 8000
            setRequestProperty("User-Agent", UA)
            setRequestProperty("Accept", "application/vnd.github+json")
        }
        try {
            if (conn.responseCode !in 200..299) return null
            conn.inputStream.use { it.bufferedReader(Charsets.UTF_8).readText() }
        } finally {
            conn.disconnect()
        }
    }.getOrNull()
}
