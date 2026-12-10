package li.lyc.lzuapp.ui.schedule

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import li.lyc.lzuapp.data.repo.CourseSyncWarning

@Composable
internal fun CourseSyncDialog(
    warning: CourseSyncWarning,
    resolving: Boolean,
    error: String?,
    onIgnore: () -> Unit,
    onMerge: () -> Unit,
) {
    var showMissing by rememberSaveable(warning) { mutableStateOf(false) }
    if (showMissing) {
        val missing = remember(warning) {
            warning.missingCourses.sortedWith(compareBy({ it.skxql }, { it.sectionRange().first }, { it.kcmc }))
        }
        AlertDialog(
            onDismissRequest = { showMissing = false },
            title = { Text("缺失课程（${missing.size}）") },
            text = {
                Column(
                    Modifier.fillMaxWidth().heightIn(max = 320.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    missing.forEach { course ->
                        val (start, end) = course.sectionRange()
                        val day = "一二三四五六日".getOrNull(course.skxql - 1)
                        val sections = if (start == end) SLOT_LABELS[start - 1]
                        else "${SLOT_LABELS[start - 1]}-${SLOT_LABELS[end - 1]}"
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(course.kcmc.ifBlank { "未命名课程" }, style = MaterialTheme.typography.titleSmall)
                            Text(
                                listOfNotNull(
                                    day?.let { "周$it 第${sections}节" },
                                    course.skjsl?.takeIf(String::isNotBlank),
                                ).joinToString(" · "),
                                style = MaterialTheme.typography.bodySmall,
                            )
                            val date = course.kcrq
                            val weeks = course.week.trim(',')
                            if (!date.isNullOrBlank()) {
                                Text("上课日期：$date", style = MaterialTheme.typography.bodySmall)
                            } else if (weeks.isNotBlank()) {
                                Text("周次：${weeks.replace(",", "、")}", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showMissing = false }) { Text("返回") } },
        )
    } else {
        AlertDialog(
            onDismissRequest = {},
            title = { Text("服务端课程数据缺失，是否合并？") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "本次同步缺失了 ${warning.cachedCount} 条缓存课程中的 ${warning.missingCourses.size} 条。" +
                            "合并会保留缺失课程，并更新服务端本次返回的课程。",
                    )
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                    TextButton(onClick = { showMissing = true }, enabled = !resolving) { Text("查看缺失课程") }
                    TextButton(onClick = onIgnore, enabled = !resolving) { Text("忽略本次同步") }
                    TextButton(onClick = onMerge, enabled = !resolving) { Text("合并") }
                }
            },
        )
    }
}
