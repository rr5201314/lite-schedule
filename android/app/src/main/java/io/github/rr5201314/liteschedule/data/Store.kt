package io.github.rr5201314.liteschedule.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.LocalDate

/** 本地存储：登录态、课表快照、学期起始周 */
object Store {

    private const val PREF = "wakeup_lite"
    private const val KEY_COOKIE = "cookie"
    private const val KEY_WEEK1 = "week1_epoch_day"
    private const val KEY_WEEK1_TERM = "week1_term"
    private const val KEY_SESSION = "session_state"
    private const val KEY_UPDATE_CHECK = "update_last_check"
    private const val KEY_SKIP_VERSION = "update_skip_version"
    private const val SNAPSHOT = "timetable.json"
    private const val ARCHIVE = "semesters.json"
    private const val PREV = "timetable.prev.json"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    fun getCookie(ctx: Context): String? = prefs(ctx).getString(KEY_COOKIE, null)?.takeIf { it.isNotBlank() }

    fun setCookie(ctx: Context, cookie: String) {
        prefs(ctx).edit().putString(KEY_COOKIE, cookie).apply()
    }

    fun clearCookie(ctx: Context) {
        prefs(ctx).edit().remove(KEY_COOKIE).remove(KEY_SESSION).apply()
    }

    /** 登录态：alive / expired / unknown */
    fun getSessionState(ctx: Context): String = prefs(ctx).getString(KEY_SESSION, "unknown") ?: "unknown"

    fun setSessionState(ctx: Context, state: String) {
        prefs(ctx).edit().putString(KEY_SESSION, state).apply()
    }

    /** 上次检查更新的时间戳 */
    fun getLastUpdateCheck(ctx: Context): Long = prefs(ctx).getLong(KEY_UPDATE_CHECK, 0L)

    fun setLastUpdateCheck(ctx: Context, at: Long) {
        prefs(ctx).edit().putLong(KEY_UPDATE_CHECK, at).apply()
    }

    /** 用户点了「跳过此版本」的版本号 */
    fun getSkippedVersion(ctx: Context): String? = prefs(ctx).getString(KEY_SKIP_VERSION, null)

    fun setSkippedVersion(ctx: Context, version: String) {
        prefs(ctx).edit().putString(KEY_SKIP_VERSION, version).apply()
    }

    /** 第 1 周周一的 epochDay，未设置返回 0 */
    fun getWeek1(ctx: Context): Long = prefs(ctx).getLong(KEY_WEEK1, 0L)

    fun setWeek1(ctx: Context, epochDay: Long) {
        prefs(ctx).edit().putLong(KEY_WEEK1, epochDay).apply()
    }

    /** 这个第 1 周属于哪个学期，格式 xnm-xqm，例如 2026-3 */
    fun getWeek1Term(ctx: Context): String? = prefs(ctx).getString(KEY_WEEK1_TERM, null)

    fun setWeek1Term(ctx: Context, term: String) {
        prefs(ctx).edit().putString(KEY_WEEK1_TERM, term).apply()
    }

    /** 当前教学周，未设置起始周时返回 0（未知） */
    fun currentWeek(ctx: Context): Int {
        val w1 = getWeek1(ctx)
        if (w1 <= 0L) return 0
        val today = LocalDate.now().toEpochDay()
        val diff = today - w1
        if (diff < 0) return 0
        return (diff / 7).toInt() + 1
    }

    fun loadSnapshot(ctx: Context): Snapshot? = read(ctx, SNAPSHOT)

    /** 学期序号：第一学期 3 → 0，第二学期 12 → 1，第三学期 16 → 2 */
    fun termRank(xqm: String): Int = when (xqm) {
        "3" -> 0
        "12" -> 1
        "16" -> 2
        else -> 3
    }

    /** 学期比较器：学年降序，同学年按学期降序（第二学期排在第一学期前面） */
    private val termDescComparator =
        compareByDescending<Snapshot> { it.xnm.toIntOrNull() ?: 0 }
            .thenByDescending { termRank(it.xqm) }

    /** 历史学期存档：一个学期一条快照 */
    fun loadArchive(ctx: Context): List<Snapshot> {
        val f = File(ctx.filesDir, ARCHIVE)
        if (!f.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(f.readText())
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                runCatching { fromJson(o.toString()) }.getOrNull()
            }.sortedWith(termDescComparator)
        }.getOrDefault(emptyList())
    }

    /** 写入/更新某个学期的存档，同学期的旧数据会被替换 */
    fun upsertArchive(ctx: Context, snap: Snapshot) {
        val list = loadArchive(ctx).filterNot { it.xnm == snap.xnm && it.xqm == snap.xqm } + snap
        val sorted = list.sortedWith(termDescComparator)
        val arr = JSONArray()
        sorted.forEach { arr.put(JSONObject(toJson(it))) }
        File(ctx.filesDir, ARCHIVE).writeText(arr.toString())
    }

    fun termKey(xnm: String, xqm: String): String = "$xnm-$xqm"
    fun loadPrev(ctx: Context): Snapshot? = read(ctx, PREV)

    fun saveSnapshot(ctx: Context, snap: Snapshot) {
        val old = loadSnapshot(ctx)
        if (old != null) File(ctx.filesDir, PREV).writeText(toJson(old))
        File(ctx.filesDir, SNAPSHOT).writeText(toJson(snap))
    }

    private fun read(ctx: Context, name: String): Snapshot? {
        val f = File(ctx.filesDir, name)
        if (!f.exists()) return null
        return runCatching { fromJson(f.readText()) }.getOrNull()
    }

    private fun toJson(s: Snapshot): String {
        val arr = JSONArray()
        for (c in s.courses) {
            arr.put(
                JSONObject().apply {
                    put("name", c.name); put("teacher", c.teacher); put("room", c.room)
                    put("campus", c.campus); put("day", c.day)
                    put("sectionStart", c.sectionStart); put("sectionEnd", c.sectionEnd)
                    put("weekList", JSONArray(c.weekList))
                    put("weeksLabel", c.weeksLabel); put("type", c.type); put("credit", c.credit)
                    put("timeStart", c.timeStart); put("timeEnd", c.timeEnd)
                    put("teacherTitle", c.teacherTitle); put("courseNo", c.courseNo)
                    put("courseNature", c.courseNature); put("assessMode", c.assessMode)
                    put("examMode", c.examMode); put("teachMode", c.teachMode)
                    put("classInfo", c.classInfo); put("classCompose", c.classCompose)
                    put("students", c.students); put("totalHours", c.totalHours)
                    put("hourCompose", c.hourCompose); put("building", c.building)
                    put("siteType", c.siteType)
                }
            )
        }
        val periods = JSONArray()
        for (p in s.periods) {
            periods.put(
                JSONObject().apply {
                    put("section", p.section); put("start", p.start)
                    put("end", p.end); put("group", p.group)
                }
            )
        }
        return JSONObject().apply {
            put("fetchedAt", s.fetchedAt); put("studentName", s.studentName)
            put("studentId", s.studentId); put("className", s.className)
            put("xnm", s.xnm); put("xqm", s.xqm)
            put("periods", periods); put("courses", arr)
        }.toString()
    }

    private fun fromJson(text: String): Snapshot {
        val o = JSONObject(text)
        val arr = o.optJSONArray("courses") ?: JSONArray()
        val list = ArrayList<Course>(arr.length())
        for (i in 0 until arr.length()) {
            val c = arr.optJSONObject(i) ?: continue
            val weeksArr = c.optJSONArray("weekList") ?: JSONArray()
            val weeks = ArrayList<Int>(weeksArr.length())
            for (j in 0 until weeksArr.length()) weeks.add(weeksArr.optInt(j))
            list.add(
                Course(
                    name = c.optString("name"), teacher = c.optString("teacher"),
                    room = c.optString("room"), campus = c.optString("campus"),
                    day = c.optInt("day"), sectionStart = c.optInt("sectionStart"),
                    sectionEnd = c.optInt("sectionEnd"), weekList = weeks,
                    weeksLabel = c.optString("weeksLabel"), type = c.optString("type"),
                    credit = c.optString("credit"),
                    timeStart = c.optString("timeStart"), timeEnd = c.optString("timeEnd"),
                    teacherTitle = c.optString("teacherTitle"),
                    courseNo = c.optString("courseNo"),
                    courseNature = c.optString("courseNature"),
                    assessMode = c.optString("assessMode"),
                    examMode = c.optString("examMode"),
                    teachMode = c.optString("teachMode"),
                    classInfo = c.optString("classInfo"),
                    classCompose = c.optString("classCompose"),
                    students = c.optString("students"),
                    totalHours = c.optString("totalHours"),
                    hourCompose = c.optString("hourCompose"),
                    building = c.optString("building"),
                    siteType = c.optString("siteType"),
                )
            )
        }
        val periodsArr = o.optJSONArray("periods") ?: JSONArray()
        val periods = ArrayList<Period>(periodsArr.length())
        for (i in 0 until periodsArr.length()) {
            val p = periodsArr.optJSONObject(i) ?: continue
            periods.add(
                Period(
                    section = p.optInt("section"), start = p.optString("start"),
                    end = p.optString("end"), group = p.optString("group"),
                )
            )
        }
        return Snapshot(
            fetchedAt = o.optLong("fetchedAt"), studentName = o.optString("studentName"),
            studentId = o.optString("studentId"), className = o.optString("className"),
            xnm = o.optString("xnm"), xqm = o.optString("xqm"),
            periods = periods, courses = list,
        )
    }
}
