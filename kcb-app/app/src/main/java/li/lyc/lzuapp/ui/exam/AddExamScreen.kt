package li.lyc.lzuapp.ui.exam

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CalendarToday
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import li.lyc.lzuapp.data.db.LocalExamEntity
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID

internal data class ExamFormInput(
    val kcmc: String,
    val ksrq: String,
    val kskssj: String,
    val ksjssj: String,
    val jsmc: String,
    val xqmc: String = "",
    val jxlmc: String = "",
    val zwh: String = "",
    val ksxz: String = "",
    val kspcmc: String = "",
)

internal sealed interface ExamFormValidation {
    data class Valid(val entity: LocalExamEntity) : ExamFormValidation
    data class Invalid(val message: String) : ExamFormValidation
}

private val ISO_DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd")
private val HH_MM = DateTimeFormatter.ofPattern("HH:mm")

internal fun validateExamForm(
    input: ExamFormInput,
    editId: String? = null,
    createdAt: Long? = null,
): ExamFormValidation {
    val name = input.kcmc.trim()
    if (name.isEmpty()) return ExamFormValidation.Invalid("请填写科目名称")

    val date = parseExamDate(input.ksrq)
        ?: return ExamFormValidation.Invalid("请选择或输入正确的考试日期（如 2026-12-30）")

    val start = parseExamTime(input.kskssj)
    val end = parseExamTime(input.ksjssj)
    if (start == null || end == null) {
        return ExamFormValidation.Invalid("请填写正确的开始和结束时间（如 08:30）")
    }
    if (!end.isAfter(start)) {
        return ExamFormValidation.Invalid("结束时间必须晚于开始时间")
    }

    val place = input.jsmc.trim()
    if (place.isEmpty()) return ExamFormValidation.Invalid("请填写考试地点")

    return ExamFormValidation.Valid(
        LocalExamEntity(
            id = editId ?: UUID.randomUUID().toString(),
            kcmc = name,
            ksrq = date.format(ISO_DATE),
            kskssj = start.format(HH_MM),
            ksjssj = end.format(HH_MM),
            xqmc = input.xqmc.trim().ifBlank { null },
            jxlmc = input.jxlmc.trim().ifBlank { null },
            jsmc = place,
            zwh = input.zwh.trim().ifBlank { null },
            kspcmc = input.kspcmc.trim().ifBlank { null },
            ksxz = input.ksxz.trim().ifBlank { null },
            createdAt = createdAt ?: System.currentTimeMillis(),
        ),
    )
}

/** 本地添加/编辑考试页：必填 科目名称/时间/地点，其余选填；退出账号后本地数据会丢失。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddExamScreen(
    editExam: LocalExamEntity?,
    onSave: (LocalExamEntity) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler(onBack = onBack)

    var kcmc by remember(editExam) { mutableStateOf(editExam?.kcmc.orEmpty()) }
    var ksrq by remember(editExam) { mutableStateOf(editExam?.ksrq ?: LocalDate.now().format(ISO_DATE)) }
    var kskssj by remember(editExam) { mutableStateOf(editExam?.kskssj ?: "08:30") }
    var ksjssj by remember(editExam) { mutableStateOf(editExam?.ksjssj ?: "10:30") }
    var jsmc by remember(editExam) { mutableStateOf(editExam?.jsmc.orEmpty()) }
    var xqmc by remember(editExam) { mutableStateOf(editExam?.xqmc.orEmpty()) }
    var jxlmc by remember(editExam) { mutableStateOf(editExam?.jxlmc.orEmpty()) }
    var zwh by remember(editExam) { mutableStateOf(editExam?.zwh.orEmpty()) }
    var ksxz by remember(editExam) { mutableStateOf(editExam?.ksxz.orEmpty()) }
    var kspcmc by remember(editExam) { mutableStateOf(editExam?.kspcmc.orEmpty()) }
    var error by remember { mutableStateOf<String?>(null) }

    var showDatePicker by remember { mutableStateOf(false) }
    var showStartTimePicker by remember { mutableStateOf(false) }
    var showEndTimePicker by remember { mutableStateOf(false) }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                title = { Text(if (editExam == null) "添加考试" else "编辑考试") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Surface(
                color = MaterialTheme.colorScheme.tertiaryContainer,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Icon(
                        Icons.Default.Info,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp).padding(top = 1.dp),
                        tint = MaterialTheme.colorScheme.onTertiaryContainer,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        "提示：手动添加的考试仅保存在本机，不会上传到学校服务器；退出当前账号后，自己添加的考试会丢失。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                    )
                }
            }

            Text(
                "必填信息",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.primary,
            )

            OutlinedTextField(
                value = kcmc,
                onValueChange = { kcmc = it; error = null },
                label = { Text("科目名称 *") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = ksrq,
                onValueChange = { ksrq = it; error = null },
                label = { Text("考试日期 *") },
                placeholder = { Text("yyyy-MM-dd") },
                singleLine = true,
                trailingIcon = {
                    IconButton(onClick = { showDatePicker = true }) {
                        Icon(Icons.Default.CalendarToday, contentDescription = "选择日期")
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = kskssj,
                    onValueChange = { kskssj = it; error = null },
                    label = { Text("开始时间 *") },
                    placeholder = { Text("08:30") },
                    singleLine = true,
                    trailingIcon = {
                        IconButton(onClick = { showStartTimePicker = true }) {
                            Icon(Icons.Default.Schedule, contentDescription = "选择开始时间")
                        }
                    },
                    modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    value = ksjssj,
                    onValueChange = { ksjssj = it; error = null },
                    label = { Text("结束时间 *") },
                    placeholder = { Text("10:30") },
                    singleLine = true,
                    trailingIcon = {
                        IconButton(onClick = { showEndTimePicker = true }) {
                            Icon(Icons.Default.Schedule, contentDescription = "选择结束时间")
                        }
                    },
                    modifier = Modifier.weight(1f),
                )
            }

            OutlinedTextField(
                value = jsmc,
                onValueChange = { jsmc = it; error = null },
                label = { Text("考试地点 *") },
                placeholder = { Text("如 天山堂 C302") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            Spacer(Modifier.height(4.dp))
            Text(
                "选填信息",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            OutlinedTextField(
                value = xqmc,
                onValueChange = { xqmc = it },
                label = { Text("校区（选填）") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("榆中校区", "城关校区").forEach { campus ->
                    FilterChip(
                        selected = xqmc.trim() == campus,
                        onClick = { xqmc = if (xqmc.trim() == campus) "" else campus },
                        label = { Text(campus) },
                    )
                }
            }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = jxlmc,
                    onValueChange = { jxlmc = it },
                    label = { Text("教学楼（选填）") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    value = zwh,
                    onValueChange = { zwh = it },
                    label = { Text("座位号（选填）") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
            }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = ksxz,
                    onValueChange = { ksxz = it },
                    label = { Text("考试性质（选填）") },
                    placeholder = { Text("如 正常考试") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    value = kspcmc,
                    onValueChange = { kspcmc = it },
                    label = { Text("批次/备注（选填）") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
            }

            error?.let { msg ->
                Text(
                    msg,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            Spacer(Modifier.height(4.dp))
            Button(
                onClick = {
                    when (
                        val res = validateExamForm(
                            ExamFormInput(
                                kcmc = kcmc,
                                ksrq = ksrq,
                                kskssj = kskssj,
                                ksjssj = ksjssj,
                                jsmc = jsmc,
                                xqmc = xqmc,
                                jxlmc = jxlmc,
                                zwh = zwh,
                                ksxz = ksxz,
                                kspcmc = kspcmc,
                            ),
                            editId = editExam?.id,
                            createdAt = editExam?.createdAt,
                        )
                    ) {
                        is ExamFormValidation.Valid -> onSave(res.entity)
                        is ExamFormValidation.Invalid -> error = res.message
                    }
                },
                modifier = Modifier.fillMaxWidth().height(46.dp),
            ) {
                Text("保存考试")
            }
        }
    }

    if (showDatePicker) {
        val initialMillis = remember(ksrq) {
            (parseExamDate(ksrq) ?: LocalDate.now())
                .atStartOfDay(ZoneOffset.UTC)
                .toInstant()
                .toEpochMilli()
        }
        val datePickerState = rememberDatePickerState(initialSelectedDateMillis = initialMillis)
        DatePickerDialog(
            onDismissRequest = { showDatePicker = false },
            confirmButton = {
                TextButton(
                    onClick = {
                        datePickerState.selectedDateMillis?.let { millis ->
                            // DatePicker 返回 UTC 毫秒时间戳，必须按 UTC 转换以防跨时区偏移一天
                            ksrq = Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC).toLocalDate().format(ISO_DATE)
                            error = null
                        }
                        showDatePicker = false
                    },
                ) { Text("确定") }
            },
            dismissButton = {
                TextButton(onClick = { showDatePicker = false }) { Text("取消") }
            },
        ) {
            DatePicker(state = datePickerState)
        }
    }

    if (showStartTimePicker) {
        ExamTimePickerDialog(
            title = "选择开始时间",
            initialTime = parseExamTime(kskssj) ?: LocalTime.of(8, 30),
            onDismiss = { showStartTimePicker = false },
            onConfirm = { picked ->
                kskssj = picked.format(HH_MM)
                error = null
                showStartTimePicker = false
            },
        )
    }

    if (showEndTimePicker) {
        ExamTimePickerDialog(
            title = "选择结束时间",
            initialTime = parseExamTime(ksjssj) ?: LocalTime.of(10, 30),
            onDismiss = { showEndTimePicker = false },
            onConfirm = { picked ->
                ksjssj = picked.format(HH_MM)
                error = null
                showEndTimePicker = false
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ExamTimePickerDialog(
    title: String,
    initialTime: LocalTime,
    onDismiss: () -> Unit,
    onConfirm: (LocalTime) -> Unit,
) {
    val state = rememberTimePickerState(
        initialHour = initialTime.hour,
        initialMinute = initialTime.minute,
        is24Hour = true,
    )
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title, style = MaterialTheme.typography.titleMedium) },
        text = { TimePicker(state = state) },
        confirmButton = {
            TextButton(onClick = { onConfirm(LocalTime.of(state.hour, state.minute)) }) {
                Text("确定")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}
