package li.lyc.lzuapp.ui.update

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import li.lyc.lzuapp.BuildConfig
import li.lyc.lzuapp.data.AuthStore
import li.lyc.lzuapp.data.repo.AppRelease
import li.lyc.lzuapp.data.repo.UpdateCheckResult
import li.lyc.lzuapp.data.repo.UpdateRepository
import li.lyc.lzuapp.data.repo.UpdateSource
import li.lyc.lzuapp.ui.common.StatusBadge
import java.io.File
import java.util.Locale

sealed interface UpdatePhase {
    data object Idle : UpdatePhase
    data class Available(
        val release: AppRelease,
        val fromAutoCheck: Boolean,
    ) : UpdatePhase
    data class Downloading(
        val release: AppRelease,
        val downloadedBytes: Long,
        val totalBytes: Long,
    ) : UpdatePhase
    data class ReadyToInstall(
        val release: AppRelease,
        val apkFile: File,
        val awaitingInstallPermission: Boolean = false,
    ) : UpdatePhase
    data class DownloadFailed(
        val release: AppRelease,
        val message: String,
    ) : UpdatePhase
}

data class UpdateUiState(
    val checking: Boolean = false,
    val manualStatusMessage: String? = null,
    val manualStatusError: Boolean = false,
    val phase: UpdatePhase = UpdatePhase.Idle,
)

class UpdateViewModel(
    private val repo: UpdateRepository,
    private val authStore: AuthStore,
) : ViewModel() {

    private val _uiState = MutableStateFlow(UpdateUiState())
    val uiState: StateFlow<UpdateUiState> = _uiState.asStateFlow()

    private val _installEvents = Channel<File>(Channel.BUFFERED)
    val installEvents = _installEvents.receiveAsFlow()

    private var autoCheckStarted = false
    private var checkJob: Job? = null
    private var downloadJob: Job? = null

    /**
     * 启动时自动检查更新（每个 Activity/VM 生命周期仅触发一次）：
     * - 默认使用 LZU 镜像源（仅最新正式版）；若用户开启了 Beta 更新，则走 GitHub 源
     * - 忽略已标记「忽略此版本」的版本号，直到下个版本发布后再提示
     * - 延迟 1.5s 异步执行并静默忽略网络/限流错误，不阻塞冷启动、不打扰用户
     */
    fun checkOnLaunch(auth: AuthStore.AuthState) {
        if (autoCheckStarted) return
        autoCheckStarted = true
        viewModelScope.launch { repo.cleanCachedApks() }
        if (!auth.autoCheckUpdate) return
        val source = if (auth.checkBetaUpdate) UpdateSource.GITHUB else UpdateSource.LZU_MIRROR
        val ignored = UpdateRepository.normalizeVersion(auth.ignoredUpdateVersion)
        checkJob?.cancel()
        checkJob = viewModelScope.launch {
            delay(1_500L)
            when (val r = repo.checkForUpdate(source = source, includeBeta = auth.checkBetaUpdate)) {
                is UpdateCheckResult.UpdateAvailable -> {
                    val remoteVer = UpdateRepository.normalizeVersion(r.release.version)
                    if (ignored.isNotEmpty() && ignored == remoteVer) return@launch
                    if (_uiState.value.phase is UpdatePhase.Idle) {
                        _uiState.value = _uiState.value.copy(
                            phase = UpdatePhase.Available(r.release, fromAutoCheck = true),
                        )
                    }
                }
                is UpdateCheckResult.UpToDate,
                is UpdateCheckResult.Error,
                -> Unit
            }
        }
    }

    /**
     * 设置页手动检查更新：
     * - 仅当用户手动打开「使用 LZU 镜像源」时才使用镜像源，否则走 GitHub 源
     * - 手动检查不受「忽略此版本」屏蔽，始终给出明确反馈
     */
    fun checkManually(auth: AuthStore.AuthState) {
        if (_uiState.value.checking) return
        val source = if (auth.useLzuMirror) UpdateSource.LZU_MIRROR else UpdateSource.GITHUB
        if (source == UpdateSource.GITHUB && auth.githubProxyEnabled &&
            UpdateRepository.normalizeProxyPrefix(auth.githubProxyUrl) == null
        ) {
            _uiState.value = _uiState.value.copy(
                manualStatusMessage = "已开启 GitHub 代理，请先填写并保存有效的代理地址",
                manualStatusError = true,
            )
            return
        }
        checkJob?.cancel()
        checkJob = viewModelScope.launch {
            _uiState.value = _uiState.value.copy(
                checking = true,
                manualStatusMessage = null,
                manualStatusError = false,
            )
            when (val r = repo.checkForUpdate(source = source, includeBeta = auth.checkBetaUpdate)) {
                is UpdateCheckResult.UpdateAvailable -> {
                    _uiState.value = _uiState.value.copy(
                        checking = false,
                        manualStatusMessage = null,
                        manualStatusError = false,
                        phase = UpdatePhase.Available(r.release, fromAutoCheck = false),
                    )
                }
                is UpdateCheckResult.UpToDate -> {
                    _uiState.value = _uiState.value.copy(
                        checking = false,
                        manualStatusMessage = "当前已是最新版本（v${r.currentVersion}，${source.label}）",
                        manualStatusError = false,
                    )
                }
                is UpdateCheckResult.Error -> {
                    _uiState.value = _uiState.value.copy(
                        checking = false,
                        manualStatusMessage = r.message,
                        manualStatusError = true,
                    )
                }
            }
        }
    }

    fun startDownload(release: AppRelease) {
        if (downloadJob?.isActive == true) return
        downloadJob = viewModelScope.launch {
            val auth = authStore.current()
            val proxyPrefix = if (release.source == UpdateSource.GITHUB && auth.githubProxyEnabled) {
                val normalized = UpdateRepository.normalizeProxyPrefix(auth.githubProxyUrl)
                if (normalized == null) {
                    _uiState.value = _uiState.value.copy(
                        phase = UpdatePhase.DownloadFailed(
                            release = release,
                            message = "已开启 GitHub 代理，请先在「设置 - 应用更新」中填写并保存有效的代理地址",
                        ),
                    )
                    return@launch
                }
                normalized
            } else null

            _uiState.value = _uiState.value.copy(
                phase = UpdatePhase.Downloading(release, downloadedBytes = 0L, totalBytes = release.apkSize),
            )
            val result = repo.downloadApk(release, githubProxyPrefix = proxyPrefix) { downloaded, total ->
                val cur = _uiState.value.phase
                if (cur is UpdatePhase.Downloading && cur.release.tagName == release.tagName) {
                    _uiState.value = _uiState.value.copy(
                        phase = cur.copy(downloadedBytes = downloaded, totalBytes = total),
                    )
                }
            }
            result.fold(
                onSuccess = { apkFile ->
                    _uiState.value = _uiState.value.copy(
                        phase = UpdatePhase.ReadyToInstall(release, apkFile),
                    )
                    _installEvents.trySend(apkFile)
                },
                onFailure = { e ->
                    _uiState.value = _uiState.value.copy(
                        phase = UpdatePhase.DownloadFailed(
                            release = release,
                            message = e.message?.ifBlank { null } ?: "下载失败，请稍后重试",
                        ),
                    )
                },
            )
        }
    }

    /** 忽略当前提示版本：写入持久化存储，在下个版本发布前自动检查不再弹出。 */
    fun ignoreVersion(release: AppRelease) {
        _uiState.value = _uiState.value.copy(phase = UpdatePhase.Idle)
        viewModelScope.launch {
            authStore.setIgnoredUpdateVersion(UpdateRepository.normalizeVersion(release.version))
        }
    }

    fun triggerInstall(apkFile: File) {
        _installEvents.trySend(apkFile)
    }

    fun markAwaitingInstallPermission(awaiting: Boolean) {
        val cur = _uiState.value.phase
        if (cur is UpdatePhase.ReadyToInstall) {
            _uiState.value = _uiState.value.copy(
                phase = cur.copy(awaitingInstallPermission = awaiting),
            )
        }
    }

    fun cancelDownload() {
        downloadJob?.cancel()
        downloadJob = null
        _uiState.value = _uiState.value.copy(phase = UpdatePhase.Idle)
    }

    fun dismissDialog() {
        if (_uiState.value.phase is UpdatePhase.Downloading) return
        _uiState.value = _uiState.value.copy(phase = UpdatePhase.Idle)
    }

    fun clearManualStatus() {
        _uiState.value = _uiState.value.copy(manualStatusMessage = null, manualStatusError = false)
    }
}

private fun formatFileSize(bytes: Long): String = when {
    bytes <= 0L -> ""
    bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
    bytes >= 1024L -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
    else -> "$bytes B"
}

private fun launchApkInstaller(context: Context, apkFile: File): Boolean = runCatching {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
    val intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, "application/vnd.android.package-archive")
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(intent)
}.isSuccess

private fun openReleaseInBrowser(context: Context, url: String) {
    val safeUrl = url.takeIf { it.startsWith("https://") } ?: UpdateRepository.RELEASES_WEB_URL
    val intent = Intent(Intent.ACTION_VIEW, safeUrl.toUri())
        .addCategory(Intent.CATEGORY_BROWSABLE)
    intent.selector = Intent(Intent.ACTION_VIEW, "https:".toUri())
        .addCategory(Intent.CATEGORY_BROWSABLE)
    try {
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(context, "未找到可用的浏览器", Toast.LENGTH_SHORT).show()
    }
}

/**
 * 全局应用更新弹窗宿主（挂在 MainActivity 根层）：
 * - 自动检查弹窗：左侧「忽略此版本」（下个版本前不再提示），右侧「更新」
 * - 手动检查弹窗：左侧「暂不更新」，右侧「更新」
 * - 应用内流式下载 APK 并实时展示进度，完成后自动申请权限并调起系统安装器
 */
@Composable
fun UpdateDialogHost(vm: UpdateViewModel) {
    val state by vm.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var pendingInstallFile by remember { mutableStateOf<File?>(null) }

    val unknownSourcesLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        val file = pendingInstallFile ?: return@rememberLauncherForActivityResult
        if (context.packageManager.canRequestPackageInstalls()) {
            pendingInstallFile = null
            vm.markAwaitingInstallPermission(false)
            if (!launchApkInstaller(context, file)) {
                Toast.makeText(context, "无法打开系统安装器，请稍后重试", Toast.LENGTH_SHORT).show()
            }
        }
    }

    LaunchedEffect(vm) {
        vm.installEvents.collect { apkFile ->
            if (context.packageManager.canRequestPackageInstalls()) {
                pendingInstallFile = null
                vm.markAwaitingInstallPermission(false)
                if (!launchApkInstaller(context, apkFile)) {
                    Toast.makeText(context, "无法打开系统安装器，请稍后重试", Toast.LENGTH_SHORT).show()
                }
            } else {
                pendingInstallFile = apkFile
                vm.markAwaitingInstallPermission(true)
                Toast.makeText(context, "请允许本应用安装未知应用，返回后将自动安装", Toast.LENGTH_LONG).show()
                val settingsIntent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    "package:${context.packageName}".toUri(),
                )
                runCatching { unknownSourcesLauncher.launch(settingsIntent) }.onFailure {
                    Toast.makeText(context, "请在系统设置中允许本应用安装未知应用", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    when (val phase = state.phase) {
        UpdatePhase.Idle -> Unit

        is UpdatePhase.Available -> {
            val release = phase.release
            val sizeLabel = formatFileSize(release.apkSize)
            AlertDialog(
                onDismissRequest = vm::dismissDialog,
                title = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("发现新版本 ${release.tagName}")
                        if (release.isBeta) {
                            StatusBadge(
                                text = "Beta",
                                containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                                contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                            )
                        } else if (release.source == UpdateSource.LZU_MIRROR) {
                            StatusBadge(
                                text = "LZU 镜像",
                                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                            )
                        }
                    }
                },
                text = {
                    Column(Modifier.fillMaxWidth()) {
                        Text(
                            buildString {
                                append("当前版本：v${BuildConfig.VERSION_NAME} → 最新版本：${release.tagName}")
                                if (sizeLabel.isNotEmpty()) append("（$sizeLabel）")
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(10.dp))
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(max = 260.dp)
                                .verticalScroll(rememberScrollState()),
                        ) {
                            Text(
                                release.body.ifBlank { "暂无更新说明" },
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                },
                confirmButton = {
                    Button(onClick = { vm.startDownload(release) }) {
                        Text("更新")
                    }
                },
                dismissButton = {
                    if (phase.fromAutoCheck) {
                        TextButton(onClick = { vm.ignoreVersion(release) }) {
                            Text("忽略此版本")
                        }
                    } else {
                        TextButton(onClick = vm::dismissDialog) {
                            Text("暂不更新")
                        }
                    }
                },
            )
        }

        is UpdatePhase.Downloading -> {
            val progress = if (phase.totalBytes > 0L) {
                (phase.downloadedBytes.toFloat() / phase.totalBytes.toFloat()).coerceIn(0f, 1f)
            } else null
            val pctText = progress?.let { "${(it * 100).toInt()}%" }.orEmpty()
            AlertDialog(
                onDismissRequest = {},
                properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
                title = { Text("正在下载 ${phase.release.tagName}") },
                text = {
                    Column(Modifier.fillMaxWidth()) {
                        if (progress != null) {
                            LinearProgressIndicator(
                                progress = { progress },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                        Spacer(Modifier.height(10.dp))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            val downloadedStr = formatFileSize(phase.downloadedBytes).ifEmpty { "0 KB" }
                            val totalStr = formatFileSize(phase.totalBytes)
                            Text(
                                if (totalStr.isNotEmpty()) "$downloadedStr / $totalStr" else "已下载 $downloadedStr",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (pctText.isNotEmpty()) {
                                Text(
                                    pctText,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Medium,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = vm::cancelDownload) {
                        Text("取消下载")
                    }
                },
            )
        }

        is UpdatePhase.ReadyToInstall -> {
            AlertDialog(
                onDismissRequest = vm::dismissDialog,
                title = { Text("下载完成") },
                text = {
                    Text(
                        if (phase.awaitingInstallPermission) {
                            "安装包 ${phase.release.tagName} 已就绪。请在系统设置中开启「允许安装未知应用」后点击立即安装。"
                        } else {
                            "安装包 ${phase.release.tagName} 已下载完成。如果系统安装界面未自动弹出，请点击下方按钮继续安装。"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                    )
                },
                confirmButton = {
                    Button(onClick = { vm.triggerInstall(phase.apkFile) }) {
                        Text("立即安装")
                    }
                },
                dismissButton = {
                    TextButton(onClick = vm::dismissDialog) {
                        Text("关闭")
                    }
                },
            )
        }

        is UpdatePhase.DownloadFailed -> {
            AlertDialog(
                onDismissRequest = vm::dismissDialog,
                title = { Text("更新下载失败") },
                text = {
                    Column(Modifier.fillMaxWidth()) {
                        Text(
                            phase.message,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            if (phase.release.source == UpdateSource.GITHUB) {
                                "若直连 GitHub 较慢，可在「设置 - 应用更新」中开启 GitHub 代理或使用 LZU 镜像源，也可点击「浏览器下载」。"
                            } else {
                                "请检查网络连接后重试，或点击「浏览器下载」手动获取安装包。"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                confirmButton = {
                    Button(onClick = { vm.startDownload(phase.release) }) {
                        Text("重试下载")
                    }
                },
                dismissButton = {
                    Row {
                        TextButton(onClick = { openReleaseInBrowser(context, phase.release.htmlUrl) }) {
                            Text("浏览器下载")
                        }
                        Spacer(Modifier.width(4.dp))
                        TextButton(onClick = vm::dismissDialog) {
                            Text("关闭")
                        }
                    }
                },
            )
        }
    }
}
