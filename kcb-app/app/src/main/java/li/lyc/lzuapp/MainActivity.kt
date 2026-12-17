package li.lyc.lzuapp

import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.QrCode
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import li.lyc.lzuapp.data.db.CourseEntity
import li.lyc.lzuapp.net.NetAutoLogin
import li.lyc.lzuapp.theme.KcbTheme
import li.lyc.lzuapp.theme.ThemeColor
import li.lyc.lzuapp.theme.ThemeMode
import li.lyc.lzuapp.ui.addcourse.AddCourseScreen
import li.lyc.lzuapp.ui.apps.AppsScreen
import li.lyc.lzuapp.ui.dorm.DormScreen
import li.lyc.lzuapp.ui.dorm.DormViewModel
import li.lyc.lzuapp.ui.eval.EvalScreen
import li.lyc.lzuapp.ui.grade.GradeScreen
import li.lyc.lzuapp.ui.login.AGREEMENT_VERSION
import li.lyc.lzuapp.ui.login.LoginScreen
import li.lyc.lzuapp.ui.mail.MailScreen
import li.lyc.lzuapp.ui.net.NetScreen
import li.lyc.lzuapp.ui.sign.DailySignScreen
import li.lyc.lzuapp.ui.sign.DailySignViewModel
import li.lyc.lzuapp.ui.net.NetViewModel
import li.lyc.lzuapp.ui.profile.ProfileScreen
import li.lyc.lzuapp.ui.schedule.CourseSyncDialog
import li.lyc.lzuapp.ui.schedule.ScheduleScreen
import li.lyc.lzuapp.ui.schedule.ScheduleViewModel
import li.lyc.lzuapp.ui.update.UpdateDialogHost
import li.lyc.lzuapp.ui.update.UpdateViewModel
import li.lyc.lzuapp.ui.ykt.BillScreen
import li.lyc.lzuapp.ui.ykt.CashierActivity
import li.lyc.lzuapp.ui.ykt.ElecActivity
import li.lyc.lzuapp.ui.ykt.RechargeScreen
import li.lyc.lzuapp.ui.ykt.YktScreen
import li.lyc.lzuapp.util.parseWeekSet
import li.lyc.lzuapp.util.viewModelFactory

class MainActivity : ComponentActivity() {

    private val container: AppContainer by lazy { (application as KcbApplication).container }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // ComponentActivity 的 enableEdgeToEdge 使用 SystemBarStyle.auto，自动跟随系统深色切换
        // 系统栏图标颜色；App 内手动覆盖主题时由 KcbTheme 的 SideEffect 修正。
        enableEdgeToEdge()
        // 关闭导航栏半透明 scrim，让底栏颜色延伸到底部（edge-to-edge 规范）
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
        setContent {
            val authState by container.authStore.state.collectAsStateWithLifecycle(initialValue = null)
            val themeMode = ThemeMode.fromStorage(authState?.themeMode)
            val themeColor = ThemeColor.fromStorage(authState?.themeColor)
            // 登录页（及未登录加载态）无论系统深色/用户配色如何，一律蓝色浅色
            val loggedIn = authState?.isLoggedIn == true
            KcbTheme(
                themeMode = if (loggedIn) themeMode else ThemeMode.LIGHT,
                themeColor = if (loggedIn) themeColor else ThemeColor.BLUE,
            ) {
                var showAddCourse by remember { mutableStateOf(false) }
                var editCourse by remember { mutableStateOf<CourseEntity?>(null) }
                var showYktBill by remember { mutableStateOf(false) }
                var showYktRecharge by remember { mutableStateOf(false) }
                // 「应用」聚合页的子页面（查寝/校园网/成绩/邮箱/评教；宿舍电费是独立 Activity 见 onOpenElec）
                var showDorm by remember { mutableStateOf(false) }
                var showSign by remember { mutableStateOf(false) }
                var showNet by remember { mutableStateOf(false) }
                var showGrade by remember { mutableStateOf(false) }
                var showMail by remember { mutableStateOf(false) }
                var showEval by remember { mutableStateOf(false) }
                var dormVmActivated by remember { mutableStateOf(false) }
                var signVmActivated by remember { mutableStateOf(false) }
                var netVmActivated by remember { mutableStateOf(false) }
                var netAutoLoginSynced by remember { mutableStateOf(false) }
                var selectedTab by remember { mutableIntStateOf(0) }
                val snackbarHostState = remember { SnackbarHostState() }
                // 与课表页共享同一个 Activity 作用域 ViewModel（init 中触发静默更新）
                val scheduleVm: ScheduleViewModel = viewModel(
                    factory = remember(container) {
                        viewModelFactory { ScheduleViewModel(container.repository, container.authStore) }
                    },
                )
                val updateVm: UpdateViewModel = viewModel(
                    factory = remember(container) {
                        viewModelFactory { UpdateViewModel(container.updateRepository, container.authStore) }
                    },
                )
                val semester by scheduleVm.semester.collectAsStateWithLifecycle()
                val courseSyncWarning by scheduleVm.courseSyncWarning.collectAsStateWithLifecycle()

                // 同步状态播报提升到 Activity 层：切换 tab 不中断、不消失；每次停留 2 秒
                LaunchedEffect(Unit) {
                    scheduleVm.syncEvents.collect {
                        withTimeoutOrNull(2_000) { snackbarHostState.showSnackbar(it) }
                    }
                }
                // 查寝/校园网 ViewModel 延迟到首次进入对应页面时再创建，避免冷启动触发无关网络/磁盘初始化
                val dormVm: DormViewModel? = if (dormVmActivated || showDorm) {
                    viewModel(
                        factory = remember(container) {
                            viewModelFactory { DormViewModel(container.fdmRepository, applicationContext) }
                        },
                    )
                } else null
                if (dormVm != null) {
                    LaunchedEffect(dormVm) {
                        dormVm.events.collect {
                            withTimeoutOrNull(2_000) { snackbarHostState.showSnackbar(it) }
                        }
                    }
                }
                val signVm: DailySignViewModel? = if (signVmActivated || showSign) {
                    viewModel(
                        factory = remember(container) {
                            viewModelFactory { DailySignViewModel(container.fdmSignRepository, applicationContext) }
                        },
                    )
                } else null
                if (signVm != null) {
                    LaunchedEffect(signVm) {
                        signVm.events.collect {
                            withTimeoutOrNull(2_000) { snackbarHostState.showSnackbar(it) }
                        }
                    }
                }
                val netVm: NetViewModel? = if (netVmActivated || showNet) {
                    viewModel(
                        factory = remember(container) {
                            viewModelFactory { NetViewModel(container.netRepository, container.authStore) }
                        },
                    )
                } else null
                if (netVm != null) {
                    LaunchedEffect(netVm) {
                        netVm.events.collect {
                            withTimeoutOrNull(2_000) { snackbarHostState.showSnackbar(it) }
                        }
                    }
                }
                // 历史明文/v1 敏感字段一次性升级为 v2 信封加密（后台线程执行，已升级时直接跳过）
                LaunchedEffect(Unit) { container.authStore.migrateEncryption() }
                // 校园网自动登录 Wi-Fi 事件回调同步 + 启动自动检查更新（均复用已收集的 authState）
                LaunchedEffect(authState != null) {
                    val c = authState ?: return@LaunchedEffect
                    if (!netAutoLoginSynced) {
                        netAutoLoginSynced = true
                        NetAutoLogin.syncState(
                            this@MainActivity,
                            c.netAutoLogin && c.activeNetAccount != null,
                        )
                    }
                    updateVm.checkOnLaunch(c)
                }

                // 添加/编辑课程页：系统返回手势/返回键回到课表页（而非直接退出到桌面）
                BackHandler(enabled = showAddCourse) {
                    showAddCourse = false
                    editCourse = null
                }
                // 校园卡子页面返回（收银台是独立 Activity，见 onOpenCashier）
                BackHandler(enabled = showYktBill || showYktRecharge) {
                    showYktBill = false
                    showYktRecharge = false
                }
                // 「应用」子页面返回（查寝/校园网/成绩/邮箱/评教；邮箱与评教内部层级由各自的 BackHandler 优先接管）
                BackHandler(enabled = showDorm || showSign || showNet || showGrade || showMail || showEval) {
                    showDorm = false
                    showSign = false
                    showNet = false
                    showGrade = false
                    showMail = false
                    showEval = false
                }

                when {
                    authState == null -> {
                        // DataStore 首次读取中
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator()
                        }
                    }
                    authState?.isLoggedIn == true -> {
                        when {
                            // 子页面优先级：充值 > 账单 > 查寝 > 校园网 > 成绩 > 邮箱 > 评教 > 添加课程
                            showYktRecharge -> RechargeScreen(
                                repository = container.yktRepository,
                                onBack = { showYktRecharge = false },
                                onOpenCashier = { url ->
                                    startActivity(
                                        Intent(this@MainActivity, CashierActivity::class.java)
                                            .putExtra(CashierActivity.EXTRA_URL, url),
                                    )
                                },
                                modifier = Modifier.navigationBarsPadding(),
                            )
                            showYktBill -> BillScreen(
                                repository = container.yktRepository,
                                onBack = { showYktBill = false },
                                modifier = Modifier.navigationBarsPadding(),
                            )
                            showDorm -> Box(Modifier.fillMaxSize()) {
                                DormScreen(
                                    vm = checkNotNull(dormVm),
                                    onBack = { showDorm = false },
                                    modifier = Modifier.navigationBarsPadding(),
                                )
                                SnackbarHost(
                                    snackbarHostState,
                                    Modifier.align(Alignment.BottomCenter).safeDrawingPadding(),
                                )
                            }
                            showSign -> Box(Modifier.fillMaxSize()) {
                                DailySignScreen(
                                    vm = checkNotNull(signVm),
                                    onBack = { showSign = false },
                                    modifier = Modifier.navigationBarsPadding(),
                                )
                                SnackbarHost(
                                    snackbarHostState,
                                    Modifier.align(Alignment.BottomCenter).safeDrawingPadding(),
                                )
                            }
                            showNet -> Box(Modifier.fillMaxSize()) {
                                NetScreen(
                                    repository = container.netRepository,
                                    authStore = container.authStore,
                                    onAutoLoginChanged = { enabled ->
                                        NetAutoLogin.syncState(this@MainActivity, enabled)
                                    },
                                    onBack = { showNet = false },
                                    vm = checkNotNull(netVm),
                                    modifier = Modifier.navigationBarsPadding(),
                                )
                                SnackbarHost(
                                    snackbarHostState,
                                    Modifier.align(Alignment.BottomCenter).safeDrawingPadding(),
                                )
                            }
                            showGrade -> GradeScreen(
                                repository = container.gradeRepository,
                                onBack = { showGrade = false },
                                modifier = Modifier.navigationBarsPadding(),
                            )
                            showMail -> MailScreen(
                                repository = container.mailRepository,
                                onBack = { showMail = false },
                                modifier = Modifier.navigationBarsPadding(),
                            )
                            showEval -> EvalScreen(
                                repository = container.evalRepository,
                                onBack = { showEval = false },
                                modifier = Modifier.navigationBarsPadding(),
                            )
                            showAddCourse -> {
                                // 编辑历史学期课程时，周次选择器需覆盖该课程已有周次
                                val editMaxWeek = parseWeekSet(editCourse?.week).maxOrNull() ?: 0
                                AddCourseScreen(
                                    repository = container.repository,
                                    totalWeeks = maxOf(semester?.totalWeeks ?: 20, editMaxWeek),
                                    editCourse = editCourse,
                                    onBack = {
                                        showAddCourse = false
                                        editCourse = null
                                    },
                                    modifier = Modifier.navigationBarsPadding(),
                                )
                            }
                            else -> {
                                Scaffold(
                                    // 各子页面（TopAppBar/NavigationBar）自行处理系统栏 inset，外层不重复 padding
                                    contentWindowInsets = WindowInsets(0, 0, 0, 0),
                                    snackbarHost = { SnackbarHost(snackbarHostState) },
                                    bottomBar = {
                                        NavigationBar {
                                            NavigationBarItem(
                                                selected = selectedTab == 0,
                                                onClick = { selectedTab = 0 },
                                                icon = { Icon(Icons.Default.CalendarMonth, contentDescription = "课表") },
                                                label = { Text("课表") },
                                            )
                                            NavigationBarItem(
                                                selected = selectedTab == 1,
                                                onClick = { selectedTab = 1 },
                                                icon = { Icon(Icons.Default.QrCode, contentDescription = "校园卡") },
                                                label = { Text("校园卡") },
                                            )
                                            NavigationBarItem(
                                                selected = selectedTab == 2,
                                                onClick = { selectedTab = 2 },
                                                icon = { Icon(Icons.Default.Apps, contentDescription = "应用") },
                                                label = { Text("应用") },
                                            )
                                            NavigationBarItem(
                                                selected = selectedTab == 3,
                                                onClick = { selectedTab = 3 },
                                                icon = { Icon(Icons.Default.Settings, contentDescription = "设置") },
                                                label = { Text("设置") },
                                            )
                                        }
                                    },
                                ) { padding ->
                                    when (selectedTab) {
                                        0 -> ScheduleScreen(
                                            onAddCourse = { showAddCourse = true },
                                            modifier = Modifier.padding(padding),
                                            vm = scheduleVm,
                                            onEditCourse = {
                                                editCourse = it
                                                showAddCourse = true
                                            },
                                        )
                                        1 -> YktScreen(
                                            repository = container.yktRepository,
                                            onRecharge = { showYktRecharge = true },
                                            onBills = { showYktBill = true },
                                            modifier = Modifier.padding(padding),
                                        )
                                        2 -> AppsScreen(
                                            authStore = container.authStore,
                                            onOpenDorm = {
                                                dormVmActivated = true
                                                showDorm = true
                                            },
                                            onOpenSign = {
                                                signVmActivated = true
                                                showSign = true
                                            },
                                            onOpenNet = {
                                                netVmActivated = true
                                                showNet = true
                                            },
                                            onOpenGrade = { showGrade = true },
                                            onOpenMail = { showMail = true },
                                            onOpenEval = { showEval = true },
                                            onOpenElec = {
                                                startActivity(Intent(this@MainActivity, ElecActivity::class.java))
                                            },
                                            modifier = Modifier.padding(padding),
                                        )
                                        else -> ProfileScreen(
                                            authStore = container.authStore,
                                            repository = container.repository,
                                            updateVm = updateVm,
                                            modifier = Modifier.padding(padding),
                                        )
                                    }
                                }
                            }
                        }
                    }
                    else -> {
                        val scope = rememberCoroutineScope()
                        LoginScreen(
                            repository = container.repository,
                            agreementUser = authState?.agreementUser.orEmpty(),
                            onAcceptAgreement = { u ->
                                KcbApplication.ensureAmapPrivacyAgreed(applicationContext)
                                // 存 "学号|协议版本"：协议修订后老用户登录需重新滑到底确认
                                scope.launch {
                                    container.authStore.saveAgreementUser("$u|$AGREEMENT_VERSION")
                                }
                            },
                            modifier = Modifier.safeDrawingPadding(),
                        )
                    }
                }
                if (loggedIn) {
                    courseSyncWarning?.let { warning ->
                        val scheduleState by scheduleVm.uiState.collectAsStateWithLifecycle()
                        CourseSyncDialog(
                            warning = warning,
                            resolving = scheduleState.resolvingCourseSync,
                            error = scheduleState.error,
                            onIgnore = { scheduleVm.resolveCourseSync(warning, merge = false) },
                            onMerge = { scheduleVm.resolveCourseSync(warning, merge = true) },
                        )
                    }
                }
                UpdateDialogHost(updateVm)
            }
        }
    }
}
