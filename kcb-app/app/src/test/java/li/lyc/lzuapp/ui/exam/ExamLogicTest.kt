package li.lyc.lzuapp.ui.exam

import kotlinx.coroutines.test.runTest
import li.lyc.lzuapp.data.api.LzuApi
import li.lyc.lzuapp.data.api.model.ExamRecord
import li.lyc.lzuapp.ui.apps.AppCatalog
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
}
