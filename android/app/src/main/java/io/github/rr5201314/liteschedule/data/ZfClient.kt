package io.github.rr5201314.liteschedule.data

import org.json.JSONObject
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** 正方教务 HTTP 客户端。只用 HttpURLConnection，不引第三方网络库。 */
object ZfClient {

    const val BASE = "https://jwglxt.gpnu.edu.cn"
    const val LOGIN_URL = "$BASE/sso/lyiotlogin"
    const val KB_PAGE = "/jwglxt/kbcx/xskbcx_cxXskbcxIndex.html?gnmkdm=N2151&layout=default"
    const val KB_API = "/jwglxt/kbcx/xskbcx_cxXsKb.html"
    const val RJC_API = "/jwglxt/kbcx/xskbcx_cxRjc.html"

    private const val UA =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36"

    fun get(cookie: String, path: String): String {
        val conn = open(cookie, path, method = "GET", body = null)
        return readAll(conn)
    }

    fun postForm(cookie: String, path: String, params: Map<String, String>): String {
        val body = params.entries.joinToString("&") {
            "${URLEncoder.encode(it.key, "UTF-8")}=${URLEncoder.encode(it.value, "UTF-8")}"
        }
        val conn = open(cookie, path, method = "POST", body = body)
        return readAll(conn)
    }

    private fun open(cookie: String, path: String, method: String, body: String?): HttpURLConnection {
        val url = URL(if (path.startsWith("http")) path else BASE + path)
        val conn = url.openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 15000
        conn.readTimeout = 20000
        conn.instanceFollowRedirects = false
        conn.setRequestProperty("Cookie", cookie)
        conn.setRequestProperty("User-Agent", UA)
        conn.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9")
        conn.setRequestProperty("Referer", "$BASE/jwglxt/xtgl/index_initMenu.html?jsdm=xs")
        if (body != null) {
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            conn.setRequestProperty("X-Requested-With", "XMLHttpRequest")
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        }
        return conn
    }

    private fun readAll(conn: HttpURLConnection): String {
        val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader(Charsets.UTF_8)?.use(BufferedReader::readText) ?: ""
        conn.disconnect()
        return text
    }

/** 登录态探测结果：valid=还有效，cookie=合并服务端 Set-Cookie 后的最新值 */
    data class SessionProbe(val valid: Boolean, val cookie: String)

    /**
     * 轻量探测登录态：GET 教务首页。
     * 30x 跳统一认证、或返回内容里出现登录字样，都算过期。
     * 网络异常时抛异常，由调用方当作“未知”处理，不要误判成过期。
     */
    fun probe(cookie: String): SessionProbe {
        val conn = open(cookie, "/jwglxt/xtgl/index_initMenu.html?jsdm=xs", "GET", null)
        val code = conn.responseCode
        val location = conn.getHeaderField("Location") ?: ""
        val setCookies = conn.headerFields?.get("Set-Cookie") ?: emptyList()
        val text = if (code in 200..299) {
            conn.inputStream.use { it.bufferedReader(Charsets.UTF_8).readText() }
        } else ""
        conn.disconnect()

        val merged = mergeCookies(cookie, setCookies)
        val redirected = code in 300..399
        val toLogin = location.contains("wengine-auth", true) || location.contains("login", true)
        val looksLoggedOut = text.contains("统一身份认证") || text.contains("请先登录")
        val valid = !redirected && !toLogin && !looksLoggedOut && text.isNotBlank()
        return SessionProbe(valid, merged)
    }

    /** 把服务端新下发的 Cookie 合并进旧串，保留未更新的键 */
    private fun mergeCookies(old: String, setCookies: List<String>): String {
        val map = LinkedHashMap<String, String>()
        old.split(";").forEach { part ->
            val kv = part.trim()
            val i = kv.indexOf('=')
            if (i > 0) map[kv.substring(0, i)] = kv.substring(i + 1)
        }
        setCookies.forEach { sc ->
            val first = sc.substringBefore(';')
            val i = first.indexOf('=')
            if (i > 0) map[first.substring(0, i)] = first.substring(i + 1)
        }
        return map.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }


    /** 课表页里的学年/学期选项，用来枚举历史学期 */
    fun parseTermOptions(page: String): List<Pair<String, String>> {
        fun options(name: String): List<String> {
            val block = Regex("<select name=\"$name\".*?</select>", RegexOption.DOT_MATCHES_ALL).find(page)?.value ?: return emptyList()
            return Regex("<option value=\"([^\"]+)\"").findAll(block).map { it.groupValues[1] }.toList()
        }
        val years = options("xnm")
        val terms = options("xqm").ifEmpty { listOf("3", "12", "16") }
        if (years.isEmpty()) return emptyList()
        return years.flatMap { y -> terms.map { t -> y to t } }
    }

    /** 拉某个学期的课表；该学期没课返回 null */
    fun fetchTimetableFor(
        cookie: String,
        xnm: String,
        xqm: String,
        periodsCache: MutableMap<String, List<Period>> = mutableMapOf(),
    ): Snapshot? {
        val json = postForm(cookie, KB_API, mapOf("xnm" to xnm, "xqm" to xqm, "kzlx" to "ck"))
        if (!json.trimStart().startsWith("{")) return null
        val obj = runCatching { JSONObject(json) }.getOrNull() ?: return null
        val list = obj.optJSONArray("kbList") ?: return null
        if (list.length() == 0) return null

        val periods = runCatching {
            val campusId = ZfParser.parseCampusId(json)
            if (campusId.isBlank()) return@runCatching emptyList()
            periodsCache.getOrPut(campusId) {
                val rjc = postForm(cookie, RJC_API, mapOf("xnm" to xnm, "xqm" to xqm, "xqh_id" to campusId))
                ZfParser.parsePeriods(rjc)
            }
        }.getOrDefault(emptyList())

        // 接口返回的 xsxx 里是当前学期，历史学期要强制改回来，否则存档会串学期
        return ZfParser.parseKb(json, periods).copy(xnm = xnm, xqm = xqm)
    }

    /** 一次完整同步：读当前学期 → 拉课表 → 拉作息时间 → 解析。失败抛异常，由调用方处理。 */
    fun fetchTimetable(cookie: String, term: Pair<String, String>? = null): Snapshot {
        val (xnm, xqm) = term ?: run {
            val page = get(cookie, KB_PAGE)
            require(page.contains("xnm")) { "登录态可能已失效" }
            ZfParser.parseCurrentTerm(page) ?: throw IllegalStateException("未能解析当前学年学期")
        }
        val json = postForm(cookie, KB_API, mapOf("xnm" to xnm, "xqm" to xqm, "kzlx" to "ck"))
        require(json.trimStart().startsWith("{")) { "课表接口返回异常: ${json.take(120)}" }

        // 作息时间拿不到不算失败，只是界面上没有具体钟点
        val periods = runCatching {
            val campusId = ZfParser.parseCampusId(json)
            if (campusId.isBlank()) return@runCatching emptyList()
            val rjc = postForm(cookie, RJC_API, mapOf("xnm" to xnm, "xqm" to xqm, "xqh_id" to campusId))
            ZfParser.parsePeriods(rjc)
        }.getOrDefault(emptyList())

        return ZfParser.parseKb(json, periods)
    }
}
