package li.lyc.lzuapp.ui.exam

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
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import li.lyc.lzuapp.data.api.model.ExamRecord
import li.lyc.lzuapp.data.repo.ExamRepository
import li.lyc.lzuapp.ui.common.AppSurfaceCard
import li.lyc.lzuapp.ui.common.EmptyStateBox
import li.lyc.lzuapp.ui.common.ErrorStateBox
import li.lyc.lzuapp.ui.common.LoadingStateBox
import li.lyc.lzuapp.ui.common.StatusBadge
import li.lyc.lzuapp.util.ActionCooldown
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

internal fun buildExamItems(
    records: List<ExamRecord>,
    today: LocalDate = LocalDate.now(),
    nowTime: LocalTime = LocalTime.now(),
): List<ExamItemUi> {
    val items = records.map { record ->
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
        ExamItemUi(
            record = record,
            phase = phase,
            daysUntil = days,
            badgeText = badge,
            locationText = formatExamLocation(record.xqmc, record.jxlmc, record.jsmc, record.zwh),
            parsedDate = date,
            parsedStart = start,
        )
    }

    return items.sortedWith { a, b ->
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

    private val cooldown = ActionCooldown()
    private var loadJob: Job? = null

    init {
        load()
    }

    fun load() {
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            _uiState.value = _uiState.value.copy(loading = true, error = null)
            when (val r = repo.exams()) {
                is ExamRepository.ExamResult.Ok -> {
                    val items = buildExamItems(r.data)
                    val firstSem = r.data.firstOrNull { !it.xn.isNullOrBlank() || !it.xq.isNullOrBlank() }
                    val semesterLabel = firstSem?.let { rec ->
                        val year = rec.xn?.trim()?.takeIf { it.isNotEmpty() }?.let { "${it}年" }
                        val term = rec.xq?.trim()?.takeIf { it.isNotEmpty() }
                        listOfNotNull(year, term).joinToString(" ").ifBlank { null }
                    }
                    _uiState.value = ExamUiState(
                        loading = false,
                        error = null,
                        semesterLabel = semesterLabel,
                        items = items,
                    )
                }
                is ExamRepository.ExamResult.Err -> {
                    _uiState.value = _uiState.value.copy(loading = false, error = r.message)
                }
            }
        }
    }

    fun refresh() {
        if (!cooldown.tryAcquire()) return
        load()
    }
}

/** 考试安排页：概览汇总 + 倒计时状态排序的考试卡片列表 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ExamScreen(
    repository: ExamRepository,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    vm: ExamViewModel = viewModel(factory = remember(repository) { viewModelFactory { ExamViewModel(repository) } }),
) {
    val state by vm.uiState.collectAsStateWithLifecycle()

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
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
                },
            )
        },
    ) { padding ->
        val bodyMod = modifier.fillMaxSize().padding(padding)
        when {
            state.loading -> LoadingStateBox(bodyMod)
            state.error != null -> ErrorStateBox(state.error.orEmpty(), onRetry = vm::load, modifier = bodyMod)
            state.items.isEmpty() -> EmptyStateBox("暂无考试安排", bodyMod)
            else -> LazyColumn(
                bodyMod,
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
                // 使用默认位置 key，避免同一门课出现多场次时 key 冲突
                items(state.items) { item ->
                    ExamCard(item)
                }
            }
        }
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
private fun ExamCard(item: ExamItemUi) {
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

    AppSurfaceCard {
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
                item.badgeText?.let { badge ->
                    Spacer(Modifier.width(8.dp))
                    StatusBadge(text = badge, containerColor = badgeBg, contentColor = badgeFg)
                }
            }
            val meta = listOfNotNull(
                r.kcb?.trim()?.takeIf { it.isNotEmpty() && it != item.badgeText },
                r.kspcmc?.trim()?.takeIf { it.isNotEmpty() },
                r.ksxz?.trim()?.takeIf { it.isNotEmpty() },
            ).joinToString(" · ")
            if (meta.isNotEmpty()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    meta,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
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
