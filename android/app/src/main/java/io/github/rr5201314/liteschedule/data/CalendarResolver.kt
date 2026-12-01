package io.github.rr5201314.liteschedule.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.nio.charset.CodingErrorAction
import java.time.DayOfWeek
import java.time.LocalDate

/**
 * 从教务部公开通知里找出本学期“正式上课时间”，据此推出第 1 周周一。
 *
 * 依据：教务处《关于做好我校XXXX年秋季/春季学期期初教学工作的通知》正文会写
 * “2023级、2024级、2025级全日制本科学生正式上课时间为9月7日（星期一）”。
 * 第一学期取该年的日期，第二学期取次年。
 *
 * 拿不到时返回 null，界面仍可手动校准。
 */
object CalendarResolver {

    private const val LIST_URL = "https://jwc.gpnu.edu.cn/jwxx/tzgg.htm"
    private const val PAGE_URL_PREFIX = "https://jwc.gpnu.edu.cn/jwxx/tzgg/"
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36"

    data class Result(
        val week1EpochDay: Long,
        val startDate: LocalDate,
        val noticeUrl: String,
    )

    suspend fun resolve(xnm: String, xqm: String): Result? = withContext(Dispatchers.IO) {
        val year = xnm.toIntOrNull() ?: return@withContext null
        val isSpring = xqm == "12"
        val termName = if (isSpring) "春季学期" else "秋季学期"
        val targetYear = if (isSpring) year + 1 else year

        val noticeUrl = findNotice(termName, targetYear) ?: return@withContext null
        val body = fetch(noticeUrl) ?: return@withContext null
        val text = stripHtml(body)

        val pattern = Regex("正式上课时间为\\s*(\\d{1,2})\\s*月\\s*(\\d{1,2})\\s*日")
        val match = pattern.find(text) ?: return@withContext null
        val month = match.groupValues[1].toIntOrNull() ?: return@withContext null
        val day = match.groupValues[2].toIntOrNull() ?: return@withContext null

        val start = runCatching { LocalDate.of(targetYear, month, day) }.getOrNull()
            ?: return@withContext null
        val monday = start.with(DayOfWeek.MONDAY)
        Result(monday.toEpochDay(), start, noticeUrl)
    }

    /** 在通知列表里翻页找“期初教学工作”通知 */
    private fun findNotice(termName: String, year: Int): String? {
        val firstPage = fetch(LIST_URL) ?: return null
        findInPage(firstPage, termName, year)?.let { return it }

        val maxPage = Regex("tzgg/(\\d+)\\.htm").findAll(firstPage)
            .mapNotNull { it.groupValues[1].toIntOrNull() }
            .maxOrNull() ?: return null

        // 从最新往后翻，最多 12 页（每页约 3 周的通知，足够覆盖开学季）
        for (offset in 1..12) {
            val page = maxPage - offset + 1
            if (page <= 0) break
            val html = fetch("$PAGE_URL_PREFIX$page.htm") ?: continue
            findInPage(html, termName, year)?.let { return it }
            // 已经翻到这个学期之前很多了，就没必要再往前
            val dates = Regex("<span>(20\\d{2}/\\d{2}/\\d{2})</span>").findAll(html)
                .mapNotNull { runCatching { LocalDate.parse(it.groupValues[1].replace('/', '-')) }.getOrNull() }
                .toList()
            if (dates.isNotEmpty() && dates.min().year < year) break
        }
        return null
    }

    private fun findInPage(html: String, termName: String, year: Int): String? {
        val items = Regex(
            "<a href=\"([^\"]*info/[^\"]+)\">([^<]{4,80})</a><span>(20\\d{2}/\\d{2}/\\d{2})</span>"
        ).findAll(html)
        for (m in items) {
            val title = m.groupValues[2].trim()
            if (!title.contains("期初教学工作") || !title.contains(termName)) continue
            val date = m.groupValues[3]
            if (!date.startsWith(year.toString())) continue
            return resolveUrl(LIST_URL, m.groupValues[1])
        }
        return null
    }

    private fun resolveUrl(base: String, href: String): String =
        runCatching { URI(base).resolve(href).toString() }.getOrDefault(href)

    private fun fetch(url: String): String? {
        return runCatching {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 12000
                readTimeout = 15000
                setRequestProperty("User-Agent", UA)
                setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9")
            }
            try {
                android.util.Log.i("CampusNet", "Calendar GET $url -> ${conn.responseCode}")
                if (conn.responseCode !in 200..299) return null
                val bytes = conn.inputStream.use { it.readBytes() }.let { maybeGunzip(it) }
                decode(bytes)
            } finally {
                conn.disconnect()
            }
        }.onFailure { android.util.Log.w("CampusNet", "Calendar fetch $url failed: ${it.message}") }.getOrNull()
    }

    /** 学校站点部分是 GBK，先按 UTF-8 严格解码，失败再退回 GB18030 */
    /** 学校站点会强制 gzip，Java 不会自动解压 */
    private fun maybeGunzip(bytes: ByteArray): ByteArray {
        if (bytes.size < 2 || bytes[0] != 0x1f.toByte() || bytes[1] != 0x8b.toByte()) return bytes
        return runCatching {
            java.util.zip.GZIPInputStream(java.io.ByteArrayInputStream(bytes)).use { it.readBytes() }
        }.getOrDefault(bytes)
    }
    private fun decode(bytes: ByteArray): String {
        return try {
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            decoder.decode(java.nio.ByteBuffer.wrap(bytes)).toString()
        } catch (e: java.nio.charset.CharacterCodingException) {
            String(bytes, charset("GB18030"))
        }
    }

    private fun stripHtml(html: String): String = html
        .replace(Regex("<script[\\s\\S]*?</script>", RegexOption.IGNORE_CASE), " ")
        .replace(Regex("<style[\\s\\S]*?</style>", RegexOption.IGNORE_CASE), " ")
        .replace(Regex("<[^>]+>"), " ")
        .replace("&nbsp;", " ")
        .replace(Regex("\\s+"), " ")

    private object CharsetHolder {
        val gb18030 = charset("GB18030")
        val utf8Strict = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
    }
}
