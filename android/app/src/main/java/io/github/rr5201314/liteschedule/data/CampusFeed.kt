package io.github.rr5201314.liteschedule.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.CodingErrorAction
import java.time.LocalDate

/**
 * 学校官网信息：多个栏目的通知/资讯合并 + 常用入口。
 * 只抓公开列表页，不需要登录态。
 */
object CampusFeed {

    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36"
    private const val CACHE_FILE = "notices.json"

    data class Notice(
        val title: String,
        val date: String,
        val url: String,
        val source: String,
        val excerpt: String = "",
    )

    data class PortalLink(val name: String, val url: String, val note: String = "")

    private enum class Kind { LIST, NEWS }

    private data class Source(val name: String, val url: String, val kind: Kind = Kind.LIST)

    /** 合并展示的来源，都是公开页面 */
    val sources: List<String> = listOf("教务部", "校通知", "团委", "继教", "自考", "要闻")

    private val SOURCES = listOf(
        // 考试安排、竞赛报名、调停课多在教务部通知
        Source("教务部", "https://jwc.gpnu.edu.cn/jwxx/tzgg.htm"),
        // 学校层面的通知公告
        Source("校通知", "https://www.gpnu.edu.cn/index/tzgg.htm"),
        // 挑战杯、志愿服务、第二课堂等
        Source("团委", "https://tw.gpnu.edu.cn/tzgg.htm"),
        // 学历继续教育：期末考试、教师资格、普通话等证书类
        Source("继教", "https://jxjy.gpnu.edu.cn/crjy/tztg.htm"),
        // 自学考试相关考试安排
        Source("自考", "https://jxjy.gpnu.edu.cn/zxks/tzgg.htm"),
        // 学校要闻：列表页不带日期，逐条抓正文取发布时间
        Source("要闻", "https://news.gpnu.edu.cn", Kind.NEWS),
    )

    /** 已验证可访问的官方入口 */
    val links: List<PortalLink> = listOf(
        PortalLink("教务系统", "https://jwglxt.gpnu.edu.cn/sso/lyiotlogin", "查课表、成绩、选课、考试安排"),
        PortalLink("美育平台", "https://gpnuaec.mh.chaoxing.com/entry/", "美育课程在线学习与考核"),
        PortalLink("教务部", "https://jwc.gpnu.edu.cn", "通知公告、校历、正式课表"),
        PortalLink("图书馆", "https://tsg.gpnu.edu.cn", "借阅查询、数据库、研讨间预约"),
        PortalLink("团委", "https://tw.gpnu.edu.cn", "第二课堂、社团活动、素拓学分"),
        PortalLink("校园邮箱", "https://mail.gpnu.edu.cn", "学校邮箱，通知常发这里"),
        PortalLink("办公网", "https://oa.gpnu.edu.cn", "校内公文与办公系统"),
        PortalLink("学校主页", "https://www.gpnu.edu.cn", "学校新闻与院系导航"),
    )

    fun loadCached(ctx: Context): List<Notice> {
        val f = File(ctx.filesDir, CACHE_FILE)
        if (!f.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(f.readText())
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                Notice(
                    title = o.optString("title"),
                    date = o.optString("date"),
                    url = o.optString("url"),
                    source = o.optString("source", "校园网"),
                    excerpt = o.optString("excerpt", ""),
                )
            }
        }.getOrDefault(emptyList())
    }

    suspend fun fetchNotices(ctx: Context, limitPerSource: Int = 15): List<Notice> =
        withContext(Dispatchers.IO) {
            val merged = ArrayList<Notice>()
            for (s in SOURCES) {
                val html = fetch(s.url)
                if (html == null) {
                    android.util.Log.w("CampusNet", "source ${s.name} fetch failed")
                    continue
                }
                when (s.kind) {
                    Kind.LIST -> merged.addAll(parseList(html, s).take(limitPerSource))
                    // 要闻列表没有日期，逐条抓正文取发布时间（并发）
                    Kind.NEWS -> merged.addAll(fetchNewsWithDates(html, s, 8))
                }
            }
            if (merged.isEmpty()) return@withContext loadCached(ctx)

            val sorted = merged
                .distinctBy { it.url }
                .sortedWith(compareByDescending<Notice> { it.date.isNotBlank() }.thenByDescending { it.date })
                .take(100)

            runCatching {
                val arr = JSONArray()
                sorted.forEach {
                    arr.put(JSONObject().apply {
                        put("title", it.title)
                        put("date", it.date)
                        put("url", it.url)
                        put("source", it.source)
                        put("excerpt", it.excerpt)
                    })
                }
                File(ctx.filesDir, CACHE_FILE).writeText(arr.toString())
            }
            sorted
        }

    /** 要闻：列表项没日期，抓正文取发布时间 */
    private suspend fun fetchNewsWithDates(html: String, source: Source, limit: Int): List<Notice> =
        coroutineScope {
            parseList(html, source).take(limit).map { n ->
                async(Dispatchers.IO) {
                    if (n.date.isNotBlank()) return@async n
                    val page = fetch(n.url)
                    n.copy(date = page?.let { extractPublishDate(it) } ?: "")
                }
            }.map { it.await() }
        }

    private fun extractPublishDate(html: String): String {
        val m = Regex("(20\\d{2})[-/年](\\d{1,2})[-/月](\\d{1,2})").find(html) ?: return ""
        return "%04d/%02d/%02d".format(
            m.groupValues[1].toInt(),
            m.groupValues[2].toInt(),
            m.groupValues[3].toInt()
        )
    }
    /** 通用列表解析：找 info/ 详情链接，附近取日期，能拿到摘要就一起取 */
    private fun parseList(html: String, source: Source): List<Notice> {
        val anchorRx = Regex(
            "<a[^>]+href=\"([^\"]*info/[^\"]+)\"([^>]*)>([\\s\\S]{0,400}?)</a>",
            RegexOption.IGNORE_CASE
        )
        val dateRx = Regex("(20\\d{2})[-/](\\d{1,2})[-/](\\d{1,2})")
        val pRx = Regex("<p[^>]*>([\\s\\S]{10,300}?)</p>", RegexOption.IGNORE_CASE)
        val result = ArrayList<Notice>()

        for (m in anchorRx.findAll(html)) {
            val href = m.groupValues[1]
            val attrs = m.groupValues[2]
            val inner = m.groupValues[3]
            val titleAttr = Regex("title=\"([^\"]{4,120})\"").find(attrs)?.groupValues?.get(1)
            val title = (titleAttr ?: inner.replace(Regex("<[^>]+>"), " "))
                .replace(Regex("\\s+"), " ")
                .trim()
            if (title.length < 4) continue

            // 日期：优先取锚点后 400 字符内的，取不到再看前面 200 字符
            val after = html.substring(m.range.last + 1, minOf(html.length, m.range.last + 401))
            val before = html.substring(maxOf(0, m.range.first - 200), m.range.first)
            val dateMatch = dateRx.find(after) ?: dateRx.find(before)
            val date = if (dateMatch != null) {
                "%04d/%02d/%02d".format(
                    dateMatch.groupValues[1].toInt(),
                    dateMatch.groupValues[2].toInt(),
                    dateMatch.groupValues[3].toInt()
                )
            } else ""

            // 摘要：锚点后紧跟的 <p>（团委那种列表有）
            val excerpt = pRx.find(after)?.groupValues?.get(1)
                ?.replace(Regex("<[^>]+>"), "")
                ?.replace(Regex("\\s+"), " ")
                ?.trim()
                ?.take(120)
                ?: ""

            // 列表页是 xxx.htm 时，基准必须保留文件名：../info/a.htm 才能解析成 /info/a.htm；
            // 只有「主机根路径」（如 https://news.gpnu.edu.cn）才补斜杠当目录用
            val base = when {
                source.url.endsWith("/") -> source.url
                source.url.endsWith(".htm") || source.url.endsWith(".html") || source.url.endsWith(".jsp") -> source.url
                else -> source.url + "/"
            }
            val url = runCatching { java.net.URI(base).resolve(href).toString() }
                .getOrDefault(href)
            result.add(Notice(title, date, url, source.name, excerpt))
        }
        return result
    }

    private fun fetch(url: String): String? = runCatching {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 12000
            readTimeout = 15000
            setRequestProperty("User-Agent", UA)
            setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9")
        }
        try {
            android.util.Log.i("CampusNet", "Feed GET $url -> ${conn.responseCode}")
            if (conn.responseCode !in 200..299) return null
            decode(conn.inputStream.use { it.readBytes() }.let { maybeGunzip(it) })
        } finally {
            conn.disconnect()
        }
    }.onFailure {
        android.util.Log.w("CampusNet", "Feed fetch $url failed: ${it.message}")
    }.getOrNull()

    /** 学校站点会强制 gzip，Java 不会自动解压 */
    private fun maybeGunzip(bytes: ByteArray): ByteArray {
        if (bytes.size < 2 || bytes[0] != 0x1f.toByte() || bytes[1] != 0x8b.toByte()) return bytes
        return runCatching {
            java.util.zip.GZIPInputStream(java.io.ByteArrayInputStream(bytes)).use { it.readBytes() }
        }.getOrDefault(bytes)
    }

    private fun decode(bytes: ByteArray): String = try {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        decoder.decode(java.nio.ByteBuffer.wrap(bytes)).toString()
    } catch (e: java.nio.charset.CharacterCodingException) {
        String(bytes, charset("GB18030"))
    }

    /** 相对时间提示，例如“今天”“昨天”“3 天前” */
    fun relativeDate(date: String): String {
        if (date.isBlank()) return ""
        val d = runCatching { LocalDate.parse(date.replace('/', '-')) }.getOrNull() ?: return date
        val days = java.time.temporal.ChronoUnit.DAYS.between(d, LocalDate.now())
        return when {
            days == 0L -> "今天"
            days == 1L -> "昨天"
            days in 2..6 -> "${days} 天前"
            else -> date.substring(5)
        }
    }
}
