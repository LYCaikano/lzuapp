package li.lyc.lzuapp.data.repo

import kotlinx.coroutines.test.runTest
import li.lyc.lzuapp.data.api.LzuApi
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServiceTimeParserTest {

    @Test
    fun parsesMultiTabHtmlWithMismatchedTagsAndOversizedColspans() {
        val html = """
            <!DOCTYPE html>
            <html>
            <head><style>.a { color: red; }</style><script>alert("xss")</script></head>
            <body>
            <ul class="myIndentNav">
              <li class="active" data-id="0">校车服务时间</li>
              <li data-id="1">公共设施</li>
              <li data-id="2">图书馆</li>
            </ul>
            <div class="swiper-container">
              <div class="swiper-wrapper">
                <!-- 注释应被移除 -->
                <div class="swiper-slide">
                  <div class="tips"><span>温馨提示：</span>&nbsp;以实际为准 &amp; &#x4F60;&#22909;</div>
                  <div class="table">
                    <table>
                      <tr><th colspan="4">榆中校区发往城关校区通勤车</th></tr>
                      <tr><th>发车地点</th><th>数理核组团</th><th>榆中校区体育馆</th></tr>
                      <tr><td rowspan="2">工作日</td><td>—</td><td>7:00</td></tr>
                      <tr><td>10:20</td><td>10:30</td></tr>
                    </table>
                  </div>
                  <div class="notes">早晚班次之间坐满即发</div>
                  <div class="info-box">
                    <div class="info-text">其他说明</div>
                    <div class="info"><p>1. 说明一</p><p>2. 说明二</p></div>
                  </div>
                </div>
                <div class="swiper-slide">
                  <div class="table">
                    <table>
                      <tr><th rowspan="2">服务项目</th><th rowspan="2">服务区域</th><th colspan="2">开放时间</th><th rowspan="2">备注</th></tr>
                      <tr><th>上午</th><th>下午</th></tr>
                      <tr><td rowspan="2">榆中校区</td><td>体育馆</td><td colspan="2">暂停开放</td><td colspan="2">维修中</td></tr>
                      <tr><td>羽毛球馆</td><td>8:00-12:00</td><td>14:30-22:00</td><td>—</td></tr>
                      <tr><td colspan="7">如遇大型活动以现场通知为准。<br>联系电话: 12345</td></tr>
                    </table>
                  </div>
                </div>
                <div class="swiper-slide">
                  <div class="table">
                    <table>
                      <tr><th colspan="4">榆中校区图书馆藏和开放时间</th></tr>
                      <tr><td colspan="4">根据通知调整为：</td></tr>
                      <tr><th>服务点名称</th><th>藏书种类</th><th>服务地点</th><th>服务时间</th></tr>
                      <tr>
                        <td>图书借阅处</th>
                        <td>—</th>
                        <td>三楼</td>
                        <td rowspan="2">周一至周五：8:30-22:00<br>周六周日：9:00-22:00</td>
                      </tr>
                      <tr><td>现刊阅览室</td><td>期刊</td><td>五楼</td></tr>
                    </table>
                  </div>
                </div>
              </div>
            </div>
            </body>
            </html>
        """.trimIndent()

        val page = ServiceTimeParser.parse(html)
        assertEquals(3, page.tabs.size)
        assertEquals(listOf("校车服务时间", "公共设施", "图书馆"), page.tabs.map { it.title })

        // Tab 0: Tip, Table, Note, InfoBox
        val tab0 = page.tabs[0]
        assertEquals(4, tab0.blocks.size)
        val tip = tab0.blocks[0] as ServiceTimeBlock.Tip
        assertEquals("温馨提示： 以实际为准 & 你好", tip.text)
        assertFalse(tip.text.contains("alert"))

        val busTable = tab0.blocks[1] as ServiceTimeBlock.Table
        assertEquals("榆中校区发往城关校区通勤车", busTable.title)
        assertNull(busTable.intro)
        assertNull(busTable.footer)
        assertEquals(3, busTable.colCount)
        assertEquals(3, busTable.rowCount)
        assertEquals(2, busTable.cells.first { it.text == "工作日" }.rowSpan)
        assertEquals(1, busTable.cells.first { it.text == "10:20" }.col)
        assertEquals(2, busTable.cells.first { it.text == "10:20" }.row)

        val note = tab0.blocks[2] as ServiceTimeBlock.Note
        assertEquals("早晚班次之间坐满即发", note.text)
        val info = tab0.blocks[3] as ServiceTimeBlock.InfoBox
        assertEquals("其他说明", info.title)
        assertEquals(listOf("1. 说明一", "2. 说明二"), info.paragraphs)

        // Tab 1: multi-row header, oversized last cell colspan="2" clamped to 1, oversized colspan="7" footer extracted
        val facilityTable = page.tabs[1].blocks.single() as ServiceTimeBlock.Table
        assertEquals(5, facilityTable.colCount)
        assertEquals(4, facilityTable.rowCount)
        assertEquals("如遇大型活动以现场通知为准。\n联系电话: 12345", facilityTable.footer)
        val remarkCell = facilityTable.cells.first { it.text == "维修中" }
        assertEquals(4, remarkCell.col)
        assertEquals(1, remarkCell.colSpan)

        // Tab 2: mismatched <td>...</th> closing tags + intro + rowspan
        val libTable = page.tabs[2].blocks.single() as ServiceTimeBlock.Table
        assertEquals("榆中校区图书馆藏和开放时间", libTable.title)
        assertEquals("根据通知调整为：", libTable.intro)
        assertNull(libTable.footer)
        assertEquals(4, libTable.colCount)
        assertEquals(3, libTable.rowCount)
        assertEquals("图书借阅处", libTable.cells.first { it.row == 1 && it.col == 0 }.text)
        assertEquals("—", libTable.cells.first { it.row == 1 && it.col == 1 }.text)
        assertEquals("三楼", libTable.cells.first { it.row == 1 && it.col == 2 }.text)
        assertEquals(2, libTable.cells.first { it.row == 1 && it.col == 3 }.rowSpan)
        // Row 2 col 3 is occupied by rowspan, so only 3 cells on row 2
        assertEquals(3, libTable.cells.count { it.row == 2 })
    }

    @Test
    fun parsesInlineHeaderRowsAndHandlesEmptyOrMalformedHtml() {
        val diningHtml = """
            <ul class="myIndentNav"><li>餐饮</li></ul>
            <div class="swiper-slide">
              <table>
                <tr><th>丹桂苑</th><th>早餐</th><th>午餐</th></tr>
                <tr><td>一楼</td><td>7:00-9:00</td><td>11:00-13:30</td></tr>
                <tr><th>新竹苑</th><th>早餐</th><th>午餐</th></tr>
                <tr><td>二楼</td><td>7:00-9:00</td><td>11:00-13:30</td></tr>
              </table>
            </div>
        """.trimIndent()
        val page = ServiceTimeParser.parse(diningHtml)
        val table = page.tabs.single().blocks.single() as ServiceTimeBlock.Table
        assertEquals(4, table.rowCount)
        assertEquals(3, table.colCount)
        assertTrue(table.cells.first { it.text == "新竹苑" }.isHeader)

        assertTrue(ServiceTimeParser.parse("").tabs.isEmpty())
        assertTrue(ServiceTimeParser.parse("<html><body>hello</body></html>").tabs.isEmpty())
        assertTrue(ServiceTimeParser.parse("<div class=\"swiper-slide\"><table><tr>").tabs.isEmpty())
    }

    @Test
    fun doesNotStealLastRowAsFooterWhenCoveredByRowSpan() {
        val html = """
            <ul class="myIndentNav"><li>测试</li></ul>
            <div class="swiper-slide">
              <table>
                <tr><th>A</th><th>B</th></tr>
                <tr><td rowspan="2">合并</td><td>1</td></tr>
                <tr><td colspan="2">2</td></tr>
              </table>
            </div>
        """.trimIndent()
        val table = ServiceTimeParser.parse(html).tabs.single().blocks.single() as ServiceTimeBlock.Table
        assertNull(table.footer)
        assertEquals(3, table.rowCount)
        assertEquals(1, table.cells.first { it.text == "2" }.col)
        assertEquals(1, table.cells.first { it.text == "2" }.colSpan)
    }

    @Test
    fun formatLastModifiedParsesRfc1123AndRejectsGarbage() {
        assertEquals("2026-08-27", ServiceTimeRepository.formatLastModified("Thu, 27 Aug 2026 01:29:29 GMT"))
        assertNull(ServiceTimeRepository.formatLastModified("not-a-date"))
        assertNull(ServiceTimeRepository.formatLastModified(null))
    }

    @Test
    fun getServiceTimeHtmlChecksStatusAndSizeLimit() = runTest {
        MockWebServer().use { server ->
            server.start()
            val api = LzuApi(serviceTimeUrl = server.url("/service_time/").toString())

            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Last-Modified", "Thu, 27 Aug 2026 01:29:29 GMT")
                    .setBody("<html>ok</html>"),
            )
            val ok = api.getServiceTimeHtml().getOrThrow()
            assertEquals("<html>ok</html>", ok.html)
            assertEquals("Thu, 27 Aug 2026 01:29:29 GMT", ok.lastModified)

            server.enqueue(MockResponse().setResponseCode(500).setBody("err"))
            assertTrue(api.getServiceTimeHtml().isFailure)

            val oversized = "a".repeat(LzuApi.MAX_SERVICE_TIME_HTML_BYTES.toInt() + 100)
            server.enqueue(MockResponse().setResponseCode(200).setBody(oversized))
            val tooBig = api.getServiceTimeHtml()
            assertTrue(tooBig.isFailure)
            assertTrue(tooBig.exceptionOrNull()?.message.orEmpty().contains("超出限制"))
        }
    }
}
