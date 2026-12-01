package io.github.rr5201314.liteschedule.data

import org.json.JSONArray
import org.json.JSONObject

/**
 * 正方课表 JSON 解析。逻辑与电脑端 parser/zf-courses.mjs 保持一致，
 * 两边改动要同步，否则桌面端和 app 的变更判定会不一致。
 */
object ZfParser {

    /** 周次表达式 → 周次集合，支持 第13周 / 1-16周 / 1-4周,6-16周 / 5-7周(单) */
    fun parseWeeks(expr: String): List<Int> {
        if (expr.isBlank()) return emptyList()
        var parity = 0 // 0=全部 1=单 2=双
        if (expr.contains("(单)")) parity = 1 else if (expr.contains("(双)")) parity = 2

        val cleaned = expr.replace("(单)", "").replace("(双)", "").replace("周", "")
        val set = sortedSetOf<Int>()
        for (part in cleaned.split(",", "，")) {
            val seg = part.trim()
            if (seg.isEmpty()) continue
            val range = Regex("^第?(\\d+)\\s*-\\s*(\\d+)$").find(seg)
            val single = Regex("^第?(\\d+)$").find(seg)
            when {
                range != null -> {
                    val a = range.groupValues[1].toInt()
                    val b = range.groupValues[2].toInt()
                    for (w in a..b) set.add(w)
                }
                single != null -> set.add(single.groupValues[1].toInt())
            }
        }
        return when (parity) {
            1 -> set.filter { it % 2 == 1 }
            2 -> set.filter { it % 2 == 0 }
            else -> set.toList()
        }
    }

    fun parseSections(jcs: String): Pair<Int, Int> {
        val range = Regex("^(\\d+)\\s*-\\s*(\\d+)$").find(jcs.trim())
        if (range != null) return range.groupValues[1].toInt() to range.groupValues[2].toInt()
        val single = Regex("^(\\d+)$").find(jcs.trim())
        if (single != null) {
            val n = single.groupValues[1].toInt()
            return n to n
        }
        return 0 to 0
    }

    fun parseKb(json: String, periods: List<Period> = emptyList()): Snapshot {
        val root = JSONObject(json)
        val xsxx = root.optJSONObject("xsxx") ?: JSONObject()
        val list = root.optJSONArray("kbList") ?: JSONArray()
        val bySection = periods.associateBy { it.section }

        val courses = ArrayList<Course>(list.length())
        for (i in 0 until list.length()) {
            val o = list.optJSONObject(i) ?: continue
            val zcd = o.optString("zcd", "")
            val (start, end) = parseSections(o.optString("jcs", o.optString("jc", "")))
            courses.add(
                Course(
                    name = o.optString("kcmc", "").trim(),
                    teacher = o.optString("xm", "").trim(),
                    room = o.optString("cdmc", "").trim(),
                    campus = o.optString("xqmc", "").trim(),
                    day = o.optString("xqj", "0").toIntOrNull() ?: 0,
                    sectionStart = start,
                    sectionEnd = end,
                    weekList = parseWeeks(zcd),
                    weeksLabel = zcd,
                    type = o.optString("kclbmc", o.optString("kclb", "")),
                    credit = o.optString("xf", ""),
                    timeStart = bySection[start]?.start ?: "",
                    timeEnd = bySection[end]?.end ?: "",
                    teacherTitle = o.optString("zcmc", "").trim(),
                    courseNo = o.optString("kch", "").trim(),
                    courseNature = o.optString("kcxz", "").trim(),
                    assessMode = o.optString("khfsmc", "").trim(),
                    examMode = o.optString("ksfsmc", "").trim(),
                    teachMode = o.optString("skfsmc", "").trim(),
                    classInfo = o.optString("jxbmc", "").trim(),
                    classCompose = o.optString("jxbzc", "").trim(),
                    students = o.optString("xkrs", "").trim(),
                    totalHours = o.optString("kczxs", o.optString("zxs", "")).trim(),
                    hourCompose = o.optString("kcxszc", "").trim(),
                    building = o.optString("lh", "").trim(),
                    siteType = o.optString("cdlbmc", "").trim(),
                )
            )
        }

        return Snapshot(
            fetchedAt = System.currentTimeMillis(),
            studentName = xsxx.optString("XM", ""),
            studentId = xsxx.optString("XH", ""),
            className = xsxx.optString("BJMC", ""),
            xnm = xsxx.optString("XNM", "").ifEmpty { root.optString("xnm", "") },
            xqm = xsxx.optString("XQM", "").ifEmpty { root.optString("xqm", "") },
            periods = periods,
            courses = courses.sortedWith(compareBy({ it.day }, { it.sectionStart }, { it.name })),
        )
    }

    /** 校区 id，作息时间接口要用 */
    fun parseCampusId(json: String): String {
        val root = JSONObject(json)
        return root.optJSONArray("kbList")?.optJSONObject(0)?.optString("xqh_id", "") ?: ""
    }

    /** 节次作息时间 > [{jcmc:"1", qssj:"08:30", jssj:"09:10", rsdmc:"上午"}] */
    fun parsePeriods(json: String): List<Period> {
        val arr = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
        val list = ArrayList<Period>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val section = o.optString("jcmc", "0").toIntOrNull() ?: 0
            if (section <= 0) continue
            list.add(
                Period(
                    section = section,
                    start = o.optString("qssj", ""),
                    end = o.optString("jssj", ""),
                    group = o.optString("rsdmc", ""),
                )
            )
        }
        return list.sortedBy { it.section }
    }

    /** 课表首页里已经选好的当前学年学期 */
    fun parseCurrentTerm(html: String): Pair<String, String>? {
        val xnm = Regex("<option value=\"(\\d{4})\" selected=\"selected\">").find(html)?.groupValues?.get(1)
        val xqm = Regex("<select name=\"xqm\"[\\s\\S]*?<option value=\"(\\d+)\" selected=\"selected\">")
            .find(html)?.groupValues?.get(1)
        if (xnm == null || xqm == null) return null
        return xnm to xqm
    }
}
