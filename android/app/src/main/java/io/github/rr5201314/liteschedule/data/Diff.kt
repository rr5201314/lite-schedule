package io.github.rr5201314.liteschedule.data

/** 一次同步的变更结果，文案直接给通知和界面用 */
data class Change(val kind: String, val text: String)

object Diff {

    private val WEEKDAY = arrayOf("", "周一", "周二", "周三", "周四", "周五", "周六", "周日")

    private fun describe(c: Course): String {
        val time = if (c.timeLabel.isNotBlank()) " ${c.timeLabel}" else ""
        return "${WEEKDAY.getOrElse(c.day) { "${c.day}" }} 第${c.sectionStart}-${c.sectionEnd}节${time} ${c.name}" +
            " | ${c.teacher.ifBlank { "待定" }} | ${c.room.ifBlank { "待定" }} | ${c.weeksLabel.ifBlank { "周次未知" }}"
    }

    fun compute(prev: Snapshot?, next: Snapshot): List<Change> {
        if (prev == null) return emptyList()
        val prevMap = prev.courses.associateBy { it.sig }
        val nextMap = next.courses.associateBy { it.sig }

        val added = next.courses.filter { it.sig !in prevMap }
        val removed = prev.courses.filter { it.sig !in nextMap }

        val changes = ArrayList<Change>()
        val matchedRemoved = HashSet<String>()
        val matchedAdded = HashSet<String>()

        for (a in added) {
            val old = removed.firstOrNull {
                it.sig !in matchedRemoved && it.name == a.name && it.teacher == a.teacher
            } ?: continue
            val fields = ArrayList<String>()
            if (old.day != a.day) fields.add("星期 ${old.day} → ${a.day}")
            if (old.sectionStart != a.sectionStart || old.sectionEnd != a.sectionEnd) {
                fields.add("节次 ${old.sectionStart}-${old.sectionEnd} → ${a.sectionStart}-${a.sectionEnd}")
            }
            if (old.room != a.room) fields.add("地点 ${old.room.ifBlank { "待定" }} → ${a.room.ifBlank { "待定" }}")
            if (old.weeksLabel != a.weeksLabel) fields.add("周次 ${old.weeksLabel} → ${a.weeksLabel}")
            if (fields.isEmpty()) continue
            matchedRemoved.add(old.sig)
            matchedAdded.add(a.sig)
            changes.add(Change("changed", "改课 ${a.name}: ${fields.joinToString("；")}"))
        }

        for (c in added) if (c.sig !in matchedAdded) changes.add(Change("added", "新增 ${describe(c)}"))
        for (c in removed) if (c.sig !in matchedRemoved) changes.add(Change("removed", "取消 ${describe(c)}"))
        return changes
    }

    /** 今天（或指定星期）要上的课，按节次排序；week=0 时不做周次过滤 */
    fun coursesOn(snapshot: Snapshot, day: Int, week: Int): List<Course> =
        snapshot.courses.filter { it.day == day && (week <= 0 || it.activeIn(week)) }
            .sortedBy { it.sectionStart }
}
