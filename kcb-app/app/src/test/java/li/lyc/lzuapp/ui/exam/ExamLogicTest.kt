package li.lyc.lzuapp.ui.exam

import kotlinx.coroutines.test.runTest
import li.lyc.lzuapp.data.api.LzuApi
import li.lyc.lzuapp.data.api.model.ExamRecord
import li.lyc.lzuapp.data.db.CourseEntity
import li.lyc.lzuapp.data.db.LocalExamEntity
import li.lyc.lzuapp.data.db.ScheduleExamEntity
import li.lyc.lzuapp.ui.apps.AppCatalog
import li.lyc.lzuapp.ui.schedule.GridItem
import li.lyc.lzuapp.ui.schedule.computeGridPlacements
import li.lyc.lzuapp.ui.schedule.formatScheduleExamLocation
import li.lyc.lzuapp.ui.schedule.mapExamTimeToSlotRange
import li.lyc.lzuapp.ui.schedule.placeScheduleExam
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime

class ExamLogicTest {

    @Test
    fun getExamScheduleUsesGetWithoutContentTypeAndAuthHeaders() = runTest {
        MockWebServer().use { server ->
            server.start()
            val api = LzuApi(appServiceUrl = server.url("/api").toString())

            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """
                    {
                      "code": 1,
                      "message": "成功",
                      "data": [
                        {
                          "xn": "2026",
                          "xq": "秋季学期",
                          "kcmc": "操作系统",
                          "kcb": "304001",
                          "kspcmc": "期末考试",
                          "ksrq": "2027-01-12",
                          "kskssj": "08:30",
                          "ksjssj": "10:30",
                          "xqmc": "榆中校区",
                          "jxlmc": "天山堂",
                          "jsmc": "天山堂C302",
                          "zwh": "18",
                          "ksxz": "正常考试"
                        }
                      ]
                    }
                    """.trimIndent(),
                ),
            )

            val records = api.getExamSchedule("tok_123").getOrThrow()
            val req = server.takeRequest()
            assertEquals("GET", req.method)
            assertEquals("/api/lzu-teaching-research/ksap/bksksap", req.path)
            assertEquals("tok_123", req.getHeader("Authorization"))
            assertEquals("eusp_token=tok_123", req.getHeader("Cookie"))
            assertNull(req.getHeader("Content-Type"))

            assertEquals(1, records.size)
            val rec = records.single()
            assertEquals("操作系统", rec.kcmc)
            assertEquals("天山堂C302", rec.jsmc)
            assertEquals("18", rec.zwh)
            assertEquals("正常考试", rec.ksxz)

            // 10004 token 失效错误码不能加前缀，以便 executeWithEuspToken 识别
            server.enqueue(
                MockResponse().setResponseCode(200).setBody("""{"code":10004,"message":"token expired"}"""),
            )
            val err = api.getExamSchedule("tok_expired")
            assertTrue(err.isFailure)
            assertTrue(err.exceptionOrNull()?.message?.startsWith("10004") == true)
        }
    }

    @Test
    fun parsesDatesTimesAndDeduplicatesLocation() {
        assertEquals(LocalDate.of(2027, 1, 12), parseExamDate("2027-01-12"))
        assertEquals(LocalDate.of(2027, 1, 12), parseExamDate("2027/01/12"))
        assertEquals(LocalDate.of(2027, 1, 12), parseExamDate("20270112"))
        assertEquals(LocalDate.of(2027, 1, 12), parseExamDate("2027-01-12 08:30:00"))
        assertNull(parseExamDate("待定"))
        assertNull(parseExamDate(null))

        assertEquals(LocalTime.of(8, 30), parseExamTime("8:30"))
        assertEquals(LocalTime.of(8, 30), parseExamTime("08:30"))
        assertEquals(LocalTime.of(8, 30, 5), parseExamTime("08:30:05"))
        assertNull(parseExamTime("invalid"))

        assertEquals("榆中校区 · 天山堂C302 · 18座", formatExamLocation("榆中校区", "天山堂", "天山堂C302", "18"))
        assertEquals("城关校区 · 杏林楼 · 201", formatExamLocation("城关校区", "杏林楼", "201", null))
        assertEquals("", formatExamLocation(null, " ", "", null))
    }

    @Test
    fun stripsCampusFromScheduleExamLocationOnly() {
        assertEquals("天山堂C302 · 18座", formatScheduleExamLocation("榆中校区 · 天山堂C302 · 18座"))
        assertEquals("杏林楼 · 201", formatScheduleExamLocation("城关校区 · 杏林楼 · 201"))
        assertEquals("飞云楼 · 201", formatScheduleExamLocation("城关校区西区 · 飞云楼 · 201"))
        assertEquals("杏林楼 · 201", formatScheduleExamLocation("城关东区 · 杏林楼 · 201"))
        assertEquals("天山堂C302", formatScheduleExamLocation("榆中校区天山堂C302"))
        assertEquals("天山堂C302 · 18座", formatScheduleExamLocation("天山堂C302 · 18座"))
        assertEquals("地点待定", formatScheduleExamLocation("地点待定"))

        val record = ExamRecord(
            kcmc = "操作系统",
            ksrq = "2027-01-12",
            kskssj = "08:30",
            ksjssj = "10:30",
            xqmc = "榆中校区",
            jxlmc = "天山堂",
            jsmc = "天山堂C302",
            zwh = "18",
        )
        val item = buildExamItems(
            records = listOf(record),
            today = LocalDate.of(2026, 12, 30),
            nowTime = LocalTime.of(9, 0),
        ).single()
        assertEquals("榆中校区 · 天山堂C302 · 18座", item.locationText)
        assertEquals("天山堂C302 · 18座", item.toScheduleExamOrNull()!!.location)
    }

    @Test
    fun buildExamItemsClassifiesAndSortsByPhaseAndDate() {
        val today = LocalDate.of(2026, 12, 30)
        val now = LocalTime.of(9, 0)
        val records = listOf(
            ExamRecord(kcmc = "已结束旧", ksrq = "2026-12-20", kskssj = "08:30", ksjssj = "10:30"),
            ExamRecord(kcmc = "已结束今晨", ksrq = "2026-12-30", kskssj = "07:00", ksjssj = "08:30"),
            ExamRecord(kcmc = "远期", ksrq = "2027-01-05", kskssj = "14:30", ksjssj = "16:30"),
            ExamRecord(kcmc = "未知时间", ksrq = "待定", kcb = "K001"),
            ExamRecord(kcmc = "明天", ksrq = "2026-12-31", kskssj = "09:00", ksjssj = "11:00"),
            ExamRecord(kcmc = "今天稍后", ksrq = "2026-12-30", kskssj = "14:30", ksjssj = "16:30"),
            ExamRecord(kcmc = "进行中", ksrq = "2026-12-30", kskssj = "08:30", ksjssj = "10:30"),
        )
        val sorted = buildExamItems(records, today, now)
        assertEquals(
            listOf("进行中", "今天稍后", "明天", "远期", "未知时间", "已结束今晨", "已结束旧"),
            sorted.map { it.record.kcmc },
        )
        assertEquals(listOf("考试中", "今天", "明天", "6天后", "K001", "已结束", "已结束"), sorted.map { it.badgeText })
    }

    @Test
    fun appCatalogNormalizeOrderPreservesCustomOrderAndAppendsNewModules() {
        val custom = listOf("mail", "grade", "unknown_old", "eval")
        val normalized = AppCatalog.normalizeOrder(custom)
        assertEquals(
            listOf("mail", "grade", "eval", "dorm", "net", "exam", "elec", "service_time"),
            normalized,
        )
    }

    @Test
    fun validateExamFormEnforcesRequiredFieldsAndNormalizesOptionalFields() {
        assertTrue(validateExamForm(ExamFormInput("", "2026-12-30", "08:30", "10:30", "天山堂C302")) is ExamFormValidation.Invalid)
        assertTrue(validateExamForm(ExamFormInput("操作系统", "坏日期", "08:30", "10:30", "天山堂C302")) is ExamFormValidation.Invalid)
        assertTrue(validateExamForm(ExamFormInput("操作系统", "2026-12-30", "08:30", "bad", "天山堂C302")) is ExamFormValidation.Invalid)
        assertTrue(validateExamForm(ExamFormInput("操作系统", "2026-12-30", "10:30", "10:30", "天山堂C302")) is ExamFormValidation.Invalid)
        assertTrue(validateExamForm(ExamFormInput("操作系统", "2026-12-30", "10:30", "08:30", "天山堂C302")) is ExamFormValidation.Invalid)
        assertTrue(validateExamForm(ExamFormInput("操作系统", "2026-12-30", "08:30", "10:30", "   ")) is ExamFormValidation.Invalid)

        val requiredOnly = validateExamForm(
            ExamFormInput(" 操作系统 ", "2026/12/30", "8:30", "10:30", " 天山堂C302 "),
        ) as ExamFormValidation.Valid
        assertEquals("操作系统", requiredOnly.entity.kcmc)
        assertEquals("2026-12-30", requiredOnly.entity.ksrq)
        assertEquals("08:30", requiredOnly.entity.kskssj)
        assertEquals("10:30", requiredOnly.entity.ksjssj)
        assertEquals("天山堂C302", requiredOnly.entity.jsmc)
        assertNull(requiredOnly.entity.xqmc)
        assertNull(requiredOnly.entity.zwh)

        val full = validateExamForm(
            ExamFormInput(
                kcmc = "编译原理",
                ksrq = "20270105",
                kskssj = "14:30",
                ksjssj = "16:30",
                jsmc = "C201",
                xqmc = "榆中校区",
                jxlmc = "天山堂",
                zwh = "12",
                ksxz = "正常考试",
                kspcmc = "期末",
            ),
            editId = "fixed-id",
            createdAt = 123L,
        ) as ExamFormValidation.Valid
        assertEquals("fixed-id", full.entity.id)
        assertEquals(123L, full.entity.createdAt)
        assertEquals("榆中校区", full.entity.xqmc)
        assertEquals("天山堂", full.entity.jxlmc)
        assertEquals("12", full.entity.zwh)
        assertEquals("正常考试", full.entity.ksxz)
        assertEquals("期末", full.entity.kspcmc)
    }

    @Test
    fun mapsExamTimesToScheduleSlotsAndPlacesAlongsideCourses() {
        assertEquals(1 to 2, mapExamTimeToSlotRange(LocalTime.of(8, 30), LocalTime.of(10, 30)))
        assertEquals(1 to 3, mapExamTimeToSlotRange(LocalTime.of(9, 0), LocalTime.of(11, 0)))
        assertEquals(7 to 8, mapExamTimeToSlotRange(LocalTime.of(14, 30), LocalTime.of(16, 30)))
        assertEquals(11 to 13, mapExamTimeToSlotRange(LocalTime.of(19, 0), LocalTime.of(21, 0)))
        assertEquals(1 to 1, mapExamTimeToSlotRange(LocalTime.of(7, 0), LocalTime.of(8, 0)))
        assertEquals(14 to 14, mapExamTimeToSlotRange(LocalTime.of(22, 40), LocalTime.of(23, 30)))

        val exam = ScheduleExamEntity(
            id = "e1",
            kcmc = "操作系统",
            ksrq = "2027-01-12",
            kskssj = "08:30",
            ksjssj = "10:30",
            location = "榆中校区 · 天山堂C302",
        )
        // 2026-09-07 为第 1 周周一 -> 2027-01-12 为第 19 周周二
        val placed = placeScheduleExam(exam, "20260907")!!
        assertEquals(19, placed.week)
        assertEquals(2, placed.day)
        assertEquals(1, placed.startSlot)
        assertEquals(2, placed.endSlot)
        assertNull(placeScheduleExam(exam, "2027-02-01"))

        val overlapCourse = CourseEntity(kch = "c1", kcmc = "高数", skxql = 2, jc = "11000000000000")
        val otherDayExam = placed.copy(exam = exam.copy(id = "e2"), day = 4)
        val grid = computeGridPlacements(listOf(overlapCourse), listOf(placed, otherDayExam))
        val c1 = grid.first { it.item is GridItem.Course }
        val e1 = grid.first { it.item is GridItem.Exam && it.item.key == "exam:e1" }
        val e2 = grid.first { it.item is GridItem.Exam && it.item.key == "exam:e2" }
        assertEquals(2, c1.colCount)
        assertEquals(2, e1.colCount)
        assertTrue(c1.col != e1.col)
        assertEquals(1, e2.colCount)

        // 验证本地考试与已导入标记合入列表
        val local = LocalExamEntity(
            id = "L1",
            kcmc = "自添测试",
            ksrq = "2026-12-31",
            kskssj = "14:30",
            ksjssj = "16:30",
            jsmc = "秦岭堂A101",
        )
        val merged = buildExamItems(
            records = emptyList(),
            today = LocalDate.of(2026, 12, 30),
            nowTime = LocalTime.of(9, 0),
            localExams = listOf(local),
            importedIds = setOf("local:L1"),
        )
        assertEquals(1, merged.size)
        assertTrue(merged[0].isLocal)
        assertTrue(merged[0].inSchedule)
        assertEquals("明天", merged[0].badgeText)
    }
}
