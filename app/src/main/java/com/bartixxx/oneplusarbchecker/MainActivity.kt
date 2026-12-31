package com.bartixxx.oneplusarbchecker

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.background
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.bartixxx.oneplusarbchecker.data.*
import com.bartixxx.oneplusarbchecker.ui.theme.AmIFusedTheme
import com.bartixxx.oneplusarbchecker.worker.ArbCheckWorker
import com.bartixxx.oneplusarbchecker.utils.HapticUtils
import com.bartixxx.oneplusarbchecker.utils.RootArbChecker
import com.bartixxx.oneplusarbchecker.utils.SystemUtils
import com.google.gson.Gson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

private const val TAG = "ARB_CHECKER_UPDATE"

class MainActivity : ComponentActivity() {
    
    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        // Permission status handled
    }

    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        
        val settingsRepo = SettingsRepository(this)
        
        // Schedule work only if NOT first run (otherwise wizard handles it)
        lifecycleScope.launch {
             if (!settingsRepo.firstRunFlow.first()) {
                 val interval = settingsRepo.checkIntervalFlow.first()
                 scheduleBackgroundWork(interval)
             }
        }

        setContent {
            AmIFusedTheme {
                val firstRun by settingsRepo.firstRunFlow.collectAsState(initial = false)

                Scaffold(
                    modifier = Modifier.fillMaxSize(),
                    topBar = {
                        MainTopAppBar(settingsRepo)
                    }
                ) { innerPadding ->
                    FusedStatusScreen(
                        modifier = Modifier.padding(innerPadding)
                    )
                    
                    if (firstRun) {
                        WelcomeDialog(settingsRepo) { interval, notifications ->
                            scheduleBackgroundWork(interval)
                            if (notifications) {
                                checkNotificationPermission()
                            }
                        }
                    }
                }
            }
        }
    }

    fun scheduleBackgroundWork(intervalHours: Long) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        val workRequest = PeriodicWorkRequestBuilder<ArbCheckWorker>(intervalHours, TimeUnit.HOURS)
            .setConstraints(constraints)
            .build()

        WorkManager.getInstance(this).enqueueUniquePeriodicWork(
            "arb_check_work",
            ExistingPeriodicWorkPolicy.UPDATE,
            workRequest
        )
    }

    fun checkNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }
}

// Sealed class for clean state representation in AnimatedContent
private sealed class CheckResult {
    data object Loading : CheckResult()
    data class Success(
        val isFused: Boolean?,
        val isUndetectable: Boolean,
        val statusText: String,
        val detailsText: String,
        val warningText: String?,
        val deviceData: DeviceData?,
        val rootArb: Int? = null,
        val hasBarometer: Boolean = true,
        val hasEsim: Boolean = true,
        val model: String = ""
    ) : CheckResult()
    data class Error(val message: String) : CheckResult()
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FusedStatusScreen(
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val settingsRepo = remember { SettingsRepository(context) }
    
    var checkResult by remember { mutableStateOf<CheckResult>(CheckResult.Loading) }
    var isLoading by remember { mutableStateOf(false) }
    var loadingMessage by remember { mutableStateOf(context.getString(R.string.initializing)) }
    var currentDeviceData by remember { mutableStateOf<DeviceData?>(null) }
    var currentRegion by remember { mutableStateOf<String?>(null) }
    var currentVersionName by remember { mutableStateOf("") }
    
    val sheetState = rememberModalBottomSheetState()
    var showHistorySheet by remember { mutableStateOf(false) }
    var updateAvailable by remember { mutableStateOf<GitHubRelease?>(null) }
    var alerts by remember { mutableStateOf<List<Alert>>(emptyList()) }
    
    val lastCheckTime by settingsRepo.lastCheckTimestampFlow.collectAsState(initial = 0L)
    val firstRun by settingsRepo.firstRunFlow.collectAsState(initial = null)
    val scope = rememberCoroutineScope()

    fun checkStatus() {
        scope.launch(Dispatchers.IO) {
            try {
                isLoading = true
                loadingMessage = context.getString(R.string.reading_info)
                
                // Ensure Installation ID exists
                var installId = settingsRepo.installationIdFlow.first()
                if (installId == null) {
                    installId = java.util.UUID.randomUUID().toString()
                    settingsRepo.setInstallationId(installId)
                }
                
                // 1. Get Device Info
                val model = SystemUtils.getSystemProperty("ro.product.model") ?: context.getString(R.string.unknown)
                val version = SystemUtils.getSystemProperty("ro.build.display.id") ?: context.getString(R.string.unknown)
                currentVersionName = version

                val rootModeEnabled = settingsRepo.rootModeEnabledFlow.first()
                var rootArb: Int? = null
                
                if (rootModeEnabled && SystemUtils.isRootAvailable()) {
                    loadingMessage = context.getString(R.string.checking_root)
                    // Check all relevant signed bootloader partitions and
                    // take the max ARB (xbl_config only for dead models).
                    rootArb = RootArbChecker.checkRootArb(context, model, version)?.arb
                }

                loadingMessage = context.getString(R.string.fetching_db)

                // Check for app updates on GitHub (before DB fetch so update
                // prompt still shows even if the DB is broken/incompatible)
                try {
                    val api = RetrofitInstance.api
                    val latestRelease = api.getLatestRelease()
                    val currentVersion = context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "0.0.0"
                    
                    val latestClean = latestRelease.tagName.replace("v", "").trim()
                    val currentClean = currentVersion.replace("v", "").trim()
                    val dismissed = settingsRepo.dismissedUpdateVersionFlow.first()
                    
                    if (latestClean != currentClean && isVersionNewer(currentClean, latestClean) && latestClean != dismissed) {
                        updateAvailable = latestRelease
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
                }

                // 2. Fetch Database
                val api = RetrofitInstance.api
                val database = api.getDatabase()
                val deviceData = database[model]
                currentDeviceData = deviceData

                // Determine conversion status for telemetry
                val expectEsim = deviceData?.expectEsim ?: false
                val expectBarometer = deviceData?.expectBarometer ?: false

                val (hasEsim, hasBarometer) = if (expectEsim || expectBarometer) {
                    SystemUtils.detectHardwareWithRetry(
                        context = context,
                        expectEsim = expectEsim,
                        expectBarometer = expectBarometer,
                        retryCount = 3,
                        retryDelayMs = 100L
                    )
                } else {
                    Pair(SystemUtils.hasEsimHardware(context), SystemUtils.hasBarometer(context))
                }

                val isConverted = (expectEsim && !hasEsim) || (expectBarometer && !hasBarometer)

                val telemetryEnabled = settingsRepo.telemetryEnabledFlow.first()

                if (telemetryEnabled) {
                    launch {
                        try {
                            val appVer = try { context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "unknown" } catch (_: Exception) { "unknown" }
                            val dbVersion = deviceData?.versions?.get(version)
                                ?: deviceData?.versions?.entries?.firstOrNull { (k, _) -> k.contains(version, ignoreCase = true) || version.contains(k, ignoreCase = true) }?.value
                            val telemetryArb = rootArb ?: dbVersion?.arb ?: -1
                            val telemetryIsFused = when {
                                rootArb != null -> if (rootArb > 0) "true" else "false"
                                dbVersion != null && !dbVersion.isHardcoded -> if (dbVersion.arb > 0) "true" else "false"
                                else -> "unknown"
                            }
                            val telemetryArbSource = when {
                                rootArb != null -> "root"
                                dbVersion != null -> "database"
                                else -> "none"
                            }
                            api.recordHit(
                                installId = installId,
                                model = model,
                                version = version,
                                variant = currentRegion ?: "Unknown",
                                appVersion = appVer,
                                isConverted = isConverted,
                                isManual = true,
                                arb = telemetryArb,
                                isFused = telemetryIsFused,
                                arbSource = telemetryArbSource
                            )
                        } catch (e: Exception) {
                            // Silent failure for production
                        }
                    }
                }

                if (deviceData != null || rootArb != null) {
                    
                    var matchedVersion = deviceData?.versions?.get(version)
                    
                    if (matchedVersion == null && deviceData != null) {
                         val key = deviceData.versions.keys.find { it.contains(version, ignoreCase = true) || version.contains(it, ignoreCase = true) }
                         if (key != null) {
                             matchedVersion = deviceData.versions[key]
                         }
                    }
                    
                    currentRegion = matchedVersion?.regions?.joinToString(", ")
                        ?: deviceData?.versions?.values?.firstOrNull { it.regions.isNotEmpty() }?.regions?.joinToString(", ")
                    
                    var warningText: String? = null
                    var isFused: Boolean?
                    var statusText: String
                    
                    if (rootArb != null) {
                        val dbArbText = if (matchedVersion != null) context.getString(R.string.db_label, matchedVersion.arb) else ""
                        statusText = context.getString(R.string.arb_index, rootArb) + dbArbText
                        isFused = rootArb > 0
                        
                        if (matchedVersion != null && matchedVersion.arb != rootArb) {
                             warningText = context.getString(R.string.arb_mismatch_warning, matchedVersion.arb, rootArb)
                        }
                    } else if (matchedVersion != null) {
                        val arb = matchedVersion.arb
                        if (matchedVersion.isHardcoded) {
                            isFused = null
                            statusText = context.getString(R.string.status_undetectable)
                            val maxArb = deviceData?.versions?.values?.filter { !it.isHardcoded }?.maxOfOrNull { it.arb } ?: 0
                            if (maxArb > 0) {
                                warningText = context.getString(R.string.warning_future_update, maxArb)
                            }
                        } else if (arb > 0) {
                            isFused = true
                            statusText = context.getString(R.string.arb_index, arb)
                        } else {
                            isFused = false
                            statusText = context.getString(R.string.arb_index, arb)
                            val maxArb = deviceData?.versions?.values?.filter { !it.isHardcoded }?.maxOfOrNull { it.arb } ?: 0
                            if (maxArb > arb) {
                                warningText = context.getString(R.string.warning_future_update, maxArb)
                            }
                        }
                    } else {
                        statusText = context.getString(R.string.status_unknown_version)
                        isFused = null
                    }
                    
                    val detailsText = if (deviceData != null) {
                        context.getString(R.string.details_format, model, version, deviceData.deviceName)
                    } else {
                        context.getString(R.string.details_format_simple, model, version)
                    }

                    if (rootModeEnabled && !SystemUtils.isRootAvailable()) {
                        val rootWarning = context.getString(R.string.root_access_denied_desc)
                        warningText = if (warningText == null) rootWarning else "$warningText\n\n$rootWarning"
                    }

                    checkResult = CheckResult.Success(
                        isFused = isFused,
                        isUndetectable = matchedVersion?.isHardcoded == true,
                        statusText = statusText,
                        detailsText = detailsText,
                        warningText = warningText,
                        deviceData = deviceData,
                        rootArb = rootArb,
                        hasBarometer = hasBarometer,
                        hasEsim = hasEsim,
                        model = model
                    )
                    
                    settingsRepo.setLastCheckTimestamp(System.currentTimeMillis())
                    val finalArb = rootArb ?: matchedVersion?.arb ?: -1
                    if (finalArb != -1) {
                        settingsRepo.setLastKnownArb(finalArb)
                    }
                    settingsRepo.setLastKnownBuildId(version)

                    when (isFused) {
                        true -> HapticUtils.vibrateWarning(context)
                        false -> HapticUtils.vibrateSuccess(context)
                        else -> HapticUtils.vibrateTick(context)
                    }

                } else {
                    val detailsText = context.getString(R.string.details_format_simple, model, version)
                    var warningText: String? = null
                    if (rootModeEnabled && !SystemUtils.isRootAvailable()) {
                        warningText = context.getString(R.string.root_access_denied_desc)
                    }

                    checkResult = CheckResult.Success(
                        isFused = null,
                        isUndetectable = false,
                        statusText = context.getString(R.string.status_unsupported),
                        detailsText = detailsText,
                        warningText = warningText,
                        deviceData = null,
                        hasBarometer = hasBarometer,
                        hasEsim = hasEsim,
                        model = model
                    )
                }

            } catch (e: Exception) {
                checkResult = CheckResult.Error(e.message ?: context.getString(R.string.unknown_error))
                HapticUtils.vibrateError(context)
            } finally {
                isLoading = false
            }
        }
    }

    LaunchedEffect(firstRun) {
        if (firstRun == false) {
            checkStatus()
        }
    }

    fun fetchAlerts() {
        scope.launch(Dispatchers.IO) {
            try {
                val model = SystemUtils.getSystemProperty("ro.product.model") ?: ""
                val appInfo = RetrofitInstance.api.getAppInfo()
                val filtered = appInfo.alerts.filter { it.device == "all" || it.device == model }
                alerts = filtered.filter { it.display != "notification" }
                scope.launch { settingsRepo.setCachedAlertsJson(Gson().toJson(filtered)) }
            } catch (e: Exception) {
                val cached = settingsRepo.cachedAlertsJsonFlow.first()
                if (cached != null) {
                    try {
                        val arr = Gson().fromJson(cached, Array<Alert>::class.java)
                        alerts = arr.toList()
                    } catch (_: Exception) {}
                }
            }
        }
    }

    LaunchedEffect(Unit) {
        fetchAlerts()
    }

    PullToRefreshBox(
        isRefreshing = isLoading,
        onRefresh = {
            HapticUtils.vibrateClick(context)
            checkStatus()
            fetchAlerts()
        },
        modifier = modifier.fillMaxSize()
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier.fillMaxSize(),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (alerts.isNotEmpty() && checkResult !is CheckResult.Loading) {
                    AlertsBanner(alerts = alerts)
                }

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                        .padding(16.dp)
                        .fillMaxWidth(),
                    contentAlignment = Alignment.Center
                ) {
                    AnimatedContent(
                    targetState = checkResult,
                    transitionSpec = {
                        (fadeIn(animationSpec = tween(400)) +
                            slideInVertically(animationSpec = tween(400)) { it / 4 })
                            .togetherWith(
                                fadeOut(animationSpec = tween(200)) +
                                    slideOutVertically(animationSpec = tween(200)) { -it / 4 }
                            )
                    },
                    contentAlignment = Alignment.Center,
                    label = "status_transition"
                ) { result ->
                    when (result) {
                        is CheckResult.Loading -> {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center
                            ) {
                                CircularProgressIndicator()
                                Spacer(modifier = Modifier.height(16.dp))
                                Text(text = loadingMessage, fontSize = 18.sp)
                            }
                        }
                        is CheckResult.Success -> {
                            StatusContent(
                                isFused = result.isFused,
                                isUndetectable = result.isUndetectable,
                                statusText = result.statusText,
                                detailsText = result.detailsText,
                                warningText = result.warningText,
                                deviceData = result.deviceData,
                                currentRegion = currentRegion,
                                lastCheckTime = lastCheckTime,
                                isRootVerified = result.rootArb != null,
                                hasBarometer = result.hasBarometer,
                                hasEsim = result.hasEsim,
                                onShowHistory = { showHistorySheet = true }
                            )
                        }
                        is CheckResult.Error -> {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center
                            ) {
                                Text(
                                    text = stringResource(R.string.error_prefix),
                                    fontSize = 40.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.error
                                )
                                Spacer(modifier = Modifier.height(16.dp))
                                Text(
                                    text = result.message,
                                    textAlign = TextAlign.Center
                                )
                            }
                        }
                    }
                }
            }
        }

        FloatingActionButton(
            onClick = {
                HapticUtils.vibrateClick(context)
                checkStatus()
                fetchAlerts()
            },
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(16.dp),
            containerColor = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer
        ) {
             Icon(Icons.Default.Refresh, contentDescription = stringResource(R.string.check_now))
        }
        
        if (showHistorySheet && currentDeviceData != null) {
            HistoryBottomSheet(
                deviceData = currentDeviceData!!,
                currentRegion = currentRegion,
                currentVersion = currentVersionName,
                sheetState = sheetState,
                onDismiss = { showHistorySheet = false }
            )
        }

        if (updateAvailable != null) {
            UpdateDialog(
                release = updateAvailable!!,
                onDismiss = { updateAvailable = null },
                onDontAskAgain = {
                    val clean = updateAvailable?.tagName?.replace("v", "")?.trim() ?: ""
                    scope.launch {
                        settingsRepo.setDismissedUpdateVersion(clean)
                    }
                    updateAvailable = null
                }
            )
        }
        }
    }
} 

private fun isVersionNewer(current: String, latest: String): Boolean {
    return try {
        val currentParts = current.split(".").map { it.filter { c -> c.isDigit() }.toInt() }
        val latestParts = latest.split(".").map { it.filter { c -> c.isDigit() }.toInt() }
        for (i in 0 until maxOf(currentParts.size, latestParts.size)) {
            val curr = currentParts.getOrNull(i) ?: 0
            val lat = latestParts.getOrNull(i) ?: 0
            if (lat > curr) return true
            if (lat < curr) return false
        }
        false
    } catch (e: Exception) {
        latest != current
    }
}

@Composable
fun UpdateDialog(release: GitHubRelease, onDismiss: () -> Unit, onDontAskAgain: () -> Unit) {
    val context = LocalContext.current
    var downloading by remember { mutableStateOf(false) }
    var downloadProgress by remember { mutableFloatStateOf(0f) }
    val scope = rememberCoroutineScope()

    val apkAsset = release.assets?.firstOrNull { it.name.endsWith(".apk") }

    AlertDialog(
        onDismissRequest = if (downloading) {{}} else onDismiss,
        title = { Text(stringResource(R.string.update_available_title)) },
        text = {
            Column {
                Text(stringResource(R.string.update_available_msg, release.tagName))
                if (!release.body.isNullOrBlank()) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = release.body.take(200) + if (release.body.length > 200) "..." else "",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color.Gray
                    )
                }
                if (downloading) {
                    Spacer(modifier = Modifier.height(12.dp))
                    LinearProgressIndicator(
                        progress = { downloadProgress },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "${(downloadProgress * 100).toInt()}%",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDontAskAgain,
                enabled = !downloading
            ) {
                Text(stringResource(R.string.dont_ask_again), fontSize = 12.sp)
            }
        },
        confirmButton = {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(
                    onClick = onDismiss,
                    enabled = !downloading
                ) {
                    Text(stringResource(R.string.close))
                }
                Button(
                    onClick = {
                        if (apkAsset != null) {
                            downloading = true
                            downloadProgress = 0f
                            scope.launch {
                                try {
                                    downloadAndInstall(context, apkAsset.browserDownloadUrl, apkAsset.name) { progress -> downloadProgress = progress }
                                } catch (e: Exception) {
                                    Log.e(TAG, "Download failed", e)
                                    downloading = false
                                }
                            }
                        } else if (release.htmlUrl.isNotBlank()) {
                            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(release.htmlUrl))
                            context.startActivity(intent)
                            onDontAskAgain()
                        }
                    },
                    enabled = !downloading
                ) {
                    Text(stringResource(R.string.download))
                }
            }
        }
    )
}

private suspend fun downloadAndInstall(context: Context, url: String, fileName: String, onProgress: (Float) -> Unit = {}) {
    val destFile = File(context.cacheDir, fileName)
    if (destFile.exists()) destFile.delete()

    Log.i(TAG, "downloadAndInstall: downloading $url to $destFile")

    withContext(Dispatchers.IO) {
        val connection = java.net.URL(url).openConnection()
        connection.connect()
        val inputStream = connection.getInputStream()
        val fileLength = connection.contentLengthLong
        val outputStream = java.io.FileOutputStream(destFile)
        val buffer = ByteArray(8192)
        var bytesRead: Int
        var totalRead = 0L
        val progressStep = if (fileLength > 0) fileLength / 100 else Long.MAX_VALUE
        var nextProgressThreshold = progressStep
        while (inputStream.read(buffer).also { bytesRead = it } != -1) {
            outputStream.write(buffer, 0, bytesRead)
            totalRead += bytesRead
            if (totalRead >= nextProgressThreshold) {
                val p = if (fileLength > 0) totalRead.toFloat() / fileLength else 0f
                withContext(Dispatchers.Main) { onProgress(p) }
                nextProgressThreshold += progressStep
            }
        }
        outputStream.close()
        inputStream.close()
        Log.i(TAG, "downloadAndInstall: downloaded $totalRead bytes")
    }

    val fileUri = FileProvider.getUriForFile(
        context,
        "${context.packageName}.fileprovider",
        destFile
    )
    Log.i(TAG, "downloadAndInstall: fileUri=$fileUri, size=${destFile.length()}")

    val installIntent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(fileUri, "application/vnd.android.package-archive")
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    try {
        context.startActivity(installIntent)
        Log.i(TAG, "downloadAndInstall: install intent launched")
    } catch (e: Exception) {
        Log.e(TAG, "downloadAndInstall: startActivity failed", e)
    }
}

@Composable
private fun StatusContent(
    isFused: Boolean?,
    isUndetectable: Boolean,
    statusText: String,
    detailsText: String,
    warningText: String?,
    deviceData: DeviceData?,
    currentRegion: String?,
    lastCheckTime: Long,
    isRootVerified: Boolean,
    hasBarometer: Boolean,
    hasEsim: Boolean,
    onShowHistory: () -> Unit
) {
    val context = LocalContext.current
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        val bigText = when {
            isUndetectable -> stringResource(R.string.big_text_undetectable)
            isFused == true -> stringResource(R.string.big_text_fused)
            isFused == false -> stringResource(R.string.big_text_safe)
            else -> stringResource(R.string.big_text_unknown)
        }
        
        val textColor = when {
            isUndetectable -> Color(0xFFFF9800) // Orange
            isFused == true -> MaterialTheme.colorScheme.error
            isFused == false -> Color(0xFF4CAF50)
            else -> MaterialTheme.colorScheme.onSurfaceVariant
        }

        Text(
            text = bigText,
            fontSize = 40.sp,
            fontWeight = FontWeight.Bold,
            color = textColor,
            lineHeight = 44.sp,
            textAlign = TextAlign.Center
        )
        Spacer(modifier = Modifier.height(24.dp))
        Text(text = statusText, fontSize = 24.sp, fontWeight = FontWeight.Medium)
        
        if (isRootVerified || deviceData != null) {
            Spacer(modifier = Modifier.height(8.dp))
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                if (isRootVerified) {
                    AssistChip(
                        onClick = {},
                        label = { Text(stringResource(R.string.verified_root)) },
                        leadingIcon = { Text("🛡️", fontSize = 14.sp) },
                        colors = AssistChipDefaults.assistChipColors(
                            labelColor = MaterialTheme.colorScheme.primary,
                            leadingIconContentColor = MaterialTheme.colorScheme.primary
                        )
                    )
                } else if (deviceData != null) {
                    AssistChip(
                        onClick = {},
                        label = { Text(stringResource(R.string.verified_db)) },
                        leadingIcon = { Text("ℹ️", fontSize = 14.sp) }
                    )
                }

                if (currentRegion != null) {
                    AssistChip(
                        onClick = {},
                        label = { Text(stringResource(R.string.region_label, currentRegion)) },
                        leadingIcon = { Text("🌍", fontSize = 14.sp) }
                    )
                }
            }
        }
        
        if (warningText != null) {
            Spacer(modifier = Modifier.height(16.dp))
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFFFFF3E0)),
                modifier = Modifier.padding(8.dp)
            ) {
                Text(
                    text = warningText,
                    color = Color(0xFFE65100),
                    modifier = Modifier.padding(16.dp),
                    textAlign = TextAlign.Center
                )
            }
        }

        Spacer(modifier = Modifier.height(32.dp))
        Text(text = detailsText, textAlign = TextAlign.Center)
        
        if (deviceData != null) {
            Spacer(modifier = Modifier.height(16.dp))
            OutlinedButton(onClick = {
                HapticUtils.vibrateClick(context)
                onShowHistory()
            }) {
                Text(stringResource(R.string.view_history))
            }
        }

        val hasConversionSymptoms = (deviceData?.expectBarometer == true && !hasBarometer) || 
                                     (deviceData?.expectEsim == true && !hasEsim)
        
        if (hasConversionSymptoms) {
            Spacer(modifier = Modifier.height(24.dp))
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                modifier = Modifier.padding(8.dp)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = "⚠️ " + stringResource(R.string.conversion_warning_title),
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    
                    if (deviceData?.expectBarometer == true && !hasBarometer) {
                        Text(
                            text = "• " + stringResource(R.string.conversion_warning_barometer),
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            fontSize = 12.sp,
                            textAlign = TextAlign.Center
                        )
                    }

                    if (deviceData?.expectEsim == true && !hasEsim) {
                        Text(
                            text = "• " + stringResource(R.string.conversion_warning_esim),
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            fontSize = 12.sp,
                            textAlign = TextAlign.Center
                        )
                    }
                    
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = stringResource(R.string.conversion_warning_footer),
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        fontSize = 11.sp,
                        textAlign = TextAlign.Center,
                        lineHeight = 14.sp
                    )
                }
            }
        }
        
        if (lastCheckTime > 0) {
            Spacer(modifier = Modifier.height(16.dp))
            val dateFormat = java.text.SimpleDateFormat("HH:mm, dd MMM", java.util.Locale.getDefault())
            Text(
                text = stringResource(R.string.last_checked, dateFormat.format(java.util.Date(lastCheckTime))),
                fontSize = 12.sp,
                color = Color.Gray
            )
        }

        Spacer(modifier = Modifier.height(48.dp))
        HorizontalDivider(
            modifier = Modifier.padding(horizontal = 32.dp),
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
        )
        Spacer(modifier = Modifier.height(16.dp))

        Column(
            modifier = Modifier
                .padding(horizontal = 24.dp)
                .fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = stringResource(R.string.data_source_title),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.7f)
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = if (isRootVerified) 
                    stringResource(R.string.data_source_description_root) 
                else 
                    stringResource(R.string.data_source_description_db),
                style = MaterialTheme.typography.labelSmall,
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                lineHeight = 16.sp
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainTopAppBar(settingsRepo: SettingsRepository) {
    val context = LocalContext.current
    var showSettings by remember { mutableStateOf(false) }

    TopAppBar(
        title = { Text(stringResource(R.string.app_name)) },
        actions = {
IconButton(onClick = { HapticUtils.vibrateClick(context); showSettings = true }) {
                Icon(Icons.Default.Settings, contentDescription = stringResource(R.string.settings))
            }
        }
    )

    if (showSettings) {
        SettingsDialog(settingsRepo) {
            showSettings = false
        }
    }
}

@Composable
fun WelcomeDialog(settingsRepo: SettingsRepository, onFinished: (Long, Boolean) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var interval by remember { mutableLongStateOf(1L) }
    var notifications by remember { mutableStateOf(true) }
    var rootMode by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        val available = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            SystemUtils.isRootAvailable()
        }
        rootMode = available
    }

    AlertDialog(
        onDismissRequest = { /* Prevent dismissal */ },
        title = { Text(stringResource(R.string.welcome_title)) },
        text = {
            Column {
                Text(stringResource(R.string.welcome_subtitle))
                Spacer(modifier = Modifier.height(16.dp))
                
                Text(stringResource(R.string.interval_title), fontWeight = FontWeight.Bold)
                Text(stringResource(R.string.interval_subtitle), fontSize = 12.sp, color = Color.Gray)
                Spacer(modifier = Modifier.height(8.dp))
                
                Row(verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = interval == 1L, onClick = { HapticUtils.vibrateTick(context); interval = 1L })
                    Text(stringResource(R.string.interval_1h))
                }
                 Row(verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = interval == 6L, onClick = { HapticUtils.vibrateTick(context); interval = 6L })
                    Text(stringResource(R.string.interval_6h))
                }
                 Row(verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = interval == 12L, onClick = { HapticUtils.vibrateTick(context); interval = 12L })
                    Text(stringResource(R.string.interval_12h))
                }
                 Row(verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = interval == 24L, onClick = { HapticUtils.vibrateTick(context); interval = 24L })
                    Text(stringResource(R.string.interval_24h))
                }

                Spacer(modifier = Modifier.height(16.dp))
                HorizontalDivider()
                Spacer(modifier = Modifier.height(16.dp))

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(
                        checked = notifications,
                        onCheckedChange = { HapticUtils.vibrateTick(context); notifications = it }
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Column {
                         Text(stringResource(R.string.enable_notifications))
                         Text(stringResource(R.string.notification_subtitle), fontSize = 12.sp, color = Color.Gray)
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))

                var isRootAvailable by remember { mutableStateOf(false) }
                LaunchedEffect(Unit) {
                    isRootAvailable = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        SystemUtils.isRootAvailable()
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.alpha(if (isRootAvailable) 1f else 0.5f)
                ) {
                    Switch(
                        checked = rootMode,
                        enabled = isRootAvailable,
                        onCheckedChange = { HapticUtils.vibrateTick(context); rootMode = it }
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Column {
                        Text(stringResource(R.string.enable_root))
                        Text(
                            text = if (isRootAvailable) stringResource(R.string.enable_root_subtitle) else stringResource(R.string.root_not_available),
                            fontSize = 12.sp,
                            color = if (isRootAvailable) Color.Gray else MaterialTheme.colorScheme.error
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    scope.launch {
                        settingsRepo.setCheckInterval(interval)
                        settingsRepo.setNotificationsEnabled(notifications)
                        settingsRepo.setRootModeEnabled(rootMode)
                        settingsRepo.setFirstRunCompleted()
                        onFinished(interval, notifications)
                    }
                }
            ) {
                Text(stringResource(R.string.get_started))
            }
        }
    )
}

@Composable
fun SettingsDialog(settingsRepo: SettingsRepository, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    
    val currentInterval by settingsRepo.checkIntervalFlow.collectAsState(initial = 1L)
    val notificationsEnabled by settingsRepo.notificationsEnabledFlow.collectAsState(initial = false)
    val rootModeEnabled by settingsRepo.rootModeEnabledFlow.collectAsState(initial = false)
    val telemetryEnabled by settingsRepo.telemetryEnabledFlow.collectAsState(initial = true)
    val appUpdatesEnabled by settingsRepo.appUpdatesEnabledFlow.collectAsState(initial = true)
    val alertsEnabled by settingsRepo.alertsEnabledFlow.collectAsState(initial = true)

    var showTelemetryWarning by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings)) },
        text = {
            Column {
                Text(stringResource(R.string.interval_title), fontWeight = FontWeight.Bold)
                Spacer(modifier = Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = currentInterval == 1L, onClick = { HapticUtils.vibrateTick(context); scope.launch { settingsRepo.setCheckInterval(1L); (context as MainActivity).scheduleBackgroundWork(1L) } })
                    Text(stringResource(R.string.interval_1h))
                }
                 Row(verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = currentInterval == 6L, onClick = { HapticUtils.vibrateTick(context); scope.launch { settingsRepo.setCheckInterval(6L); (context as MainActivity).scheduleBackgroundWork(6L) } })
                    Text(stringResource(R.string.interval_6h))
                }
                 Row(verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = currentInterval == 12L, onClick = { HapticUtils.vibrateTick(context); scope.launch { settingsRepo.setCheckInterval(12L); (context as MainActivity).scheduleBackgroundWork(12L) } })
                    Text(stringResource(R.string.interval_12h))
                }
                 Row(verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = currentInterval == 24L, onClick = { HapticUtils.vibrateTick(context); scope.launch { settingsRepo.setCheckInterval(24L); (context as MainActivity).scheduleBackgroundWork(24L) } })
                    Text(stringResource(R.string.interval_24h))
                }

                Spacer(modifier = Modifier.height(16.dp))
                HorizontalDivider()
                Spacer(modifier = Modifier.height(16.dp))

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(
                        checked = notificationsEnabled,
                        onCheckedChange = { enabled ->
                            HapticUtils.vibrateTick(context)
                            scope.launch { 
                                settingsRepo.setNotificationsEnabled(enabled)
                                if (enabled) {
                                    (context as MainActivity).checkNotificationPermission() // Re-request if re-enabling
                                }
                            }
                        }
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Column {
                        Text(stringResource(R.string.enable_notifications))
                        Text(stringResource(R.string.notification_subtitle), fontSize = 12.sp, color = Color.Gray)
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))

                var isRootAvailable by remember { mutableStateOf(false) }
                LaunchedEffect(Unit) {
                    isRootAvailable = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        SystemUtils.isRootAvailable()
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.alpha(if (isRootAvailable) 1f else 0.5f)
                ) {
                    Switch(
                        checked = rootModeEnabled,
                        enabled = isRootAvailable,
                        onCheckedChange = { enabled ->
                            HapticUtils.vibrateTick(context)
                            scope.launch { settingsRepo.setRootModeEnabled(enabled) }
                        }
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Column {
                        Text(stringResource(R.string.enable_root))
                        Text(
                            text = if (isRootAvailable) stringResource(R.string.enable_root_subtitle) else stringResource(R.string.root_not_available),
                            fontSize = 12.sp,
                            color = if (isRootAvailable) Color.Gray else MaterialTheme.colorScheme.error
                        )
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))
                HorizontalDivider()
                Spacer(modifier = Modifier.height(16.dp))

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(
                        checked = telemetryEnabled,
                        onCheckedChange = { enabled ->
                            HapticUtils.vibrateTick(context)
                            if (!enabled) {
                                showTelemetryWarning = true
                            } else {
                                scope.launch { settingsRepo.setTelemetryEnabled(true) }
                            }
                        }
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Column {
                        Text(stringResource(R.string.telemetry_title))
                        Text(stringResource(R.string.telemetry_subtitle), fontSize = 12.sp, color = Color.Gray)
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))
                HorizontalDivider()
                Spacer(modifier = Modifier.height(16.dp))

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(
                        checked = appUpdatesEnabled,
                        onCheckedChange = { enabled ->
                            HapticUtils.vibrateTick(context)
                            scope.launch { settingsRepo.setAppUpdatesEnabled(enabled) }
                        }
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Column {
                        Text(stringResource(R.string.app_updates_title))
                        Text(stringResource(R.string.app_updates_subtitle), fontSize = 12.sp, color = Color.Gray)
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))
                HorizontalDivider()
                Spacer(modifier = Modifier.height(16.dp))

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(
                        checked = alertsEnabled,
                        onCheckedChange = { enabled ->
                            HapticUtils.vibrateTick(context)
                            scope.launch { settingsRepo.setAlertsEnabled(enabled) }
                        }
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Column {
                        Text(stringResource(R.string.alert_notif_title))
                        Text(stringResource(R.string.alert_notif_subtitle), fontSize = 12.sp, color = Color.Gray)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.close))
            }
        }
    )

    if (showTelemetryWarning) {
        TelemetryWarningDialog(
            onDismiss = { showTelemetryWarning = false },
            onConfirm = {
                scope.launch { settingsRepo.setTelemetryEnabled(false) }
                showTelemetryWarning = false
            }
        )
    }
}

@Composable
fun TelemetryWarningDialog(onDismiss: () -> Unit, onConfirm: () -> Unit) {
    var secondsLeft by remember { mutableIntStateOf(10) }
    val context = LocalContext.current

    LaunchedEffect(Unit) {
        while (secondsLeft > 0) {
            kotlinx.coroutines.delay(1000)
            secondsLeft--
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.telemetry_dialog_title)) },
        text = { Text(stringResource(R.string.telemetry_dialog_msg)) },
        confirmButton = {
            Button(
                onClick = { HapticUtils.vibrateClick(context); onDismiss() },
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color(0xFF4CAF50), // Green
                    contentColor = Color.White
                )
            ) {
                Text(stringResource(R.string.keep_enabled))
            }
        },
        dismissButton = {
            OutlinedButton(
                onClick = { HapticUtils.vibrateClick(context); onConfirm() },
                enabled = secondsLeft == 0,
                colors = ButtonDefaults.outlinedButtonColors(
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                ),
                border = ButtonDefaults.outlinedButtonBorder.copy(
                    brush = androidx.compose.ui.graphics.SolidColor(
                        MaterialTheme.colorScheme.outline.copy(alpha = if (secondsLeft == 0) 0.4f else 0.1f)
                    )
                )
            ) {
                Text(
                    text = if (secondsLeft > 0) 
                        stringResource(R.string.telemetry_wait, secondsLeft) 
                    else 
                        stringResource(R.string.disable),
                    fontSize = 12.sp
                )
            }
        }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HistoryBottomSheet(
    deviceData: DeviceData,
    currentRegion: String?,
    currentVersion: String,
    sheetState: SheetState,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val sortedVersions = deviceData.versions.entries
        .sortedByDescending { it.value.firstSeen ?: it.key }
    
    val latestDbVersion = sortedVersions.firstOrNull()?.key

    val listState = rememberLazyListState()

    // Slide haptic on open
    LaunchedEffect(Unit) {
        HapticUtils.vibrateSlide(context)
    }

    // Delicate clicking while scrolling
    LaunchedEffect(listState) {
        snapshotFlow<Int> { listState.firstVisibleItemIndex }
            .collect {
                HapticUtils.vibrateTick(context)
            }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
        dragHandle = { BottomSheetDefaults.DragHandle() }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 32.dp)
        ) {
            Text(
                text = stringResource(R.string.history_title),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(16.dp),
                fontWeight = FontWeight.Bold
            )
            
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxWidth()
            ) {
                items(sortedVersions) { (version, data) ->
                    val arbColor = when {
                        data.isHardcoded -> Color(0xFFFF9800)
                        data.arb > 0 -> MaterialTheme.colorScheme.error
                        else -> Color(0xFF4CAF50)
                    }

                    val arbText = if (data.isHardcoded) {
                        stringResource(R.string.arb_undetectable)
                    } else {
                        stringResource(R.string.arb_index, data.arb)
                    }
                    
                    ListItem(
                        headlineContent = { 
                            Text(
                                text = version,
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.SemiBold
                            ) 
                        },
                        supportingContent = {
                            Column {
                                Text(
                                    text = arbText,
                                    color = arbColor,
                                    fontWeight = FontWeight.Bold,
                                    style = MaterialTheme.typography.bodyMedium
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    // Region chips
                                    data.regions.forEach { region ->
                                        SuggestionChip(
                                            onClick = {},
                                            label = { Text(region, fontSize = 11.sp) },
                                            modifier = Modifier.height(24.dp)
                                        )
                                    }
                                    
                                    // Custom status badges
                                    if (version == currentVersion) {
                                        Surface(
                                            color = Color(0xFF4CAF50).copy(alpha = 0.2f),
                                            shape = CircleShape,
                                            modifier = Modifier.padding(start = 4.dp)
                                        ) {
                                            Text(
                                                text = stringResource(R.string.badge_installed),
                                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                                fontSize = 11.sp,
                                                color = Color(0xFF4CAF50),
                                                fontWeight = FontWeight.Bold
                                            )
                                        }
                                    }
                                    
                                    if (version == latestDbVersion) {
                                        Surface(
                                            color = Color(0xFFFFC107).copy(alpha = 0.2f),
                                            shape = CircleShape,
                                            modifier = Modifier.padding(start = 4.dp)
                                        ) {
                                            Text(
                                                text = stringResource(R.string.badge_latest),
                                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                                fontSize = 11.sp,
                                                color = Color(0xFFFFA000),
                                                fontWeight = FontWeight.Bold
                                            )
                                        }
                                    }
                                }
                                
                                // First seen date
                                if (data.firstSeen != null) {
                                    Spacer(modifier = Modifier.height(2.dp))
                                    Text(
                                        text = stringResource(R.string.first_seen_label, data.firstSeen),
                                        fontSize = 11.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    )
                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = 16.dp),
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                    )
                }
            }
        }
    }
}

@Composable
private fun AlertsBanner(alerts: List<Alert>) {
    if (alerts.isEmpty()) return

    val pagerState = rememberPagerState(pageCount = { alerts.size })
    var autoScrollPausedUntil by remember { mutableLongStateOf(0L) }
    var isAutoScrolling by remember { mutableStateOf(false) }

    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.isScrollInProgress }
            .collect { scrolling ->
                if (scrolling && !isAutoScrolling) {
                    autoScrollPausedUntil = System.currentTimeMillis() + 30_000
                }
            }
    }

    LaunchedEffect(alerts.size) {
        if (alerts.size <= 1) return@LaunchedEffect
        while (true) {
            delay(3000)
            val now = System.currentTimeMillis()
            if (now >= autoScrollPausedUntil) {
                val nextPage = (pagerState.currentPage + 1) % alerts.size
                isAutoScrolling = true
                pagerState.animateScrollToPage(nextPage)
                isAutoScrolling = false
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        HorizontalPager(
            state = pagerState,
            modifier = Modifier.fillMaxWidth(),
            pageSpacing = 12.dp
        ) { page ->
            val alert = alerts[page]
            val (containerColor, contentColor, _) = alertBannerColors(alert.icon)
            Card(
                colors = CardDefaults.cardColors(containerColor = containerColor),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(
                        text = alert.bannerTitle,
                        fontWeight = FontWeight.Bold,
                        color = contentColor,
                        fontSize = 14.sp
                    )
                    if (alerts[page].message.isNotBlank()) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = alerts[page].message,
                            color = contentColor.copy(alpha = 0.85f),
                            fontSize = 12.sp,
                            lineHeight = 16.sp
                        )
                    }
                }
            }
        }

        if (alerts.size > 1) {
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                alerts.indices.forEach { i ->
                    Box(
                        modifier = Modifier
                            .size(if (i == pagerState.currentPage) 8.dp else 6.dp)
                            .clip(CircleShape)
                            .background(
                                if (i == pagerState.currentPage)
                                    alertBannerColors(alerts[pagerState.currentPage].icon).third
                                else
                                    alertBannerColors(alerts[pagerState.currentPage].icon).third
                                        .copy(alpha = 0.3f)
                            )
                    )
                }
            }
        }
    }
}

// Banner colors per alert icon. Warning (also the default for alerts
// without an icon field) keeps the original orange look.
private fun alertBannerColors(icon: String?): Triple<Color, Color, Color> =
    when (icon?.trim()?.lowercase()) {
        "info" -> Triple(Color(0xFFBBDEFB), Color(0xFF0D47A1), Color(0xFF1565C0))
        "success", "check", "ok" ->
            Triple(Color(0xFFC8E6C9), Color(0xFF1B5E20), Color(0xFF2E7D32))
        "error", "critical", "stop" ->
            Triple(Color(0xFFFFCDD2), Color(0xFFB71C1C), Color(0xFFC62828))
        "party", "celebration", "christmas", "tree",
        "fireworks", "new_year", "newyear", "gift" ->
            Triple(Color(0xFFE1BEE7), Color(0xFF4A148C), Color(0xFF7B1FA2))
        "none" -> Triple(Color(0xFFE0E0E0), Color(0xFF212121), Color(0xFF616161))
        else -> Triple(Color(0xFFFFCC80), Color(0xFF3E2723), Color(0xFFE65100))
    }
