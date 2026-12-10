package li.lyc.lzuapp.data.repo

import li.lyc.lzuapp.data.db.CourseEntity
import li.lyc.lzuapp.data.db.SemesterEntity

class CourseSyncWarning internal constructor(
    val missingCourses: List<CourseEntity>,
    val cachedCount: Int,
)

internal fun findMassCourseLoss(
    cachedCourses: List<CourseEntity>,
    receivedCourses: List<CourseEntity>,
    cachedSemester: SemesterEntity?,
    receivedSemester: SemesterEntity?,
): CourseSyncWarning? {
    val comparable = cachedCoursesInSyncSemester(cachedCourses, cachedSemester, receivedSemester)
        .filterNot { it.kch.startsWith("local") }
    if (comparable.isEmpty()) return null

    val receivedIds = receivedCourses.mapTo(HashSet()) { it.kch }
    val missing = comparable.filter { it.kch !in receivedIds }
    return if (missing.size * 2L >= comparable.size) CourseSyncWarning(missing, comparable.size)
    else null
}

internal fun coursesToRemoveAfterSync(
    cachedCourses: List<CourseEntity>,
    receivedCourses: List<CourseEntity>,
    cachedSemester: SemesterEntity?,
    receivedSemester: SemesterEntity?,
): List<CourseEntity> {
    val receivedIds = receivedCourses.mapTo(HashSet()) { it.kch }
    val retainedIds = cachedCoursesInSyncSemester(
        cachedCourses.filter { it.retainedAfterMerge }, cachedSemester, receivedSemester,
    ).mapTo(HashSet()) { it.kch }
    return cachedCourses.filter { !it.isCustom && it.kch !in receivedIds && it.kch !in retainedIds }
}

private fun cachedCoursesInSyncSemester(
    cachedCourses: List<CourseEntity>,
    cachedSemester: SemesterEntity?,
    receivedSemester: SemesterEntity?,
): List<CourseEntity> {
    val cachedTerm = cachedSemester?.semesterKey()
    val receivedTerm = receivedSemester?.semesterKey()
    val term = receivedTerm ?: cachedTerm
    val termChanged = cachedTerm != null && term != cachedTerm
    return cachedCourses.filter { course ->
        val courseYear = course.xn?.takeIf(String::isNotBlank)
        val courseTerm = course.xqm
        // 换学期时，归属不全的旧缓存不作为新学期的比较基准。
        (!termChanged || (courseYear != null && courseTerm != null)) &&
            (term == null || ((courseYear == null || courseYear == term.first) &&
                (courseTerm == null || courseTerm == term.second)))
    }
}

private fun SemesterEntity.semesterKey(): Pair<String, Int>? {
    val year = xn?.takeIf(String::isNotBlank) ?: return null
    val term = xqm?.toIntOrNull() ?: return null
    return year to term
}
