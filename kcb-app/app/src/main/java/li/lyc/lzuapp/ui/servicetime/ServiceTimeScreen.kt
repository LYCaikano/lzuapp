package li.lyc.lzuapp.ui.servicetime

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryScrollableTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import li.lyc.lzuapp.data.repo.ServiceTimeBlock
import li.lyc.lzuapp.data.repo.ServiceTimeRepository
import li.lyc.lzuapp.data.repo.ServiceTimeTab
import li.lyc.lzuapp.ui.common.AppSurfaceCard
import li.lyc.lzuapp.ui.common.EmptyStateBox
import li.lyc.lzuapp.ui.common.ErrorStateBox
import li.lyc.lzuapp.ui.common.LoadingStateBox
import li.lyc.lzuapp.util.ActionCooldown
import li.lyc.lzuapp.util.viewModelFactory
import kotlin.math.ceil
import kotlin.math.roundToInt

data class ServiceTimeUiState(
    val loading: Boolean = true,
    val refreshing: Boolean = false,
    val error: String? = null,
    val tabs: List<ServiceTimeTab> = emptyList(),
    val selectedTab: Int = 0,
    val fromCache: Boolean = false,
    val lastModified: String? = null,
    val staleNotice: String? = null,
)

class ServiceTimeViewModel(private val repo: ServiceTimeRepository) : ViewModel() {

    private val _uiState = MutableStateFlow(ServiceTimeUiState())
    val uiState: StateFlow<ServiceTimeUiState> = _uiState.asStateFlow()

    private val cooldown = ActionCooldown()
    private var loadJob: Job? = null

    init {
        load(useCacheFirst = true)
    }

    fun load(useCacheFirst: Boolean = false) {
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            if (useCacheFirst && _uiState.value.tabs.isEmpty()) {
                val cached = repo.readCache()
                if (cached != null) {
                    _uiState.value = ServiceTimeUiState(
                        loading = false,
                        refreshing = true,
                        tabs = cached.page.tabs,
                        selectedTab = 0,
                        fromCache = true,
                        lastModified = cached.lastModified,
                    )
                } else {
                    _uiState.value = _uiState.value.copy(loading = true, refreshing = false, error = null)
                }
            } else {
                val hasData = _uiState.value.tabs.isNotEmpty()
                _uiState.value = _uiState.value.copy(
                    loading = !hasData,
                    refreshing = hasData,
                    error = null,
                    staleNotice = null,
                )
            }

            when (val r = repo.fetch()) {
                is ServiceTimeRepository.ServiceTimeResult.Ok -> {
                    val safeIndex = if (r.page.tabs.isEmpty()) 0
                    else _uiState.value.selectedTab.coerceIn(0, r.page.tabs.lastIndex)
                    _uiState.value = ServiceTimeUiState(
                        loading = false,
                        refreshing = false,
                        error = null,
                        tabs = r.page.tabs,
                        selectedTab = safeIndex,
                        fromCache = r.fromCache,
                        lastModified = r.lastModified,
                        staleNotice = r.staleNotice,
                    )
                }
                is ServiceTimeRepository.ServiceTimeResult.Err -> {
                    _uiState.value = _uiState.value.copy(
                        loading = false,
                        refreshing = false,
                        error = r.message,
                    )
                }
            }
        }
    }

    fun selectTab(index: Int) {
        val tabs = _uiState.value.tabs
        if (tabs.isEmpty()) return
        val safe = index.coerceIn(0, tabs.lastIndex)
        if (_uiState.value.selectedTab != safe) {
            _uiState.value = _uiState.value.copy(selectedTab = safe)
        }
    }

    fun refresh() {
        if (!cooldown.tryAcquire()) return
        load(useCacheFirst = false)
    }
}

/** 服务时间页：纯原生渲染学校公开静态 HTML，支持离线缓存、单 Canvas 表格与长按复制 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ServiceTimeScreen(
    repository: ServiceTimeRepository,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    vm: ServiceTimeViewModel = viewModel(factory = remember(repository) { viewModelFactory { ServiceTimeViewModel(repository) } }),
) {
    val state by vm.uiState.collectAsStateWithLifecycle()

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("服务时间")
                        val subtitle = when {
                            !state.lastModified.isNullOrBlank() && state.fromCache ->
                                "更新日期：${state.lastModified}（缓存）"
                            !state.lastModified.isNullOrBlank() -> "更新日期：${state.lastModified}"
                            state.fromCache -> "离线缓存"
                            else -> null
                        }
                        if (subtitle != null) {
                            Text(
                                subtitle,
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
        Column(modifier.fillMaxSize().padding(padding)) {
            if (state.refreshing && state.tabs.isNotEmpty()) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            state.staleNotice?.let { notice ->
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        notice,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                }
            }
            when {
                state.loading -> LoadingStateBox()
                state.error != null && state.tabs.isEmpty() ->
                    ErrorStateBox(state.error.orEmpty(), onRetry = { vm.load(useCacheFirst = false) })
                state.tabs.isEmpty() -> EmptyStateBox("暂无服务时间数据")
                else -> {
                    val safeIndex = state.selectedTab.coerceIn(0, state.tabs.lastIndex)
                    val listState = rememberLazyListState()
                    LaunchedEffect(safeIndex) { listState.scrollToItem(0) }
                    PrimaryScrollableTabRow(
                        selectedTabIndex = safeIndex,
                        edgePadding = 12.dp,
                    ) {
                        state.tabs.forEachIndexed { index, tab ->
                            Tab(
                                selected = index == safeIndex,
                                onClick = { vm.selectTab(index) },
                                text = {
                                    Text(
                                        tab.title,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                },
                            )
                        }
                    }
                    val activeTab = state.tabs[safeIndex]
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        contentPadding = PaddingValues(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        itemsIndexed(
                            activeTab.blocks,
                            key = { idx, _ -> "${safeIndex}_$idx" },
                            contentType = { _, block -> block::class.simpleName },
                        ) { _, block ->
                            when (block) {
                                is ServiceTimeBlock.Tip -> TipCard(block.text)
                                is ServiceTimeBlock.Table -> ServiceTableCard(block)
                                is ServiceTimeBlock.Note -> SelectionContainer {
                                    Text(
                                        block.text,
                                        modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        textAlign = TextAlign.Center,
                                    )
                                }
                                is ServiceTimeBlock.InfoBox -> InfoBoxCard(block)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TipCard(text: String) {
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
            SelectionContainer {
                Text(
                    text,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                )
            }
        }
    }
}

@Composable
private fun InfoBoxCard(box: ServiceTimeBlock.InfoBox) {
    AppSurfaceCard {
        SelectionContainer {
            Column(
                Modifier.fillMaxWidth().padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    box.title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.primary,
                )
                box.paragraphs.forEach { para ->
                    Text(
                        para,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun ServiceTableCard(table: ServiceTimeBlock.Table) {
    AppSurfaceCard {
        Column(Modifier.fillMaxWidth()) {
            table.title?.let { title ->
                Box(
                    Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.primaryContainer)
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                ) {
                    Text(
                        title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
            }
            table.intro?.let { intro ->
                SelectionContainer {
                    Text(
                        intro,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (table.rowCount > 0 && table.colCount > 0 && table.cells.isNotEmpty()) {
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val density = LocalDensity.current
                    val colWeights = remember(table) { computeColumnWeights(table) }
                    val totalWeight = colWeights.sum().coerceAtLeast(1f)
                    val baseUnitDp = if (table.colCount <= 4) 64.dp else 84.dp
                    val minTableWidth = baseUnitDp * table.colCount
                    val needsScroll = minTableWidth > maxWidth
                    val tableWidthDp = if (needsScroll) minTableWidth else maxWidth
                    val tableWidthPx = with(density) { tableWidthDp.toPx() }.coerceAtLeast(1f)
                    // 使用 List<Int> 以确保 remember 依赖按结构相等比较
                    val colWidthsPx: List<Int> = remember(colWeights, tableWidthPx) {
                        val widths = MutableList(colWeights.size) { 1 }
                        var used = 0
                        for (i in colWeights.indices) {
                            val w = if (i == colWeights.lastIndex) {
                                (tableWidthPx.roundToInt() - used).coerceAtLeast(1)
                            } else {
                                (tableWidthPx * colWeights[i] / totalWeight).roundToInt().coerceAtLeast(1)
                            }
                            widths[i] = w
                            used += w
                        }
                        widths
                    }

                    Column(Modifier.fillMaxWidth()) {
                        val gridModifier = if (needsScroll) {
                            Modifier.horizontalScroll(rememberScrollState())
                        } else {
                            Modifier.fillMaxWidth()
                        }
                        Box(gridModifier) {
                            ServiceTableGrid(
                                table = table,
                                colWidthsPx = colWidthsPx,
                            )
                        }
                        if (needsScroll) {
                            Text(
                                "← 左右滑动查看完整表格 · 长按单元格复制 →",
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 6.dp),
                                textAlign = TextAlign.Center,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
            table.footer?.let { footer ->
                Spacer(Modifier.height(2.dp))
                SelectionContainer {
                    Text(
                        footer,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

private fun computeColumnWeights(table: ServiceTimeBlock.Table): List<Float> {
    val maxLens = IntArray(table.colCount) { 4 }
    for (cell in table.cells) {
        if (cell.colSpan != 1 || cell.col !in 0 until table.colCount) continue
        val longestLine = cell.text.lineSequence().maxOfOrNull { it.length } ?: 0
        if (longestLine > maxLens[cell.col]) maxLens[cell.col] = longestLine
    }
    return List(table.colCount) { i ->
        // 近似权重：兼顾短列（时间）与长列（藏书种类/备注），避免极端宽度挤压
        (maxLens[i] / 6f).coerceIn(1f, 3.2f)
    }
}

private data class MeasuredCell(
    val x: Float,
    val y: Float,
    val w: Float,
    val h: Float,
    val row: Int,
    val col: Int,
    val rowSpan: Int,
    val colSpan: Int,
    val isHeader: Boolean,
    val text: String,
    val layoutResult: TextLayoutResult,
)

private data class MeasuredTable(
    val totalWidthPx: Int,
    val totalHeightPx: Int,
    val cells: List<MeasuredCell>,
)

@Composable
private fun ServiceTableGrid(
    table: ServiceTimeBlock.Table,
    colWidthsPx: List<Int>,
) {
    val borderColor = MaterialTheme.colorScheme.outlineVariant
    val headerBg = MaterialTheme.colorScheme.surfaceContainerHigh
    val headerFg = MaterialTheme.colorScheme.onSurface
    val evenRowBg = MaterialTheme.colorScheme.surfaceContainerLow
    val oddRowBg = MaterialTheme.colorScheme.surface
    val bodyFg = MaterialTheme.colorScheme.onSurface
    val baseBodyStyle = MaterialTheme.typography.bodySmall
    val headerStyle = remember(baseBodyStyle) {
        baseBodyStyle.copy(fontWeight = FontWeight.Medium, textAlign = TextAlign.Center)
    }
    val bodyStyle = remember(baseBodyStyle) {
        baseBodyStyle.copy(textAlign = TextAlign.Center)
    }

    val density = LocalDensity.current
    val context = LocalContext.current
    val strokePx = with(density) { 0.5.dp.toPx() }
    val cellPadHPx = with(density) { 8.dp.roundToPx() }
    val cellPadVPx = with(density) { 6.dp.roundToPx() }
    val minRowHeightPx = with(density) { 36.dp.roundToPx() }
    val textMeasurer = rememberTextMeasurer(cacheSize = 256)

    val measured = remember(table, colWidthsPx, headerStyle, bodyStyle, cellPadHPx, cellPadVPx, minRowHeightPx) {
        val rowHeights = IntArray(table.rowCount) { minRowHeightPx }
        val cellWidths = IntArray(table.cells.size)
        val layouts = arrayOfNulls<TextLayoutResult>(table.cells.size)

        // Pass 1：每个单元格仅测量一次文本，同时更新单行行高
        for (i in table.cells.indices) {
            val cell = table.cells[i]
            val endCol = (cell.col + cell.colSpan).coerceAtMost(colWidthsPx.size)
            var w = 0
            for (c in cell.col until endCol) w += colWidthsPx[c]
            w = w.coerceAtLeast(1)
            cellWidths[i] = w
            val innerW = (w - cellPadHPx * 2).coerceAtLeast(1)
            val layout = textMeasurer.measure(
                text = cell.text,
                style = if (cell.isHeader) headerStyle else bodyStyle,
                constraints = Constraints(maxWidth = innerW),
            )
            layouts[i] = layout
            if (cell.rowSpan == 1 && cell.row in rowHeights.indices) {
                val neededH = layout.size.height + cellPadVPx * 2
                if (neededH > rowHeights[cell.row]) rowHeights[cell.row] = neededH
            }
        }
        // Pass 2：跨行单元格不足时把超出高度均摊至所覆盖行
        for (i in table.cells.indices) {
            val cell = table.cells[i]
            if (cell.rowSpan <= 1) continue
            val layout = layouts[i] ?: continue
            val required = layout.size.height + cellPadVPx * 2
            val endRow = (cell.row + cell.rowSpan).coerceAtMost(table.rowCount)
            var current = 0
            for (r in cell.row until endRow) current += rowHeights[r]
            if (required > current) {
                val span = (endRow - cell.row).coerceAtLeast(1)
                val extraPerRow = ceil((required - current).toFloat() / span).toInt()
                for (r in cell.row until endRow) rowHeights[r] += extraPerRow
            }
        }

        val colOffsets = IntArray(colWidthsPx.size)
        for (c in 1 until colOffsets.size) colOffsets[c] = colOffsets[c - 1] + colWidthsPx[c - 1]
        val rowOffsets = IntArray(rowHeights.size)
        for (r in 1 until rowOffsets.size) rowOffsets[r] = rowOffsets[r - 1] + rowHeights[r - 1]

        val measuredCells = table.cells.mapIndexed { i, cell ->
            val endRow = (cell.row + cell.rowSpan).coerceAtMost(table.rowCount)
            var h = 0
            for (r in cell.row until endRow) h += rowHeights[r]
            MeasuredCell(
                x = colOffsets.getOrElse(cell.col) { 0 }.toFloat(),
                y = rowOffsets.getOrElse(cell.row) { 0 }.toFloat(),
                w = cellWidths[i].toFloat(),
                h = h.coerceAtLeast(1).toFloat(),
                row = cell.row,
                col = cell.col,
                rowSpan = cell.rowSpan,
                colSpan = cell.colSpan,
                isHeader = cell.isHeader,
                text = cell.text,
                layoutResult = requireNotNull(layouts[i]),
            )
        }
        MeasuredTable(
            totalWidthPx = colWidthsPx.sum().coerceAtLeast(1),
            totalHeightPx = rowHeights.sum().coerceAtLeast(1),
            cells = measuredCells,
        )
    }

    val canvasWidthDp = with(density) { measured.totalWidthPx.toDp() }
    val canvasHeightDp = with(density) { measured.totalHeightPx.toDp() }

    Canvas(
        modifier = Modifier
            .width(canvasWidthDp)
            .height(canvasHeightDp)
            .pointerInput(measured) {
                detectTapGestures(
                    onLongPress = { offset ->
                        val hit = measured.cells.firstOrNull { c ->
                            offset.x in c.x..(c.x + c.w) && offset.y in c.y..(c.y + c.h)
                        }
                        val value = hit?.text?.trim().orEmpty()
                        if (value.isNotEmpty()) {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            cm?.setPrimaryClip(ClipData.newPlainText("service_time", value))
                            val preview = if (value.length > 24) value.take(24) + "…" else value
                            Toast.makeText(context, "已复制：$preview", Toast.LENGTH_SHORT).show()
                        }
                    },
                )
            },
    ) {
        for (cell in measured.cells) {
            val bg = when {
                cell.isHeader -> headerBg
                cell.rowSpan == 1 && cell.row % 2 == 1 -> oddRowBg
                else -> evenRowBg
            }
            drawRect(
                color = bg,
                topLeft = Offset(cell.x, cell.y),
                size = Size(cell.w, cell.h),
            )
            if (cell.col + cell.colSpan < table.colCount) {
                val rx = cell.x + cell.w - strokePx / 2f
                drawLine(
                    color = borderColor,
                    start = Offset(rx, cell.y),
                    end = Offset(rx, cell.y + cell.h),
                    strokeWidth = strokePx,
                )
            }
            if (cell.row + cell.rowSpan < table.rowCount) {
                val by = cell.y + cell.h - strokePx / 2f
                drawLine(
                    color = borderColor,
                    start = Offset(cell.x, by),
                    end = Offset(cell.x + cell.w, by),
                    strokeWidth = strokePx,
                )
            }
            if (cell.text.isNotEmpty()) {
                val tx = cell.x + ((cell.w - cell.layoutResult.size.width) / 2f).coerceAtLeast(cellPadHPx.toFloat())
                val ty = cell.y + ((cell.h - cell.layoutResult.size.height) / 2f).coerceAtLeast(cellPadVPx.toFloat())
                drawText(
                    textLayoutResult = cell.layoutResult,
                    color = if (cell.isHeader) headerFg else bodyFg,
                    topLeft = Offset(tx, ty),
                )
            }
        }
    }
}
