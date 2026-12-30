package li.lyc.lzuapp.ui.schedule

import li.lyc.lzuapp.data.db.CourseEntity
import li.lyc.lzuapp.data.db.ScheduleExamEntity
import li.lyc.lzuapp.ui.exam.parseExamDate
import li.lyc.lzuapp.ui.exam.parseExamTime
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import kotlin.math.abs

/** 节次槽位总数 */
internal const val SLOT_COUNT = 14

/** 课表 14 槽节次起止时间，与 ScheduleScreen 左侧标签列同源 */
internal val SECTION_TIMES = listOf(
    "08:30-09:15", "09:25-10:10", "10:30-11:15", "11:25-12:10",
    "12:20-13:15", "13:25-14:20",
    "14:30-15:15", "15:25-16:10", "16:30-17:15", "17:25-18:10",
    "19:00-19:45", "19:55-20:40", "20:50-21:35", "21:45-22:30",
)

/**
 * 解析 14 位节次掩码 -> 起始槽位(1-based)、结束槽位
 * （掩码第 i 位 = 槽位 i+1，与 SECTION_TIMES 顺序一致）
 * 放在纯 Kotlin 文件中以避免 JVM 单测加载 ScheduleScreenKt 的 Android Color 静态初始化。
 */
fun CourseEntity.sectionRange(): Pair<Int, Int> {
    val mask = jc.take(SLOT_COUNT)
    val start = mask.indexOf('1') + 1
    val end = mask.lastIndexOf('1') + 1
    if (start == 0) return 1 to 2
    return start to end.coerceIn(start, SLOT_COUNT)
}

internal val SECTION_TIME_PARTS: List<Pair<String, String>> =
    SECTION_TIMES.map { t -> t.substringBefore('-') to t.substringAfter('-') }

private val SLOT_TIME_RANGES: List<Pair<LocalTime, LocalTime>> = SECTION_TIME_PARTS.map { (s, e) ->
    LocalTime.parse(s) to LocalTime.parse(e)
}

internal fun parseScheduleDate(s: String?): LocalDate? {
    if (s.isNullOrEmpty()) return null
    return runCatching {
        if (s.contains('-')) LocalDate.parse(s, DateTimeFormatter.ofPattern("yyyy-MM-dd"))
        else LocalDate.parse(s, DateTimeFormatter.ofPattern("yyyyMMdd"))
    }.getOrNull()
}

/**
 * 将考试起止时间映射到课表 1..14 节次区间：
 * - 与节次有严格时间重叠（slotStart < end && start < slotEnd）时取首尾槽位
 * - 若落在早于第 1 节、晚于第 12 节或课间空隙中，取中点距离最近的单节槽位
 */
internal fun mapExamTimeToSlotRange(start: LocalTime, end: LocalTime): Pair<Int, Int> {
    var first = -1
    var last = -1
    SLOT_TIME_RANGES.forEachIndexed { idx, (slotStart, slotEnd) ->
        if (slotStart.isBefore(end) && start.isBefore(slotEnd)) {
            if (first == -1) first = idx + 1
            last = idx + 1
        }
    }
    if (first != -1) return first to last

    val examMidMinutes = (start.toSecondOfDay() + end.toSecondOfDay()) / 120.0
    var bestSlot = 1
    var bestDist = Double.MAX_VALUE
    SLOT_TIME_RANGES.forEachIndexed { idx, (slotStart, slotEnd) ->
        val slotMid = (slotStart.toSecondOfDay() + slotEnd.toSecondOfDay()) / 120.0
        val dist = abs(examMidMinutes - slotMid)
        if (dist < bestDist) {
            bestDist = dist
            bestSlot = idx + 1
        }
    }
    return bestSlot to bestSlot
}

internal data class PlacedScheduleExam(
    val exam: ScheduleExamEntity,
    val week: Int,
    val day: Int,
    val startSlot: Int,
    val endSlot: Int,
)

internal fun placeScheduleExam(
    exam: ScheduleExamEntity,
    semesterStart: String?,
): PlacedScheduleExam? {
    val examDate = parseExamDate(exam.ksrq) ?: return null
    val semStart = parseScheduleDate(semesterStart) ?: return null
    val start = parseExamTime(exam.kskssj) ?: return null
    val end = parseExamTime(exam.ksjssj) ?: return null
    if (!end.isAfter(start)) return null
    val days = ChronoUnit.DAYS.between(semStart, examDate)
    if (days < 0) return null
    val week = (days / 7 + 1).toInt()
    val day = (days % 7 + 1).toInt()
    val (s, e) = mapExamTimeToSlotRange(start, end)
    return PlacedScheduleExam(exam, week, day, s, e)
}

internal sealed interface GridItem {
    val key: String
    val day: Int
    val startSlot: Int
    val endSlot: Int

    data class Course(
        val entity: CourseEntity,
        override val startSlot: Int,
        override val endSlot: Int,
    ) : GridItem {
        override val key: String get() = "course:${entity.kch}"
        override val day: Int get() = entity.skxql
    }

    data class Exam(
        val placed: PlacedScheduleExam,
    ) : GridItem {
        override val key: String get() = "exam:${placed.exam.id}"
        override val day: Int get() = placed.day
        override val startSlot: Int get() = placed.startSlot
        override val endSlot: Int get() = placed.endSlot
    }
}

internal data class GridPlacement(
    val item: GridItem,
    val day: Int,
    val col: Int,
    val colCount: Int,
)

/**
 * 统一贪心列分配（课程 + 考试）：同日区间重叠的课程与考试并排分列，
 * 列数取重叠连通簇的最大列号 + 1，保证互不遮挡。
 */
internal fun computeGridPlacements(
    courses: List<CourseEntity>,
    exams: List<PlacedScheduleExam>,
): List<GridPlacement> {
    val allItems = buildList {
        courses.forEach { c ->
            val (s, e) = c.sectionRange()
            add(GridItem.Course(c, s, e))
        }
        exams.forEach { add(GridItem.Exam(it)) }
    }

    val result = mutableListOf<GridPlacement>()
    for (day in 1..7) {
        val dayItems = allItems.filter { it.day == day }
            .sortedWith(compareBy({ it.startSlot }, { it.endSlot }, { it.key }))
        if (dayItems.isEmpty()) continue

        val colOf = mutableMapOf<GridItem, Int>()
        for (item in dayItems) {
            var col = 0
            while (true) {
                val conflict = dayItems.any { o ->
                    colOf.containsKey(o) && colOf[o] == col &&
                        item.startSlot <= o.endSlot && o.startSlot <= item.endSlot
                }
                if (!conflict) break
                col++
            }
            colOf[item] = col
        }

        val colCountOf = mutableMapOf<GridItem, Int>()
        for (item in dayItems) {
            if (colCountOf.containsKey(item)) continue
            val cluster = mutableListOf(item)
            var i = 0
            while (i < cluster.size) {
                val cur = cluster[i++]
                for (o in dayItems) {
                    if (o in cluster) continue
                    if (cur.startSlot <= o.endSlot && o.startSlot <= cur.endSlot) {
                        cluster.add(o)
                    }
                }
            }
            val count = cluster.maxOf { colOf.getValue(it) } + 1
            cluster.forEach { colCountOf[it] = count }
        }

        dayItems.forEach { item ->
            result.add(GridPlacement(item, day, colOf.getValue(item), colCountOf.getValue(item)))
        }
    }
    return result
}

private val CAMPUS_SEGMENT_REGEX = Regex("""^(?:.*校区(?:东区|西区)?|(?:榆中|城关)(?:东区|西区))$""")
private val LEADING_CAMPUS_PREFIX_REGEX = Regex("""^(?:榆中|城关|医学)?校区(?:东区|西区)?[\s·\-/]*""")

/**
 * 课表考试地点展示：去掉可能残留的校区前缀（兼容旧版已导入 schedule_exams 的数据），
 * 保留教学楼、教室与座位号。
 */
internal fun formatScheduleExamLocation(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return ""
    val parts = trimmed.split(" · ").map { it.trim() }.filter { it.isNotEmpty() }
    val withoutCampusParts = if (parts.size > 1) {
        parts.filterNot { CAMPUS_SEGMENT_REGEX.matches(it) }.ifEmpty { parts }
    } else {
        parts
    }
    val cleaned = withoutCampusParts.mapIndexed { idx, part ->
        if (idx == 0) part.replace(LEADING_CAMPUS_PREFIX_REGEX, "").ifBlank { part }
        else part
    }
    return cleaned.joinToString(" · ")
}
