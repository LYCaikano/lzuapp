package li.lyc.lzuapp.data.repo

import li.lyc.lzuapp.data.db.CourseEntity
import li.lyc.lzuapp.data.db.SemesterEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CourseSyncWarningTest {
    private val semester = SemesterEntity(xn = "2026", xqm = "2")
    private val staying = CourseEntity(kch = "off_1", xn = "2026", xqm = 2)
    private val missing = staying.copy(kch = "off_2")
    private val added = staying.copy(kch = "off_3")

    @Test
    fun warnsAtExactlyHalfEvenIfNewCoursesKeepTheCountUnchanged() {
        val warning = findMassCourseLoss(listOf(staying, missing), listOf(staying, added), semester, semester)

        assertEquals(listOf(missing), warning?.missingCourses)
        assertEquals(2, warning?.cachedCount)
    }

    @Test
    fun allowsOrdinarySyncBelowHalf() {
        val warning = findMassCourseLoss(listOf(staying, missing, added), listOf(staying, added), semester, semester)

        assertNull(warning)
    }

    @Test
    fun warnsWhenTheEntireScheduleIsMissingEvenWithoutACalendarResponse() {
        val cloudCustom = staying.copy(kch = "12345", isCustom = true)
        val localCustom = staying.copy(kch = "local1", isCustom = true)
        val olderCourse = staying.copy(kch = "off_old", xqm = 1)
        val warning = findMassCourseLoss(
            listOf(staying, cloudCustom, localCustom, olderCourse), emptyList(), semester, null,
        )

        assertEquals(listOf(staying, cloudCustom), warning?.missingCourses)
        assertEquals(2, warning?.cachedCount)
    }

    @Test
    fun doesNotWarnForInitialSyncWithOnlyLocalCourses() {
        val localCustom = staying.copy(kch = "local1", isCustom = true)

        assertNull(findMassCourseLoss(listOf(localCustom), emptyList(), semester, semester))
    }

    @Test
    fun doesNotCountPriorSemesterOrUnassignedCacheDuringRollover() {
        val nextSemester = semester.copy(xn = "2027", xqm = "1")
        val legacyCourse = missing.copy(xn = null, xqm = null)

        assertNull(findMassCourseLoss(listOf(staying, legacyCourse), emptyList(), semester, nextSemester))
    }

    @Test
    fun protectsLegacyCoursesWithoutSemesterFieldsDuringTheSameTerm() {
        val legacyCourse = missing.copy(xn = null, xqm = null)
        val warning = findMassCourseLoss(listOf(staying, legacyCourse), listOf(staying), semester, semester)

        assertEquals(listOf(legacyCourse), warning?.missingCourses)
    }

    @Test
    fun protectsMergedCoursesWhenNewRowsLowerTheLossRateOnTheNextSync() {
        val storedAfterMerge = listOf(staying, missing.copy(retainedAfterMerge = true), added)
        val sameResponse = listOf(staying, added)

        assertNull(findMassCourseLoss(storedAfterMerge, sameResponse, semester, semester))
        assertTrue(coursesToRemoveAfterSync(storedAfterMerge, sameResponse, semester, semester).isEmpty())
    }

    @Test
    fun stillPrunesOrdinaryMissingCoursesAndPreviouslyMergedCoursesFromPastTerms() {
        val oldRetained = missing.copy(xqm = 1, retainedAfterMerge = true)
        val currentMissing = added
        val stored = listOf(staying, oldRetained, currentMissing)

        assertEquals(listOf(oldRetained, currentMissing), coursesToRemoveAfterSync(stored, listOf(staying), semester, semester))
    }
}
