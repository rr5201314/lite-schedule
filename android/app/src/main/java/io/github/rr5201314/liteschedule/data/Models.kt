package io.github.rr5201314.liteschedule.data

/** 一节课的作息时间，来自正方 xskbcx_cxRjc.html */
data class Period(
    val section: Int,
    val start: String,
    val end: String,
    val group: String,
)

/** 一门课在课表里的一次排课（同一门课可能有多条，例如单周/双周、不同教室） */
data class Course(
    val name: String,
    val teacher: String,
    val room: String,
    val campus: String,
    val day: Int,            // 1=周一 ... 7=周日
    val sectionStart: Int,
    val sectionEnd: Int,
    val weekList: List<Int>,
    val weeksLabel: String,
    val type: String,
    val credit: String,
    val timeStart: String = "",
    val timeEnd: String = "",
    // 详情页用的教务原始信息
    val teacherTitle: String = "",   // 职称，如 副教授
    val courseNo: String = "",       // 课程号
    val courseNature: String = "",   // 课程性质，如 专选
    val assessMode: String = "",     // 考核方式，如 考查
    val examMode: String = "",       // 考试方式，如 未安排
    val teachMode: String = "",      // 上课方式，如 面授讲课
    val classInfo: String = "",      // 教学班名称
    val classCompose: String = "",   // 教学班组成
    val students: String = "",       // 选课人数
    val totalHours: String = "",     // 总学时
    val hourCompose: String = "",    // 学时组成，如 实践:48
    val building: String = "",       // 楼栋
    val siteType: String = "",       // 场地类别，如 实验室
) {
    val sig: String
        get() = listOf(name, teacher, day, sectionStart, sectionEnd, room, weeksLabel).joinToString("|")

    val timeLabel: String
        get() = if (timeStart.isNotBlank() && timeEnd.isNotBlank()) "$timeStart-$timeEnd" else ""

    fun activeIn(week: Int): Boolean = week > 0 && weekList.contains(week)
}

data class Snapshot(
    val fetchedAt: Long = 0L,
    val studentName: String = "",
    val studentId: String = "",
    val className: String = "",
    val xnm: String = "",
    val xqm: String = "",
    val periods: List<Period> = emptyList(),
    val courses: List<Course> = emptyList(),
) {
    val semesterLabel: String
        get() {
            val y = xnm.toIntOrNull() ?: return ""
            val term = when (xqm) {
                "3" -> "第一学期"
                "12" -> "第二学期"
                "16" -> "第三学期"
                else -> "第${xqm}学期"
            }
            return "$y-${y + 1} $term"
        }

    fun periodOf(section: Int): Period? = periods.firstOrNull { it.section == section }

    val maxSection: Int
        get() = maxOf(
            periods.size,
            courses.maxOfOrNull { it.sectionEnd } ?: 0,
            1,
        )
}
