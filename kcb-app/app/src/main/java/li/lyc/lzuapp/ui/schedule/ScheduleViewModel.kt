package li.lyc.lzuapp.ui.schedule

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import li.lyc.lzuapp.data.AuthStore
import li.lyc.lzuapp.data.db.CourseEntity
import li.lyc.lzuapp.data.db.ExamDao
import li.lyc.lzuapp.data.db.ScheduleExamEntity
import li.lyc.lzuapp.data.db.SemesterEntity
import li.lyc.lzuapp.data.repo.CourseRefreshResult
import li.lyc.lzuapp.data.repo.CourseRepository
import li.lyc.lzuapp.data.repo.CourseSyncWarning
import li.lyc.lzuapp.data.repo.SyncFailReason
import li.lyc.lzuapp.data.repo.SyncResult
import li.lyc.lzuapp.util.ActionCooldown

data class ScheduleUiState(
    val semesterLoaded: Boolean = false,
    val currentWeek: Int = 1,
    val totalWeeks: Int = 20,
    /** 当前学期开始日期（校历 ksrq），用于推算每周日期列与今日高亮 */
    val semesterStart: String? = null,
    val loading: Boolean = false,
    val refreshing: Boolean = false,
    val error: String? = null,
    /** 同步状态小字（同步成功/同步失败/登录状态失效/无网络） */
    val syncStatusText: String = "",
    /** 同步状态是否为失败（红色显示） */
    val syncStatusError: Boolean = false,
    /** 是否显示午1/午2（13、14 节） */
    val showNoonClasses: Boolean = false,
    /** 是否显示已隐藏的课程（false = 彻底不渲染；内存态，重进 App 恢复关闭） */
    val showHiddenCourses: Boolean = false,
    val resolvingCourseSync: Boolean = false,
)

class ScheduleViewModel(
    private val repo: CourseRepository,
    private val authStore: AuthStore? = null,
    private val examDao: ExamDao? = null,
) : ViewModel() {

    private val _uiState = MutableStateFlow(ScheduleUiState())
    val uiState: StateFlow<ScheduleUiState> = _uiState.asStateFlow()

    val courseSyncWarning: StateFlow<CourseSyncWarning?> = repo.observeCourseSyncWarning()
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /**
     * 同步状态播报（一次性事件，Snackbar 用）。
     * Channel 缓冲：收集器未订阅时事件不丢失（如 App 启动时的"同步中"），
     * 消费后不残留，重建收集（如深色切换重建 Activity）不会重播旧事件。
     */
    private val _syncEvents = Channel<String>(Channel.BUFFERED)
    val syncEvents = _syncEvents.receiveAsFlow()

    private fun announce(text: String) {
        _syncEvents.trySend(text)
    }

    /** 当前学期校历（云端 getXlxx） */
    val semester: StateFlow<SemesterEntity?> = repo.observeSemester()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /** 隐藏的系统课程：kch -> 隐藏周集合（0 = 全部周） */
    val hidden: StateFlow<Map<String, Set<Int>>> = repo.observeHidden()
        .map { list -> list.groupBy({ it.kch }, { it.week }).mapValues { (_, v) -> v.toSet() } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    /** 本地导入到课表的考试安排（纯本地展示，不上传服务器） */
    val scheduleExams: StateFlow<List<ScheduleExamEntity>> =
        (examDao?.observeScheduleExams() ?: flowOf(emptyList()))
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** 当前学期课程：按校历 (xn, xqm) 过滤；学期字段缺失的历史数据归入显示，避免误隐藏 */
    val courses: StateFlow<List<CourseEntity>> =
        combine(repo.observeCourses(), repo.observeSemester()) { cs, sem ->
            if (sem == null) cs
            else cs.filter { c ->
                c.xn == null || c.xqm == null ||
                    (c.xn == sem.xn && c.xqm == sem.xqm?.toIntOrNull())
            }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    init {
        // 午间课开关不持久化：杀进程重进后恢复为不显示
        // 离线启动：用本地校历补自定义课的学期归属，避免归属缺失导致不可见
        viewModelScope.launch { repo.backfillMissingSemester() }
        // 周次/总周数/学期开始日期：随校历联动。
        // 仅在校历实体内容变化时重置周次（忽略 updatedAt 时间戳）；
        // 导入考试周若超出校历总周数，仅扩展 totalWeeks 上限（不重置用户当前选周）
        var lastSem: SemesterEntity? = null
        var firstSem = true
        viewModelScope.launch {
            combine(repo.observeSemester(), scheduleExams) { sem, exams -> sem to exams }
                .collect { (sem, exams) ->
                    val baseWeeks = sem?.totalWeeks?.coerceAtLeast(1) ?: 20
                    val maxExamWeek = exams.mapNotNull { placeScheduleExam(it, sem?.semesterStart)?.week }
                        .maxOrNull()?.coerceAtMost(30) ?: 0
                    val effectiveWeeks = maxOf(baseWeeks, maxExamWeek)
                    val semChanged = firstSem || sem?.copy(updatedAt = 0L) != lastSem?.copy(updatedAt = 0L)
                    if (semChanged) {
                        firstSem = false
                        lastSem = sem
                        _uiState.value = _uiState.value.copy(
                            semesterLoaded = true,
                            currentWeek = (sem?.currentWeek ?: 1).coerceIn(1, effectiveWeeks),
                            totalWeeks = effectiveWeeks,
                            semesterStart = sem?.semesterStart,
                        )
                    } else if (effectiveWeeks != _uiState.value.totalWeeks) {
                        _uiState.value = _uiState.value.copy(
                            totalWeeks = effectiveWeeks,
                            currentWeek = _uiState.value.currentWeek.coerceIn(1, effectiveWeeks),
                        )
                    }
                }
        }
        viewModelScope.launch {
            // 未登录（刚安装/已退出）时不发起同步：登录态 false→true 边沿触发静默刷新，
            // 避免登录前误报"登录状态失效"、且登录后无需手动刷新。
            // VM 是 Activity 作用域，退出重登后不重建——必须持续收集边沿而非一次性 first；
            // 首次已是登录态时 lastLoggedIn 初值 false，同样只触发一次。
            // silentRefresh 自带 tryLock 去重，边沿连发/与手动刷新并发安全。
            var lastLoggedIn = false
            authStore?.state?.collect { s ->
                if (s.isLoggedIn && !lastLoggedIn) {
                    _uiState.value = _uiState.value.copy(loading = true, syncStatusText = "同步中")
                    announce("同步中")
                    finishRefresh(repo.silentRefresh(), silent = true)
                }
                lastLoggedIn = s.isLoggedIn
            }
        }
    }

    fun setShowNoonClasses(show: Boolean) {
        // 仅内存态：不写 DataStore（重进 App 恢复为关闭）
        _uiState.value = _uiState.value.copy(showNoonClasses = show)
    }

    fun setShowHiddenCourses(show: Boolean) {
        // 仅内存态：不写 DataStore（重进 App 恢复为关闭）
        _uiState.value = _uiState.value.copy(showHiddenCourses = show)
    }

    /** 500ms 静默冷却：防连点 */
    private val refreshCooldown = ActionCooldown()
    private val deleteCooldown = ActionCooldown()
    private val hideCooldown = ActionCooldown()

    fun refresh() {
        val state = _uiState.value
        if (state.loading || state.refreshing ||
            state.resolvingCourseSync || courseSyncWarning.value != null ||
            !refreshCooldown.tryAcquire()
        ) return
        _uiState.value = state.copy(refreshing = true, error = null, syncStatusText = "同步中", syncStatusError = false)
        announce("同步中")
        viewModelScope.launch {
            finishRefresh(repo.forceRefresh(), silent = false)
        }
    }

    private suspend fun finishRefresh(result: CourseRefreshResult, silent: Boolean) {
        val status = when (result) {
            SyncResult.Success -> "同步成功"
            is SyncResult.Failed -> result.statusText()
            CourseRefreshResult.AwaitingDecision -> "待确认"
        }
        val error = (result as? SyncResult.Failed)?.message?.takeUnless { silent && hasLocalData() }
        _uiState.value = _uiState.value.copy(
            loading = false, refreshing = false, error = error,
            syncStatusText = status, syncStatusError = result is SyncResult.Failed,
        )
        if (result != CourseRefreshResult.AwaitingDecision) announce(status)
    }

    fun resolveCourseSync(warning: CourseSyncWarning, merge: Boolean) {
        if (_uiState.value.resolvingCourseSync || courseSyncWarning.value !== warning) return
        _uiState.value = _uiState.value.copy(resolvingCourseSync = true, error = null, syncStatusError = false)
        viewModelScope.launch {
            val result = repo.resolveCourseSync(warning, merge)
            val status = when (result) {
                SyncResult.Success -> if (merge) "课表已合并" else "已忽略本次同步"
                is SyncResult.Failed -> result.message
            }
            _uiState.value = _uiState.value.copy(
                resolvingCourseSync = false,
                error = (result as? SyncResult.Failed)?.message,
                syncStatusText = status,
                syncStatusError = result is SyncResult.Failed,
            )
            announce(status)
        }
    }

    /** 删除自定义课程（云端失败时提示） */
    fun deleteCourse(course: CourseEntity) {
        if (!deleteCooldown.tryAcquire()) return
        viewModelScope.launch {
            val r = repo.deleteCustomCourse(course)
            if (r is SyncResult.Failed) {
                _uiState.value = _uiState.value.copy(error = r.message)
            }
        }
    }

    // ---------- 隐藏系统课程（纯本地） ----------

    fun hideCourse(course: CourseEntity, weeks: Set<Int>) {
        if (!hideCooldown.tryAcquire()) return
        viewModelScope.launch { repo.hideCourse(course.kch, weeks) }
    }

    fun unhideCourse(course: CourseEntity, weeks: Set<Int>) {
        if (!hideCooldown.tryAcquire()) return
        viewModelScope.launch { repo.unhideCourse(course.kch, weeks) }
    }

    fun unhideCourseAll(course: CourseEntity) {
        if (!hideCooldown.tryAcquire()) return
        viewModelScope.launch { repo.unhideCourseAll(course.kch) }
    }

    fun removeScheduleExam(id: String) {
        if (!deleteCooldown.tryAcquire()) return
        viewModelScope.launch { examDao?.deleteScheduleExam(id) }
    }

    fun setWeek(week: Int) {
        val s = _uiState.value
        if (week in 1..s.totalWeeks) {
            _uiState.value = s.copy(currentWeek = week)
        }
    }

    private suspend fun hasLocalData(): Boolean =
        repo.observeCourses().first().isNotEmpty()
}

/** 同步结果 -> 状态小字 */
private fun SyncResult.Failed.statusText(): String = when (reason) {
    SyncFailReason.LOGIN -> "登录状态失效"
    SyncFailReason.NETWORK -> "无网络"
    SyncFailReason.OTHER -> "同步失败"
}
