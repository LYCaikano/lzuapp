package li.lyc.lzuapp.ui.sign

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import li.lyc.lzuapp.data.repo.FdmCategory
import li.lyc.lzuapp.data.repo.FdmExtraField
import li.lyc.lzuapp.data.repo.FdmRepository
import li.lyc.lzuapp.data.repo.FdmSignDetail
import li.lyc.lzuapp.data.repo.FdmSignTask
import li.lyc.lzuapp.theme.AppSemanticColors
import li.lyc.lzuapp.ui.common.AppSurfaceCard
import li.lyc.lzuapp.ui.common.ErrorStateBox
import li.lyc.lzuapp.ui.common.LoadingStateBox
import li.lyc.lzuapp.ui.common.StatusBadge
import li.lyc.lzuapp.ui.dorm.FenceGcj
import li.lyc.lzuapp.ui.dorm.FenceMapPreview
import li.lyc.lzuapp.ui.dorm.LibraryThumb
import li.lyc.lzuapp.ui.dorm.LocateButton
import li.lyc.lzuapp.ui.dorm.LockedMask
import li.lyc.lzuapp.ui.dorm.MapPickerPage
import li.lyc.lzuapp.ui.dorm.SignPhotoImage
import li.lyc.lzuapp.ui.dorm.fetchLocation
import li.lyc.lzuapp.util.GeoTransform
import li.lyc.lzuapp.util.PhotoCodec
import org.osmdroid.util.GeoPoint
import java.io.File
import kotlin.math.roundToInt

private val SignedGreen: Color
    @Composable get() = AppSemanticColors.success

/** 辅导猫日常签到（非查寝）：今日任务 + 打卡卡片（地图/拍照/附加填写项/签到） */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DailySignScreen(
    vm: DailySignViewModel,
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
) {
    val state by vm.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var showMap by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { vm.onEnterPage() }

    fun locate() {
        vm.setLocating()
        scope.launch {
            val loc = fetchLocation(context)
            if (loc != null) {
                vm.onLocation(
                    loc.longitude, loc.latitude,
                    loc.accuracy.takeIf { it > 0f }?.roundToInt(),
                )
            } else {
                vm.onLocateFailed()
            }
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (grants[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            grants[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        ) locate() else vm.notify("需要定位权限来获取位置")
    }

    fun startLocate() {
        val granted = ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_FINE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED || ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_COARSE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) locate()
        else permissionLauncher.launch(
            arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION,
            )
        )
    }

    fun openMap() {
        showMap = true
        val granted = ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_FINE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED || ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_COARSE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            permissionLauncher.launch(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                )
            )
        }
    }

    // ---------- 拍照 / 相册 / 照片库 ----------

    var photoFile by remember { mutableStateOf<File?>(null) }
    val takePicture = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val f = photoFile
        if (ok && f != null) {
            scope.launch {
                val r = withContext(Dispatchers.IO) { PhotoCodec.decodeAndCompress(f) }
                if (r != null) vm.onPhoto(r.first, r.second)
                f.delete()
            }
        } else f?.delete()
    }

    fun launchCamera() {
        val dir = File(context.cacheDir, "sign").apply { mkdirs() }
        val f = File(dir, "fdm_sign_${System.currentTimeMillis()}.jpg")
        photoFile = f
        val uri = FileProvider.getUriForFile(context, "li.lyc.lzuapp.fileprovider", f)
        takePicture.launch(uri)
    }

    val pickImage = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) {
            scope.launch {
                val r = withContext(Dispatchers.IO) { PhotoCodec.decodeAndCompress(context, uri) }
                if (r != null) vm.onPhoto(r.first, r.second)
                else vm.notify("图片读取失败，换一张试试")
            }
        }
    }

    fun launchGallery() {
        pickImage.launch(
            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
        )
    }

    val pickLibraryImages = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia()
    ) { uris ->
        if (!uris.isNullOrEmpty()) vm.addLibraryPhotos(uris, context.contentResolver)
    }

    fun launchLibraryPicker() {
        pickLibraryImages.launch(
            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
        )
    }

    Box(modifier.fillMaxSize()) {
        Scaffold(
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            topBar = {
                TopAppBar(
                    title = { Text("日常签到") },
                    navigationIcon = {
                        if (onBack != null) {
                            IconButton(onClick = onBack) {
                                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                            }
                        }
                    },
                    actions = {
                        if (state.refreshing) {
                            CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(4.dp))
                        }
                        val statusText = state.refreshStatusText
                        if (statusText.isNotEmpty()) {
                            Text(
                                statusText,
                                color = if (state.refreshStatusError) MaterialTheme.colorScheme.error
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.widthIn(max = 140.dp),
                            )
                            Spacer(Modifier.width(2.dp))
                        }
                        IconButton(onClick = vm::refresh) {
                            Icon(Icons.Default.Refresh, contentDescription = "刷新")
                        }
                    },
                )
            },
        ) { padding ->
            when {
                state.checking -> LoadingStateBox(
                    message = "正在校验登录状态…",
                    modifier = Modifier.padding(padding),
                )
                state.error != null && state.tasks.isEmpty() -> ErrorStateBox(
                    message = state.error ?: "加载失败",
                    onRetry = vm::retry,
                    modifier = Modifier.padding(padding),
                )
                else -> Column(
                    Modifier
                        .fillMaxSize()
                        .padding(padding)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    val otherTasks = state.currentTasks.filter {
                        it.signInstanceWid != state.signTask?.signInstanceWid ||
                            it.stuSignWid != state.signTask?.stuSignWid
                    }
                    if (otherTasks.isNotEmpty() ||
                        (state.currentTasks.isEmpty() && state.signTask == null)
                    ) {
                        Text("当前任务", style = MaterialTheme.typography.titleSmall)
                        Spacer(Modifier.height(8.dp))
                        if (state.currentTasks.isEmpty()) {
                            Text(
                                "今日暂无签到任务",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            otherTasks.forEach { task ->
                                SignTaskCard(task)
                                Spacer(Modifier.height(8.dp))
                            }
                        }
                    }

                    Spacer(Modifier.height(8.dp))
                    SignCard(
                        state = state,
                        onOpenMap = { openMap() },
                        onLocate = { startLocate() },
                        onCamera = { launchCamera() },
                        onGallery = { launchGallery() },
                        onRemovePhoto = vm::removePhoto,
                        onSign = vm::confirmSign,
                        onOneClickSign = vm::oneClickSign,
                        onAddLibraryPhotos = { launchLibraryPicker() },
                        onRemoveLibraryPhoto = vm::removeLibraryPhoto,
                        onStartUpdate = vm::startUpdate,
                        onCancelUpdate = vm::cancelUpdate,
                        onRefreshDetail = vm::refreshDetail,
                        onSelectExtra = vm::selectExtraItem,
                        onOtherTextChange = vm::setExtraOtherText,
                    )
                    Spacer(Modifier.height(24.dp))
                }
            }
        }

        if (showMap) {
            BackHandler { showMap = false }
            MapPickerPage(
                fenceList = state.signDetail?.fences.orEmpty(),
                pickedLng = state.pickedLng,
                pickedLat = state.pickedLat,
                deviceLng = state.deviceLng,
                deviceLat = state.deviceLat,
                accentColor = MaterialTheme.colorScheme.primary.toArgb(),
                onConfirm = { lng, lat ->
                    vm.setPickedPoint(lng, lat)
                    showMap = false
                },
                onLocateMe = { startLocate() },
                onClose = { showMap = false },
            )
        }
    }
}

@Composable
private fun SignTaskCard(task: FdmSignTask) {
    AppSurfaceCard {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    task.taskName,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f),
                )
                SignStatusChip(task)
            }
            Spacer(Modifier.height(6.dp))
            Text(
                "发布人：${task.senderUserName}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "签到时段：${task.timeRange}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SignStatusChip(task: FdmSignTask) {
    val neutral = MaterialTheme.colorScheme.surfaceVariant to MaterialTheme.colorScheme.onSurfaceVariant
    val (label, bg, fg) = when (task.category) {
        FdmCategory.SIGNED -> Triple("已签到", SignedGreen.copy(alpha = 0.15f), SignedGreen)
        FdmCategory.UNSIGNED ->
            if (task.inSignWindow) {
                Triple("未签到", MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.error)
            } else {
                Triple("未在签到时间", neutral.first, neutral.second)
            }
        FdmCategory.REGISTER_LEAVE ->
            if (task.inSignWindow) {
                Triple("未签到", MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.error)
            } else {
                Triple("未在签到时间", neutral.first, neutral.second)
            }
        FdmCategory.LEAVE -> Triple("已请假", neutral.first, neutral.second)
    }
    StatusBadge(text = label, containerColor = bg, contentColor = fg)
}

@Composable
private fun SignCard(
    state: DailySignUiState,
    onOpenMap: () -> Unit,
    onLocate: () -> Unit,
    onCamera: () -> Unit,
    onGallery: () -> Unit,
    onRemovePhoto: () -> Unit,
    onSign: () -> Unit,
    onOneClickSign: () -> Unit,
    onAddLibraryPhotos: () -> Unit,
    onRemoveLibraryPhoto: (File) -> Unit,
    onStartUpdate: () -> Unit,
    onCancelUpdate: () -> Unit,
    onRefreshDetail: () -> Unit,
    onSelectExtra: (String, String) -> Unit,
    onOtherTextChange: (String, String) -> Unit,
) {
    val task = state.signTask
    val detail = state.signDetail
    val accent = MaterialTheme.colorScheme.primary.toArgb()
    val signedView = task?.category == FdmCategory.SIGNED && !state.updating
    val locked = !state.updating && task?.signableNow != true
    val lockText = if (task != null) "未在签到时间" else "今日暂无签到任务"

    val bd = state.effectiveBd09
    val fences = detail?.fences.orEmpty()
    val fromPicked = state.pickedLng != null
    val staleHint = if (!fromPicked && state.deviceLocAt != null &&
        System.currentTimeMillis() - state.deviceLocAt!! > 10 * 60_000L
    ) "（位置较旧，建议重新获取）" else ""
    val statusText: String
    val statusColor: Color
    when {
        state.locating -> {
            statusText = "正在获取位置…"
            statusColor = MaterialTheme.colorScheme.onSurfaceVariant
        }
        bd == null -> {
            statusText = "未获取位置"
            statusColor = MaterialTheme.colorScheme.onSurfaceVariant
        }
        fences.isEmpty() -> {
            statusText = (if (fromPicked) "已选点" else "已获取位置") + staleHint
            statusColor = MaterialTheme.colorScheme.onSurfaceVariant
        }
        FdmRepository.inAnyFence(fences, bd[0], bd[1]) -> {
            val addr = FdmRepository.nearestFence(fences, bd[0], bd[1])?.address.orEmpty()
            statusText = (if (addr.isNotBlank()) "范围内 · $addr" else "范围内") + staleHint
            statusColor = SignedGreen
        }
        else -> {
            val nearest = FdmRepository.nearestFence(fences, bd[0], bd[1])
            val dist = nearest?.let {
                (FdmRepository.distanceMeters(bd[0], bd[1], it.longitude, it.latitude) - it.radius)
                    .roundToInt().coerceAtLeast(0)
            } ?: 0
            statusText = "范围外 · 距围栏约 ${dist}m" + staleHint
            statusColor = MaterialTheme.colorScheme.error
        }
    }

    AppSurfaceCard {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    task?.taskName ?: "日常签到",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (task != null) SignStatusChip(task)
            }
            if (task != null) {
                Spacer(Modifier.height(4.dp))
                Text(
                    "发布人：${task.senderUserName}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    "签到时段：${task.timeRange}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(2.dp))
            if (signedView) {
                val addr = detail?.signAddress
                if (!addr.isNullOrBlank()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.Default.LocationOn,
                            contentDescription = null,
                            tint = SignedGreen,
                            modifier = Modifier.size(14.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            buildString {
                                append("签到位置 · ").append(addr)
                                detail.signTime?.takeIf { it.isNotBlank() }
                                    ?.let { append('\n').append(it) }
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = SignedGreen,
                        )
                    }
                }
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        Icons.Default.LocationOn,
                        contentDescription = null,
                        tint = statusColor,
                        modifier = Modifier.size(14.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        statusText,
                        style = MaterialTheme.typography.bodySmall,
                        color = statusColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            detail?.unsupportedHint?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (detail?.isPhoto == true && detail.photoTip.isNotBlank()) {
                Text(
                    "拍照要求：${detail.photoTip}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(10.dp))

            if (signedView) {
                detail?.signPhotoUrl?.takeIf { it.isNotBlank() }?.let {
                    SignPhotoImage(it, onRefreshUrl = onRefreshDetail)
                }
            } else {
                val thumb = state.photoThumb
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier
                            .weight(1f)
                            .aspectRatio(1f)
                            .clip(RoundedCornerShape(10.dp)),
                    ) {
                        val previewFences = remember(detail) {
                            fences.map {
                                val g = GeoTransform.bd09ToGcj02(it.longitude, it.latitude)
                                FenceGcj(g[0], g[1], it.radius, it.address)
                            }
                        }
                        val previewPoint = remember(
                            state.pickedLng, state.pickedLat, state.deviceLng, state.deviceLat,
                        ) {
                            val pl = state.pickedLng
                            val pt = state.pickedLat
                            val dl = state.deviceLng
                            val dt = state.deviceLat
                            when {
                                pl != null && pt != null -> GeoPoint(pt, pl)
                                dl != null && dt != null -> {
                                    val g = GeoTransform.wgs84ToGcj02(dl, dt)
                                    GeoPoint(g[1], g[0])
                                }
                                else -> null
                            }
                        }
                        FenceMapPreview(
                            fences = previewFences,
                            device = previewPoint,
                            accentColor = accent,
                            modifier = Modifier.fillMaxSize(),
                        )
                        Box(Modifier.fillMaxSize().clickable(onClick = onOpenMap))
                        if (locked) {
                            LockedMask(lockText)
                        } else if (previewPoint == null) {
                            Box(
                                Modifier
                                    .fillMaxSize()
                                    .background(Color.Black.copy(alpha = 0.38f))
                                    .clickable(onClick = onOpenMap),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    "点击选择位置",
                                    color = Color.White,
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        }
                    }
                    Spacer(Modifier.width(8.dp))

                    Surface(
                        onClick = onGallery,
                        shape = RoundedCornerShape(10.dp),
                        color = if (thumb == null) MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
                        else Color.Transparent,
                        border = if (thumb == null)
                            BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant) else null,
                        modifier = Modifier
                            .weight(1f)
                            .aspectRatio(1f)
                            .clip(RoundedCornerShape(10.dp)),
                    ) {
                        Box(Modifier.fillMaxSize()) {
                            if (thumb == null) {
                                Column(
                                    Modifier.fillMaxSize(),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.Center,
                                ) {
                                    Icon(
                                        Icons.Default.Image,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(26.dp),
                                    )
                                    Spacer(Modifier.height(6.dp))
                                    Text(
                                        "选择图片",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            } else {
                                Image(
                                    bitmap = thumb.asImageBitmap(),
                                    contentDescription = "签到照片",
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            }
                            if (locked) LockedMask(lockText)
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))

                Row(Modifier.fillMaxWidth()) {
                    LocateButton(
                        locating = state.locating,
                        enabled = !locked,
                        onClick = onLocate,
                        modifier = Modifier.weight(1f).height(40.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    if (thumb == null) {
                        OutlinedButton(
                            onClick = onCamera,
                            enabled = !locked,
                            modifier = Modifier.weight(1f).height(40.dp),
                        ) {
                            Icon(
                                Icons.Default.PhotoCamera,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(Modifier.width(4.dp))
                            Text("拍照", style = MaterialTheme.typography.labelMedium)
                        }
                    } else {
                        OutlinedButton(
                            onClick = onRemovePhoto,
                            enabled = !locked,
                            modifier = Modifier.weight(1f).height(40.dp),
                        ) {
                            Text(
                                "删除",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }

                if (detail?.isNeedExtra == true && detail.extraFields.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "附加填写项",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(4.dp))
                    detail.extraFields.forEach { field ->
                        ExtraFieldSection(
                            field = field,
                            selectedWid = state.extraSelection[field.wid],
                            otherText = state.extraOtherText[field.wid].orEmpty(),
                            enabled = !locked && !state.signing,
                            onSelect = { itemWid -> onSelectExtra(field.wid, itemWid) },
                            onOtherTextChange = { text -> onOtherTextChange(field.wid, text) },
                        )
                    }
                }

                if (detail?.isPhoto == true) {
                    Spacer(Modifier.height(10.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "签到照片库",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            "一键签到随机取用",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.outline,
                        )
                        Spacer(Modifier.weight(1f))
                        TextButton(
                            onClick = onAddLibraryPhotos,
                            contentPadding = PaddingValues(horizontal = 8.dp),
                        ) {
                            Icon(
                                Icons.Default.Add,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(Modifier.width(2.dp))
                            Text("添加", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                    if (state.signLibrary.isEmpty()) {
                        Text(
                            "还未添加照片。拍照类任务使用一键签到前，请先添加一张或若干张照片",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.outline,
                        )
                    } else {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            state.signLibrary.forEach { f ->
                                LibraryThumb(f, onRemove = { onRemoveLibraryPhoto(f) })
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))

            when {
                signedView -> {
                    val updatable = detail?.canUpdate == true
                    OutlinedButton(
                        onClick = onStartUpdate,
                        enabled = updatable,
                        border = BorderStroke(
                            1.dp,
                            if (updatable) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.outlineVariant,
                        ),
                        modifier = Modifier.fillMaxWidth().height(46.dp),
                    ) {
                        Text(if (updatable) "更新签到" else "已签到")
                    }
                }
                task == null -> Unit
                else -> {
                    val signable = (task.signableNow || state.updating) && !state.signing
                    OutlinedButton(
                        onClick = onOneClickSign,
                        enabled = signable,
                        border = BorderStroke(
                            1.dp,
                            if (signable) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.outlineVariant,
                        ),
                        modifier = Modifier.fillMaxWidth().height(46.dp),
                    ) {
                        if (state.signing) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        } else {
                            Icon(
                                Icons.Default.Bolt,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(if (state.updating) "一键更新签到" else "一键签到")
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = onSign,
                        enabled = signable,
                        border = BorderStroke(
                            1.dp,
                            if (signable) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.outlineVariant,
                        ),
                        modifier = Modifier.fillMaxWidth().height(46.dp),
                    ) {
                        if (state.signing) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        } else {
                            Text(if (state.updating) "更新签到" else "手动签到")
                        }
                    }
                    if (state.updating) {
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                            TextButton(onClick = onCancelUpdate) {
                                Text("取消", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ExtraFieldSection(
    field: FdmExtraField,
    selectedWid: String?,
    otherText: String,
    enabled: Boolean,
    onSelect: (String) -> Unit,
    onOtherTextChange: (String) -> Unit,
) {
    val selectedItem = field.items.firstOrNull { it.wid == selectedWid }
    Column(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
        Text(
            field.title,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
        )
        if (field.description.isNotBlank()) {
            Text(
                field.description,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        field.items.forEach { item ->
            val selected = item.wid == selectedWid
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable(enabled = enabled) { onSelect(item.wid) }
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(
                    selected = selected,
                    onClick = { if (enabled) onSelect(item.wid) },
                    enabled = enabled,
                )
                Text(
                    buildString {
                        append(item.content)
                        if (item.isAbnormal) append("（异常）")
                    },
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f),
                )
            }
            if (selected && item.isOther) {
                OutlinedTextField(
                    value = otherText,
                    onValueChange = onOtherTextChange,
                    enabled = enabled,
                    singleLine = true,
                    label = { Text("请填写具体内容") },
                    modifier = Modifier.fillMaxWidth().padding(start = 40.dp, bottom = 4.dp),
                )
            }
        }
        if (field.items.isEmpty()) {
            Text(
                "该填写项暂无选项，请到企业微信完成",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        if (selectedItem?.isAbnormal == true) {
            Text(
                "已选择异常选项，请确认填写内容真实",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}
