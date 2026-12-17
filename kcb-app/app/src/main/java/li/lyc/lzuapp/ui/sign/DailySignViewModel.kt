package li.lyc.lzuapp.ui.sign

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import li.lyc.lzuapp.data.SignPhotoLibrary
import li.lyc.lzuapp.data.repo.FdmCategory
import li.lyc.lzuapp.data.repo.FdmRepository
import li.lyc.lzuapp.data.repo.FdmSignDetail
import li.lyc.lzuapp.data.repo.FdmSignRepository
import li.lyc.lzuapp.data.repo.FdmSignTask
import li.lyc.lzuapp.util.ActionCooldown
import li.lyc.lzuapp.util.GeoTransform
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class DailySignUiState(
    val checking: Boolean = true,
    val loading: Boolean = false,
    val refreshing: Boolean = false,
    val refreshStatusText: String = "",
    val refreshStatusError: Boolean = false,
    val error: String? = null,
    /** 今日日常签到任务（按服务端数组分类） */
    val tasks: List<FdmSignTask> = emptyList(),
    /** 当前绑定任务 */
    val signTask: FdmSignTask? = null,
    val signDetail: FdmSignDetail? = null,
    val locating: Boolean = false,
    val locateFailed: Boolean = false,
    val deviceLng: Double? = null,
    val deviceLat: Double? = null,
    val deviceLocAt: Long? = null,
    val deviceAccuracyM: Int? = null,
    val pickedLng: Double? = null,
    val pickedLat: Double? = null,
    val pickedAt: Long? = null,
    val photoBytes: ByteArray? = null,
    val photoThumb: Bitmap? = null,
    val signing: Boolean = false,
    val updating: Boolean = false,
    val signLibrary: List<File> = emptyList(),
    /** 附加填写项：fieldWid -> 选中的 itemWid */
    val extraSelection: Map<String, String> = emptyMap(),
    /** 附加填写项选到「其他」时的自填文本：fieldWid -> 文本 */
    val extraOtherText: Map<String, String> = emptyMap(),
) {
    val currentTasks: List<FdmSignTask> get() = tasks

    /** 有效签到坐标（BD-09，与围栏同坐标系）：选点优先，否则设备 GPS；都无为 null */
    val effectiveBd09: DoubleArray?
        get() = if (pickedLng != null && pickedLat != null) {
            GeoTransform.gcj02ToBd09(pickedLng, pickedLat)
        } else if (deviceLng != null && deviceLat != null) {
            GeoTransform.wgs84ToBd09(deviceLng, deviceLat)
        } else null
}

class DailySignViewModel(
    private val repo: FdmSignRepository,
    app: Context,
) : ViewModel() {

    private val photoLibrary = SignPhotoLibrary(app)

    private val _uiState = MutableStateFlow(DailySignUiState())
    val uiState: StateFlow<DailySignUiState> = _uiState.asStateFlow()

    private val _events = Channel<String>(Channel.BUFFERED)
    val events = _events.receiveAsFlow()

    fun notify(message: String) {
        _events.trySend(message)
    }

    private fun announce(text: String) {
        _events.trySend(text)
    }

    private val refreshCooldown = ActionCooldown(1_000L)
    private val actionCooldown = ActionCooldown(500L)
    private val enterCooldown = ActionCooldown(5_000L)
    private val detailRefreshCooldown = ActionCooldown(500L)
    private val loadMutex = Mutex()

    init {
        repo.log("sign VM init: checkLoginState")
        refreshLibrary()
        viewModelScope.launch {
            when (val r = repo.checkLoginState()) {
                is FdmSignRepository.FdmResult.Ok -> {
                    _uiState.value = _uiState.value.copy(checking = false)
                    loadAll()
                }
                is FdmSignRepository.FdmResult.Err ->
                    _uiState.value = _uiState.value.copy(checking = false, error = r.message)
            }
        }
    }

    fun refresh() {
        if (!refreshCooldown.tryAcquire()) return
        repo.log("sign refresh: forceRelogin 开始")
        announce("刷新中")
        _uiState.value = _uiState.value.copy(
            refreshing = true, error = null,
            refreshStatusText = "刷新中", refreshStatusError = false,
        )
        viewModelScope.launch {
            try {
                when (val r = repo.forceRelogin()) {
                    is FdmSignRepository.FdmResult.Ok -> {
                        val err = loadAllInternal()
                        _uiState.value = _uiState.value.copy(
                            refreshStatusText = err ?: "刷新成功",
                            refreshStatusError = err != null,
                        )
                        announce(err ?: "刷新成功")
                    }
                    is FdmSignRepository.FdmResult.Err -> {
                        _uiState.value = _uiState.value.copy(
                            error = r.message,
                            refreshStatusText = r.message, refreshStatusError = true,
                        )
                        announce(r.message)
                    }
                }
            } finally {
                _uiState.value = _uiState.value.copy(refreshing = false)
            }
        }
    }

    fun onEnterPage() {
        if (!enterCooldown.tryAcquire()) return
        val s = _uiState.value
        if (s.checking || s.loading || s.refreshing) return
        viewModelScope.launch {
            when (val r = repo.checkLoginState()) {
                is FdmSignRepository.FdmResult.Ok -> loadAll()
                is FdmSignRepository.FdmResult.Err ->
                    _uiState.value = _uiState.value.copy(error = r.message)
            }
        }
    }

    fun retry() {
        _uiState.value = DailySignUiState()
        viewModelScope.launch {
            when (val r = repo.checkLoginState()) {
                is FdmSignRepository.FdmResult.Ok -> {
                    _uiState.value = _uiState.value.copy(checking = false)
                    loadAll()
                }
                is FdmSignRepository.FdmResult.Err ->
                    _uiState.value = _uiState.value.copy(checking = false, error = r.message)
            }
        }
    }

    private fun currentMonth(): String = SimpleDateFormat("yyyy-MM", Locale.US).format(Date())
    private fun today(): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    private fun loadAll(manual: Boolean = false) {
        if (_uiState.value.loading) return
        viewModelScope.launch {
            val err = loadAllInternal()
            if (manual && err != null) announce(err)
        }
    }

    private suspend fun loadAllInternal(): String? = loadMutex.withLock {
        _uiState.value = _uiState.value.copy(loading = true, error = null)
        return@withLock try {
            val daily = repo.dailyTasks()
            val month = repo.monthData(currentMonth())
            val dailyTasks = (daily as? FdmSignRepository.FdmResult.Ok)?.data.orEmpty()
            val monthTasks = (month as? FdmSignRepository.FdmResult.Ok)?.data
                ?.firstOrNull { it.dayInMonth == today() }?.tasks.orEmpty()
            // 服务端 getStuSignInfosInOneDay 在部分情况下（如任务已结束/已签到）返回空，
            // 用本月记录里的今日任务兜底并去重
            val merged = mergeTasks(dailyTasks, monthTasks)
            val err = when {
                daily is FdmSignRepository.FdmResult.Err &&
                    month is FdmSignRepository.FdmResult.Err -> daily.message
                daily is FdmSignRepository.FdmResult.Err && monthTasks.isEmpty() -> daily.message
                merged.isEmpty() && month is FdmSignRepository.FdmResult.Err -> month.message
                else -> null
            }
            _uiState.value = _uiState.value.copy(tasks = merged, error = err)
            bindSignTask()
            err
        } finally {
            _uiState.value = _uiState.value.copy(loading = false)
        }
    }

    private fun mergeTasks(a: List<FdmSignTask>, b: List<FdmSignTask>): List<FdmSignTask> {
        val seen = mutableSetOf<String>()
        return (a + b).filter { t ->
            val key = if (t.signInstanceWid.isNotEmpty()) t.signInstanceWid
            else "${t.taskName}|${t.timeRange}"
            seen.add(key)
        }
    }

    /** 绑定当前任务：可签优先 > 未签 > 首个 */
    private fun bindSignTask() {
        val s = _uiState.value
        val cur = s.currentTasks
        val task = cur.firstOrNull { it.signableNow }
            ?: cur.firstOrNull { it.category == FdmCategory.UNSIGNED }
            ?: cur.firstOrNull()
        if (sameTask(task, s.signTask)) {
            if (task != s.signTask) {
                val categoryChanged = task?.category != s.signTask?.category
                _uiState.value = _uiState.value.copy(
                    signTask = task,
                    updating = if (task?.category == FdmCategory.SIGNED) false else _uiState.value.updating,
                )
                if (categoryChanged && task != null) reloadDetail(task)
            }
            return
        }
        _uiState.value = _uiState.value.copy(
            signTask = task, signDetail = null, updating = false,
            pickedLng = null, pickedLat = null, pickedAt = null,
            photoBytes = null, photoThumb = null,
            extraSelection = emptyMap(), extraOtherText = emptyMap(),
        )
        if (task != null) reloadDetail(task)
    }

    fun refreshDetail() {
        if (!detailRefreshCooldown.tryAcquire()) return
        _uiState.value.signTask?.let { reloadDetail(it) }
    }

    private fun reloadDetail(task: FdmSignTask) {
        viewModelScope.launch {
            when (val r = repo.taskDetail(task)) {
                is FdmSignRepository.FdmResult.Ok ->
                    if (sameTask(task, _uiState.value.signTask)) {
                        _uiState.value = _uiState.value.copy(signDetail = r.data)
                    }
                is FdmSignRepository.FdmResult.Err -> announce(r.message)
            }
        }
    }

    private fun sameTask(a: FdmSignTask?, b: FdmSignTask?): Boolean {
        if (a == null || b == null) return a == b
        val aw = a.signInstanceWid
        val bw = b.signInstanceWid
        if (aw.isNotEmpty() && bw.isNotEmpty()) {
            if (aw != bw) return false
            val asw = a.stuSignWid
            val bsw = b.stuSignWid
            return asw.isEmpty() || bsw.isEmpty() || asw == bsw
        }
        return a.taskName == b.taskName && a.timeRange == b.timeRange
    }

    // ---------- 定位 / 选点 / 照片 ----------

    fun setLocating() {
        _uiState.value = _uiState.value.copy(locating = true, locateFailed = false)
    }

    fun onLocation(lng: Double, lat: Double, accuracyM: Int? = null) {
        _uiState.value = _uiState.value.copy(
            locating = false, locateFailed = false,
            deviceLng = lng, deviceLat = lat, deviceAccuracyM = accuracyM,
            deviceLocAt = System.currentTimeMillis(),
            pickedLng = null, pickedLat = null, pickedAt = null,
        )
    }

    fun onLocateFailed() {
        _uiState.value = _uiState.value.copy(locating = false, locateFailed = true)
        announce("定位失败：室内可能无 GPS 信号，可到窗边重试，或点地图手动选点")
    }

    fun setPickedPoint(lng: Double, lat: Double) {
        _uiState.value = _uiState.value.copy(
            pickedLng = lng, pickedLat = lat, pickedAt = System.currentTimeMillis(),
        )
    }

    fun onPhoto(bytes: ByteArray, thumb: Bitmap) {
        _uiState.value = _uiState.value.copy(photoBytes = bytes, photoThumb = thumb)
    }

    fun removePhoto() {
        _uiState.value = _uiState.value.copy(photoBytes = null, photoThumb = null)
    }

    // ---------- 照片库 ----------

    fun refreshLibrary() {
        viewModelScope.launch(Dispatchers.IO) {
            val files = photoLibrary.list()
            _uiState.value = _uiState.value.copy(signLibrary = files)
        }
    }

    fun addLibraryPhotos(uris: List<Uri>, resolver: ContentResolver) {
        if (uris.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            var added = 0
            uris.forEach { if (photoLibrary.add(resolver, it)) added++ }
            val files = photoLibrary.list()
            _uiState.value = _uiState.value.copy(signLibrary = files)
            announce(if (added > 0) "已添加 $added 张到照片库" else "图片读取失败，换一张试试")
        }
    }

    fun removeLibraryPhoto(file: File) {
        viewModelScope.launch(Dispatchers.IO) {
            photoLibrary.remove(file)
            _uiState.value = _uiState.value.copy(signLibrary = photoLibrary.list())
        }
    }

    // ---------- 附加填写项 ----------

    fun selectExtraItem(fieldWid: String, itemWid: String) {
        _uiState.value = _uiState.value.copy(
            extraSelection = _uiState.value.extraSelection + (fieldWid to itemWid),
        )
    }

    fun setExtraOtherText(fieldWid: String, text: String) {
        _uiState.value = _uiState.value.copy(
            extraOtherText = _uiState.value.extraOtherText + (fieldWid to text),
        )
    }

    /** 收集附加填写项；缺失/其他项为空时提示并返回 null */
    private fun collectExtraItems(detail: FdmSignDetail, s: DailySignUiState): List<Pair<String, String>>? {
        if (!detail.isNeedExtra) return emptyList()
        val out = mutableListOf<Pair<String, String>>()
        for (field in detail.extraFields) {
            val selected = s.extraSelection[field.wid]
            val item = field.items.firstOrNull { it.wid == selected }
            if (item == null) {
                announce("请先填写：${field.title}")
                return null
            }
            val value = if (item.isOther) {
                s.extraOtherText[field.wid].orEmpty().trim()
            } else {
                item.content
            }
            if (value.isEmpty()) {
                announce("请填写：${field.title}")
                return null
            }
            out += item.wid to value
        }
        return out
    }

    // ---------- 一键签到 ----------

    fun oneClickSign() {
        if (!actionCooldown.tryAcquire()) return
        val s = _uiState.value
        val task = s.signTask ?: return
        if (!s.updating && !task.signableNow) return
        if (s.updating && s.signDetail?.canUpdate != true) return
        if (s.signing) return
        val d = s.signDetail ?: run {
            announce("任务详情加载中，请稍后再试")
            return
        }
        d.unsupportedHint?.let {
            announce(it)
            return
        }
        if (d.fences.isEmpty()) {
            announce("该任务无签到范围信息，请用手动签到")
            return
        }
        if (d.isPhoto && s.signLibrary.isEmpty()) {
            announce("请先在下方照片库添加签到照片")
            return
        }
        val extraItems = collectExtraItems(d, s) ?: return
        _uiState.value = _uiState.value.copy(signing = true)
        viewModelScope.launch {
            val fence = d.fences.random()
            val (lng, lat) = FdmRepository.randomPointInFence(fence)
            val photo = if (d.isPhoto) {
                withContext(Dispatchers.IO) { photoLibrary.randomDisturbed() } ?: run {
                    _uiState.value = _uiState.value.copy(signing = false)
                    announce("照片库读取失败，请重试")
                    return@launch
                }
            } else null
            finishSign(d, lng, lat, isMalposition = false, photo, extraItems)
        }
    }

    // ---------- 手动签到 / 更新签到 ----------

    fun startUpdate() {
        val s = _uiState.value
        if (s.signTask?.category != FdmCategory.SIGNED) return
        if (s.signDetail?.canUpdate != true) {
            announce("该任务不允许更新签到")
            return
        }
        _uiState.value = _uiState.value.copy(updating = true)
    }

    fun cancelUpdate() {
        _uiState.value = _uiState.value.copy(updating = false)
    }

    fun confirmSign() {
        if (!actionCooldown.tryAcquire()) return
        val s = _uiState.value
        val task = s.signTask ?: return
        if (!s.updating && !task.signableNow) return
        if (s.updating && s.signDetail?.canUpdate != true) return
        if (s.signing) return
        val d = s.signDetail ?: run {
            announce("任务详情加载中，请稍后再试")
            return
        }
        d.unsupportedHint?.let {
            announce(it)
            return
        }
        val bd = s.effectiveBd09 ?: run {
            announce("请先获取当前位置或在地图上选点")
            return
        }
        if (d.isPhoto && s.photoBytes == null) {
            announce("请先拍照或从相册选择照片")
            return
        }
        val malposition = d.fences.isNotEmpty() && !FdmRepository.inAnyFence(d.fences, bd[0], bd[1])
        if (malposition && !d.allowOutOfFence) {
            announce("不在签到范围内，该任务不允许范围外签到")
            return
        }
        val extraItems = collectExtraItems(d, s) ?: return
        _uiState.value = _uiState.value.copy(signing = true)
        viewModelScope.launch {
            finishSign(d, bd[0], bd[1], malposition, s.photoBytes, extraItems)
        }
    }

    private suspend fun finishSign(
        d: FdmSignDetail,
        lng: Double,
        lat: Double,
        isMalposition: Boolean,
        photo: ByteArray?,
        extraItems: List<Pair<String, String>>,
    ) {
        val wasUpdating = _uiState.value.updating
        when (val r = repo.sign(d, lng, lat, isMalposition, reason = "", photo = photo, extraItems = extraItems)) {
            is FdmSignRepository.FdmResult.Ok -> {
                _uiState.value = _uiState.value.copy(
                    signing = false, updating = false,
                    pickedLng = null, pickedLat = null, pickedAt = null,
                    photoBytes = null, photoThumb = null,
                )
                announce(if (wasUpdating) "更新成功" else "签到成功")
                loadAll()
                _uiState.value.signTask?.let { reloadDetail(it) }
            }
            is FdmSignRepository.FdmResult.Err -> {
                _uiState.value = _uiState.value.copy(signing = false)
                announce(r.message)
            }
        }
    }
}
