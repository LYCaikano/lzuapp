package li.lyc.lzuapp.ui.exam

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.EventAvailable
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import li.lyc.lzuapp.data.api.model.ExamRecord
import li.lyc.lzuapp.data.db.LocalExamEntity
import li.lyc.lzuapp.data.db.ScheduleExamEntity
import li.lyc.lzuapp.data.repo.ExamRepository
import li.lyc.lzuapp.ui.common.AppSurfaceCard
import li.lyc.lzuapp.ui.common.EmptyStateBox
import li.lyc.lzuapp.ui.common.ErrorStateBox
import li.lyc.lzuapp.ui.common.LoadingStateBox
import li.lyc.lzuapp.ui.common.StatusBadge
import li.lyc.lzuapp.ui.schedule.formatScheduleExamLocation
import li.lyc.lzuapp.util.ActionCooldown
import li.lyc.lzuapp.util.sha256Hex
import li.lyc.lzuapp.util.viewModelFactory
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

enum class ExamPhase { ONGOING, TODAY, UPCOMING, UNKNOWN, PAST }

data class ExamItemUi(
    val record: ExamRecord,
    val phase: ExamPhase,
    val daysUntil: Long?,
    val badgeText: String?,
    val locationText: String,
    val parsedDate: LocalDate?,
    val parsedStart: LocalTime?,
    val scheduleId: String = "",
    val isLocal: Boolean = false,
    val localEntity: LocalExamEntity? = null,
    val inSchedule: Boolean = false,
)

private val DATE_FORMATTERS = listOf(
    DateTimeFormatter.ofPattern("yyyy-MM-dd"),
    DateTimeFormatter.ofPattern("yyyy/MM/dd"),
    DateTimeFormatter.ofPattern("yyyyMMdd"),
)
private val TIME_FORMATTERS = listOf(
    DateTimeFormatter.ofPattern("H:mm:ss"),
    DateTimeFormatter.ofPattern("H:mm"),
)

internal fun parseExamDate(raw: String?): LocalDate? {
    val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val token = trimmed.substringBefore(' ').substringBefore('T').trim()
    for (fmt in DATE_FORMATTERS) {
        runCatching { return LocalDate.parse(token, fmt) }
    }
    return null
}

internal fun parseExamTime(raw: String?): LocalTime? {
    val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    for (fmt in TIME_FORMATTERS) {
        runCatching { return LocalTime.parse(trimmed, fmt) }
    }
    return null
}

internal fun formatExamLocation(
    xqmc: String?,
    jxlmc: String?,
    jsmc: String?,
    zwh: String?,
): String {
    val parts = mutableListOf<String>()
    val campus = xqmc?.trim()?.takeIf { it.isNotEmpty() }
    val building = jxlmc?.trim()?.takeIf { it.isNotEmpty() }
    val room = jsmc?.trim()?.takeIf { it.isNotEmpty() }
    val seat = zwh?.trim()?.takeIf { it.isNotEmpty() }
    if (campus != null) parts.add(campus)
    if (building != null && (room == null || !room.contains(building))) parts.add(building)
    if (room != null) parts.add(room)
    if (seat != null) parts.add("${seat}座")
    return parts.joinToString(" · ")
}

private fun LocalExamEntity.toExamRecord(): ExamRecord = ExamRecord(
    kcmc = kcmc,
    kcb = kcb,
    kspcmc = kspcmc,
    ksrq = ksrq,
    kskssj = kskssj,
    ksjssj = ksjssj,
    xqmc = xqmc,
    jxlmc = jxlmc,
    jsmc = jsmc,
    zwh = zwh,
    ksxz = ksxz,
)

private fun remoteScheduleId(r: ExamRecord): String {
    val raw = listOf(r.kcmc, r.ksrq, r.kskssj, r.ksjssj, r.jsmc, r.kcb).joinToString("|") { it.orEmpty() }
    return "remote:${sha256Hex(raw.toByteArray(Charsets.UTF_8))}"
}

internal fun ExamItemUi.toScheduleExamOrNull(): ScheduleExamEntity? {
    val date = parsedDate ?: return null
    val start = parsedStart ?: return null
    val end = parseExamTime(record.ksjssj) ?: return null
    if (!end.isAfter(start)) return null
    val fmtTime = DateTimeFormatter.ofPattern("HH:mm")
    val scheduleLocation = formatScheduleExamLocation(
        formatExamLocation(
            xqmc = null,
            jxlmc = record.jxlmc,
            jsmc = record.jsmc,
            zwh = record.zwh,
        ),
    ).ifBlank { "地点待定" }
    return ScheduleExamEntity(
        id = scheduleId.ifBlank { remoteScheduleId(record) },
        kcmc = record.kcmc?.trim()?.takeIf { it.isNotEmpty() } ?: "未命名考试",
        ksrq = date.format(DateTimeFormatter.ofPattern("yyyy-MM-dd")),
        kskssj = start.format(fmtTime),
        ksjssj = end.format(fmtTime),
        location = scheduleLocation,
        kcb = record.kcb,
        kspcmc = record.kspcmc,
        ksxz = record.ksxz,
    )
}

internal fun buildExamItems(
    records: List<ExamRecord>,
    today: LocalDate = LocalDate.now(),
    nowTime: LocalTime = LocalTime.now(),
    localExams: List<LocalExamEntity> = emptyList(),
    importedIds: Set<String> = emptySet(),
): List<ExamItemUi> {
    fun buildOne(record: ExamRecord, local: LocalExamEntity?): ExamItemUi {
        val date = parseExamDate(record.ksrq)
        val start = parseExamTime(record.kskssj)
        val end = parseExamTime(record.ksjssj)
        val (phase, days, badge) = when {
            date == null -> Triple(ExamPhase.UNKNOWN, null, record.kcb?.trim()?.takeIf { it.isNotEmpty() })
            date.isAfter(today) -> {
                val d = ChronoUnit.DAYS.between(today, date)
                Triple(ExamPhase.UPCOMING, d, if (d == 1L) "明天" else "${d}天后")
            }
            date.isBefore(today) -> Triple(ExamPhase.PAST, ChronoUnit.DAYS.between(today, date), "已结束")
            else -> when {
                end != null && nowTime.isAfter(end) -> Triple(ExamPhase.PAST, 0L, "已结束")
                start != null && !nowTime.isBefore(start) -> Triple(ExamPhase.ONGOING, 0L, "考试中")
                else -> Triple(ExamPhase.TODAY, 0L, "今天")
            }
        }
        val schedId = if (local != null) "local:${local.id}" else remoteScheduleId(record)
        return ExamItemUi(
            record = record,
            phase = phase,
            daysUntil = days,
            badgeText = badge,
            locationText = formatExamLocation(record.xqmc, record.jxlmc, record.jsmc, record.zwh),
            parsedDate = date,
            parsedStart = start,
            scheduleId = schedId,
            isLocal = local != null,
            localEntity = local,
            inSchedule = schedId in importedIds,
        )
    }

    val all = records.map { buildOne(it, null) } + localExams.map { buildOne(it.toExamRecord(), it) }
    return all.sortedWith { a, b ->
        val phaseCmp = a.phase.ordinal.compareTo(b.phase.ordinal)
        if (phaseCmp != 0) return@sortedWith phaseCmp
        when (a.phase) {
            ExamPhase.PAST -> {
                val dateCmp = compareValues(b.parsedDate, a.parsedDate)
                if (dateCmp != 0) dateCmp else compareValues(b.parsedStart, a.parsedStart)
            }
            ExamPhase.UNKNOWN -> 0
            else -> {
                val dateCmp = compareValues(a.parsedDate, b.parsedDate)
                if (dateCmp != 0) dateCmp else compareValues(a.parsedStart, b.parsedStart)
            }
        }
    }
}

data class ExamUiState(
    val loading: Boolean = true,
    val error: String? = null,
    val semesterLabel: String? = null,
    val items: List<ExamItemUi> = emptyList(),
) {
    val pendingCount: Int
        get() = items.count { it.phase == ExamPhase.ONGOING || it.phase == ExamPhase.TODAY || it.phase == ExamPhase.UPCOMING }

    val importedCount: Int
        get() = items.count { it.inSchedule }

    val nextLabel: String
        get() {
            val next = items.firstOrNull {
                it.phase == ExamPhase.ONGOING || it.phase == ExamPhase.TODAY || it.phase == ExamPhase.UPCOMING
            }
            if (next != null) return next.badgeText ?: "待考"
            return if (items.isNotEmpty() && items.all { it.phase == ExamPhase.PAST }) "已结束" else "—"
        }
}

class ExamViewModel(private val repo: ExamRepository) : ViewModel() {

    private val _uiState = MutableStateFlow(ExamUiState())
    val uiState: StateFlow<ExamUiState> = _uiState.asStateFlow()

    private val _events = Channel<String>(Channel.BUFFERED)
    val events = _events.receiveAsFlow()

    private val cooldown = ActionCooldown()
    private var loadJob: Job? = null

    private var remoteRecords: List<ExamRecord> = emptyList()
    private var localExams: List<LocalExamEntity> = emptyList()
    private var importedIds: Set<String> = emptySet()
    private var semesterStart: String? = null
    private var remoteLoading = true
    private var remoteError: String? = null

    init {
        viewModelScope.launch {
            repo.observeLocalExams().collect { list ->
                localExams = list
                publish()
            }
        }
        viewModelScope.launch {
            repo.observeScheduleExams().collect { list ->
                importedIds = list.mapTo(mutableSetOf()) { it.id }
                publish()
            }
        }
        viewModelScope.launch {
            repo.observeSemester().collect { sem ->
                semesterStart = sem?.semesterStart
            }
        }
        load()
    }

    private fun publish() {
        val items = buildExamItems(
            records = remoteRecords,
            localExams = localExams,
            importedIds = importedIds,
        )
        val firstSem = remoteRecords.firstOrNull { !it.xn.isNullOrBlank() || !it.xq.isNullOrBlank() }
        val semesterLabel = firstSem?.let { rec ->
            val year = rec.xn?.trim()?.takeIf { it.isNotEmpty() }?.let { "${it}年" }
            val term = rec.xq?.trim()?.takeIf { it.isNotEmpty() }
            listOfNotNull(year, term).joinToString(" ").ifBlank { null }
        }
        _uiState.value = ExamUiState(
            loading = remoteLoading && items.isEmpty(),
            error = remoteError,
            semesterLabel = semesterLabel,
            items = items,
        )
    }

    fun load() {
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            remoteLoading = true
            remoteError = null
            publish()
            when (val r = repo.exams()) {
                is ExamRepository.ExamResult.Ok -> {
                    remoteLoading = false
                    remoteError = null
                    remoteRecords = r.data
                    publish()
                }
                is ExamRepository.ExamResult.Err -> {
                    remoteLoading = false
                    remoteError = r.message
                    publish()
                }
            }
        }
    }

    fun refresh() {
        if (!cooldown.tryAcquire()) return
        load()
    }

    fun saveLocalExam(exam: LocalExamEntity) {
        viewModelScope.launch {
            repo.saveLocalExam(exam) { local ->
                formatScheduleExamLocation(
                    formatExamLocation(null, local.jxlmc, local.jsmc, local.zwh),
                ).ifBlank { "地点待定" }
            }
            _events.trySend("已保存「${exam.kcmc}」（仅本机保存）")
        }
    }

    fun deleteLocalExam(id: String) {
        viewModelScope.launch {
            repo.deleteLocalExam(id)
            _events.trySend("已删除自添考试")
        }
    }

    fun importAllToSchedule() {
        viewModelScope.launch {
            val semStart = parseExamDate(semesterStart)
            var skippedInvalid = 0
            var skippedOutOfSemester = 0
            val toImport = mutableListOf<ScheduleExamEntity>()
            for (item in _uiState.value.items) {
                val entity = item.toScheduleExamOrNull()
                if (entity == null) {
                    skippedInvalid++
                    continue
                }
                if (semStart != null) {
                    val days = ChronoUnit.DAYS.between(semStart, item.parsedDate)
                    if (days < 0 || days / 7 + 1 > 30) {
                        skippedOutOfSemester++
                        continue
                    }
                }
                toImport.add(entity)
            }
            if (toImport.isEmpty()) {
                _events.trySend("暂无可导入本学期课表的考试")
                return@launch
            }
            repo.importToSchedule(toImport)
            val extras = buildList {
                if (skippedOutOfSemester > 0) add("跳过 $skippedOutOfSemester 门不在本学期")
                if (skippedInvalid > 0) add("跳过 $skippedInvalid 门时间不完整")
            }
            val suffix = if (extras.isEmpty()) "" else "，${extras.joinToString("，")}"
            _events.trySend("已导入 ${toImport.size} 门考试到课表（仅本地保存$suffix）")
        }
    }

    fun toggleSingleInSchedule(item: ExamItemUi) {
        viewModelScope.launch {
            if (item.inSchedule) {
                repo.removeFromSchedule(item.scheduleId)
                _events.trySend("已从课表移出「${item.record.kcmc.orEmpty()}」")
            } else {
                val entity = item.toScheduleExamOrNull()
                if (entity == null) {
                    _events.trySend("该考试缺少完整日期或时间，无法导入课表")
                    return@launch
                }
                val semStart = parseExamDate(semesterStart)
                if (semStart != null) {
                    val days = ChronoUnit.DAYS.between(semStart, item.parsedDate)
                    if (days < 0 || days / 7 + 1 > 30) {
                        _events.trySend("该考试日期不在当前学期范围内，无法导入课表")
                        return@launch
                    }
                }
                repo.importToSchedule(listOf(entity))
                _events.trySend("已导入「${entity.kcmc}」到课表（仅本地保存）")
            }
        }
    }

    fun clearImportedExams() {
        viewModelScope.launch {
            repo.clearScheduleExams()
            _events.trySend("已清除课表中的考试安排")
        }
    }
}

/** 考试安排页：远端 + 本地自添考试合并展示，支持导入至本地课表 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ExamScreen(
    repository: ExamRepository,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    vm: ExamViewModel = viewModel(factory = remember(repository) { viewModelFactory { ExamViewModel(repository) } }),
) {
    val state by vm.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    var showAddPage by remember { mutableStateOf(false) }
    var editingExam by remember { mutableStateOf<LocalExamEntity?>(null) }
    var selectedItem by remember { mutableStateOf<ExamItemUi?>(null) }
    var confirmDeleteLocal by remember { mutableStateOf<LocalExamEntity?>(null) }
    var confirmClearSchedule by remember { mutableStateOf(false) }

    LaunchedEffect(vm) {
        vm.events.collect { snackbarHostState.showSnackbar(it) }
    }

    if (showAddPage) {
        AddExamScreen(
            editExam = editingExam,
            onSave = { entity ->
                vm.saveLocalExam(entity)
                showAddPage = false
                editingExam = null
            },
            onBack = {
                showAddPage = false
                editingExam = null
            },
            modifier = modifier,
        )
        return
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("考试安排")
                        state.semesterLabel?.let { sem ->
                            Text(
                                sem,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    IconButton(onClick = vm::refresh) {
                        Icon(Icons.Default.Refresh, contentDescription = "刷新")
                    }
                    IconButton(
                        onClick = {
                            editingExam = null
                            showAddPage = true
                        },
                    ) {
                        Icon(Icons.Default.Add, contentDescription = "添加考试")
                    }
                },
            )
        },
    ) { padding ->
        Column(modifier.fillMaxSize().padding(padding)) {
            if (state.error != null && state.items.isNotEmpty()) {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        "学校考试加载失败：${state.error}（仍显示本地自添考试）",
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                }
            }
            when {
                state.loading -> LoadingStateBox()
                state.error != null && state.items.isEmpty() ->
                    ErrorStateBox(state.error.orEmpty(), onRetry = vm::load)
                state.items.isEmpty() -> EmptyStateBox("暂无考试安排，可点右上角 + 手动添加")
                else -> LazyColumn(
                    Modifier.weight(1f).fillMaxWidth(),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    item {
                        Card(
                            Modifier.fillMaxWidth(),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
                        ) {
                            Row(
                                Modifier.fillMaxWidth().padding(16.dp),
                                horizontalArrangement = Arrangement.SpaceEvenly,
                            ) {
                                SummaryItem("总科目", state.items.size.toString())
                                SummaryItem("待考", state.pendingCount.toString())
                                SummaryItem("最近一场", state.nextLabel)
                            }
                        }
                    }
                    item {
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 2.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            FilledTonalButton(
                                onClick = vm::importAllToSchedule,
                                modifier = Modifier.weight(1f),
                            ) {
                                Icon(
                                    Icons.Default.EventAvailable,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(Modifier.width(6.dp))
                                Text("导入至课表")
                            }
                            if (state.importedCount > 0) {
                                TextButton(onClick = { confirmClearSchedule = true }) {
                                    Text("清除已导入(${state.importedCount})")
                                }
                            }
                        }
                    }
                    // 使用默认位置 key，避免同一门课出现多场次时 key 冲突
                    items(state.items) { item ->
                        ExamCard(item = item, onClick = { selectedItem = item })
                    }
                }
            }
        }
    }

    selectedItem?.let { item ->
        val r = item.record
        val timeText = listOfNotNull(
            r.ksrq?.trim()?.takeIf { it.isNotEmpty() },
            listOfNotNull(
                r.kskssj?.trim()?.takeIf { it.isNotEmpty() },
                r.ksjssj?.trim()?.takeIf { it.isNotEmpty() },
            ).joinToString(" – ").takeIf { it.isNotEmpty() },
        ).joinToString("  ")
        AlertDialog(
            onDismissRequest = { selectedItem = null },
            title = { Text(r.kcmc?.takeIf { it.isNotBlank() } ?: "考试详情", style = MaterialTheme.typography.titleMedium) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (item.isLocal) {
                        Text(
                            "来源：本地自添（仅本机保存，退出账号后丢失）",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.tertiary,
                        )
                    }
                    if (timeText.isNotEmpty()) {
                        Text("时间：$timeText", style = MaterialTheme.typography.bodyMedium)
                    }
                    if (item.locationText.isNotEmpty()) {
                        Text("地点：${item.locationText}", style = MaterialTheme.typography.bodyMedium)
                    }
                    r.kcb?.takeIf { it.isNotBlank() }?.let {
                        Text("编号：$it", style = MaterialTheme.typography.bodyMedium)
                    }
                    r.kspcmc?.takeIf { it.isNotBlank() }?.let {
                        Text("批次/备注：$it", style = MaterialTheme.typography.bodyMedium)
                    }
                    r.ksxz?.takeIf { it.isNotBlank() }?.let {
                        Text("考试性质：$it", style = MaterialTheme.typography.bodyMedium)
                    }
                }
            },
            confirmButton = {
                Row {
                    if (item.isLocal && item.localEntity != null) {
                        TextButton(
                            onClick = {
                                selectedItem = null
                                editingExam = item.localEntity
                                showAddPage = true
                            },
                        ) { Text("编辑") }
                    }
                    TextButton(
                        onClick = {
                            selectedItem = null
                            vm.toggleSingleInSchedule(item)
                        },
                    ) { Text(if (item.inSchedule) "移出课表" else "导入至课表") }
                }
            },
            dismissButton = {
                if (item.isLocal && item.localEntity != null) {
                    TextButton(
                        onClick = {
                            selectedItem = null
                            confirmDeleteLocal = item.localEntity
                        },
                    ) { Text("删除", color = MaterialTheme.colorScheme.error) }
                } else {
                    TextButton(onClick = { selectedItem = null }) { Text("关闭") }
                }
            },
        )
    }

    confirmDeleteLocal?.let { local ->
        AlertDialog(
            onDismissRequest = { confirmDeleteLocal = null },
            title = { Text("删除考试") },
            text = { Text("确定删除自添考试「${local.kcmc}」吗？若已导入课表也会一并移除。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmDeleteLocal = null
                        vm.deleteLocalExam(local.id)
                    },
                ) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDeleteLocal = null }) { Text("取消") }
            },
        )
    }

    if (confirmClearSchedule) {
        AlertDialog(
            onDismissRequest = { confirmClearSchedule = false },
            title = { Text("清除课表中的考试？") },
            text = { Text("仅移除课表中的考试显示块，不会删除考试安排列表中的记录。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmClearSchedule = false
                        vm.clearImportedExams()
                    },
                ) { Text("清除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { confirmClearSchedule = false }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun SummaryItem(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            value,
            fontWeight = FontWeight.Bold,
            fontSize = 20.sp,
            color = MaterialTheme.colorScheme.onPrimaryContainer,
        )
        Text(
            label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.78f),
        )
    }
}

@Composable
private fun ExamCard(item: ExamItemUi, onClick: () -> Unit) {
    val r = item.record
    val isPast = item.phase == ExamPhase.PAST
    val isActive = item.phase == ExamPhase.ONGOING || item.phase == ExamPhase.TODAY || item.phase == ExamPhase.UPCOMING
    val (badgeBg, badgeFg) = when (item.phase) {
        ExamPhase.ONGOING, ExamPhase.TODAY ->
            MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.error
        ExamPhase.UPCOMING ->
            MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.primary
        ExamPhase.PAST, ExamPhase.UNKNOWN ->
            MaterialTheme.colorScheme.surfaceVariant to MaterialTheme.colorScheme.onSurfaceVariant
    }

    AppSurfaceCard(modifier = Modifier.clickable(onClick = onClick)) {
        Column(Modifier.fillMaxWidth().padding(14.dp)) {
            Row(verticalAlignment = Alignment.Top) {
                Text(
                    r.kcmc?.takeIf { it.isNotBlank() } ?: "未命名课程",
                    Modifier.weight(1f),
                    fontWeight = FontWeight.Medium,
                    color = if (isPast) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (item.isLocal) {
                    Spacer(Modifier.width(6.dp))
                    StatusBadge(
                        text = "我",
                        containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                    )
                }
                item.badgeText?.let { badge ->
                    Spacer(Modifier.width(6.dp))
                    StatusBadge(text = badge, containerColor = badgeBg, contentColor = badgeFg)
                }
            }
            val meta = listOfNotNull(
                r.kcb?.trim()?.takeIf { it.isNotEmpty() && it != item.badgeText },
                r.kspcmc?.trim()?.takeIf { it.isNotEmpty() },
                r.ksxz?.trim()?.takeIf { it.isNotEmpty() },
                "已在课表".takeIf { item.inSchedule },
            ).joinToString(" · ")
            if (meta.isNotEmpty()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    meta,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (item.inSchedule) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            val timeRange = listOfNotNull(
                r.kskssj?.trim()?.takeIf { it.isNotEmpty() },
                r.ksjssj?.trim()?.takeIf { it.isNotEmpty() },
            ).joinToString(" – ")
            val timeText = listOfNotNull(
                r.ksrq?.trim()?.takeIf { it.isNotEmpty() },
                timeRange.takeIf { it.isNotEmpty() },
            ).joinToString("  ")
            if (timeText.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        Icons.Default.Schedule,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = if (isActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        timeText,
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = if (isActive) FontWeight.Medium else FontWeight.Normal,
                        color = if (isActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (item.locationText.isNotEmpty()) {
                Spacer(Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        Icons.Default.LocationOn,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        item.locationText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}
