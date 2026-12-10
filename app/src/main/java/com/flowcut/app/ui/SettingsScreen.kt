package com.flowcut.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.CleaningServices
import androidx.compose.material.icons.outlined.HelpOutline
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.MarkEmailUnread
import androidx.compose.material.icons.outlined.MenuBook
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.StarOutline
import androidx.compose.material.icons.outlined.VideoSettings
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.flowcut.app.BuildConfig
import com.flowcut.app.engine.nativeengine.NativeEngineBridge
import com.flowcut.app.engine.nativeengine.NativeEngineCircuitBreaker
import com.flowcut.app.engine.nativeengine.NativeEngineConfig
import com.flowcut.app.engine.nativeengine.NativeSafeModeSource
import com.flowcut.app.engine.perf.DeviceCapabilityStore
import com.flowcut.app.storage.AppLanguage
import com.flowcut.app.storage.AppSettingsState
import com.flowcut.app.storage.FaqCategory
import com.flowcut.app.storage.FeedbackCategory
import com.flowcut.app.storage.FeedbackEntry
import com.flowcut.app.storage.SettingsLogic
import com.flowcut.app.storage.VideoSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class SettingsSubScreen {
    MAIN,
    VIDEO_SETTINGS,
    FAQ,
    FEEDBACK,
    LEGAL
}

private enum class LegalTab(val title: String) {
    PRIVACY("Privacy Policy"),
    TERMS("Terms of Use"),
    LICENSES("Licenses")
}

/**
 * Full-featured Settings Screen modeled after the dark minimal reference layout
 * and unified with FlowCut's theme tokens.
 *
 * Includes dedicated sub-screens for Video Setting, FAQ, Feedback, and Legal,
 * plus live cache calculation/clearing, language picker, share invite, and About info.
 */
@Composable
fun SettingsScreen(
    settings: AppSettingsState,
    onBackClick: () -> Unit,
    onLanguageSelected: (AppLanguage) -> Unit,
    onUpdateVideoSettings: (VideoSettings) -> Unit,
    onResetVideoSettings: () -> Unit,
    onSubmitFeedback: (FeedbackCategory, Int, String, String, Boolean) -> Unit,
    onDeleteFeedbackEntry: (String) -> Unit,
    onCalculateCacheBytes: suspend () -> Long,
    onClearCache: suspend () -> Long,
    onShowMessage: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var currentSubScreen by remember { mutableStateOf(SettingsSubScreen.MAIN) }
    var showLanguageDialog by remember { mutableStateOf(false) }
    var showClearCacheDialog by remember { mutableStateOf(false) }
    var showResetAdaptiveProfileDialog by remember { mutableStateOf(false) }
    var showAboutDialog by remember { mutableStateOf(false) }
    var cacheBytes by remember { mutableLongStateOf(0L) }
    var isCalculatingCache by remember { mutableStateOf(true) }
    var isClearingCache by remember { mutableStateOf(false) }
    var versionTapCount by remember { mutableIntStateOf(0) }
    var lastVersionTapMs by remember { mutableLongStateOf(0L) }
    var isRunningDiagnostics by remember { mutableStateOf(false) }
    var diagnosticsReport by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        NativeEngineConfig.initialize(context)
    }

    val nativeSafeModeActive by NativeEngineConfig.nativeSafeModeFlow.collectAsState()
    val nativeSafeModeSource by NativeEngineConfig.nativeSafeModeSourceFlow.collectAsState()
    val devDiagnosticsUnlocked by NativeEngineConfig.developerDiagnosticsUnlockedFlow.collectAsState()
    val nativePerfHudEnabled by NativeEngineConfig.nativePerfHudEnabledFlow.collectAsState()
    val diagVisibility = NativeEngineConfig.resolveSettingsDiagnosticsVisibility(
        isDeveloperUnlocked = devDiagnosticsUnlocked,
        safeModeActive = nativeSafeModeActive,
        safeModeSource = nativeSafeModeSource
    )

    val handleVersionRowTap: () -> Unit = {
        val nowMs = System.currentTimeMillis()
        val result = NativeEngineConfig.evaluateDeveloperUnlockTap(
            currentTaps = versionTapCount,
            alreadyUnlocked = devDiagnosticsUnlocked,
            nowMs = nowMs,
            lastTapMs = lastVersionTapMs
        )
        versionTapCount = result.nextTapCount
        lastVersionTapMs = nowMs
        if (result.unlockedNow) {
            NativeEngineConfig.setDeveloperDiagnosticsUnlocked(context, true)
        }
        result.toastMessage?.let(onShowMessage)
    }

    fun refreshCacheSize() {
        scope.launch {
            isCalculatingCache = true
            cacheBytes = withContext(Dispatchers.IO) { onCalculateCacheBytes() }
            isCalculatingCache = false
        }
    }

    LaunchedEffect(currentSubScreen) {
        if (currentSubScreen == SettingsSubScreen.MAIN) {
            refreshCacheSize()
        }
    }

    BackHandler(enabled = currentSubScreen != SettingsSubScreen.MAIN) {
        currentSubScreen = SettingsSubScreen.MAIN
    }

    val versionName = BuildConfig.VERSION_NAME
    val versionCode = BuildConfig.VERSION_CODE
    val deviceDiagnostics = remember(versionName, versionCode) {
        "App: FlowCut $versionName ($versionCode)\n" +
            "Device: ${Build.MANUFACTURER} ${Build.MODEL}\n" +
            "Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(FlowCutTheme.colors.surface0)
            .windowInsetsPadding(WindowInsets.statusBars)
            .windowInsetsPadding(WindowInsets.navigationBars)
    ) {
        when (currentSubScreen) {
            SettingsSubScreen.MAIN -> {
                SettingsMainContent(
                    settings = settings,
                    cacheLabel = if (isCalculatingCache) "Calculating..." else SettingsLogic.formatByteSize(cacheBytes),
                    versionLabel = "FlowCut $versionName",
                    versionSubtitle = "Version $versionName (Build $versionCode)",
                    showCompatibilityBanner = diagVisibility.showCompatibilityBanner,
                    showDeveloperDiagnostics = diagVisibility.showDeveloperDiagnostics,
                    nativeSafeModeActive = nativeSafeModeActive,
                    nativeSafeModeSource = nativeSafeModeSource,
                    nativePerfHudEnabled = nativePerfHudEnabled,
                    isRunningDiagnostics = isRunningDiagnostics,
                    runtimeTierLabel = if (nativeSafeModeActive) {
                        "LOW (Safe Mode)"
                    } else {
                        DeviceCapabilityStore.currentDeviceTier().name
                    },
                    pendingInitCount = NativeEngineCircuitBreaker.pendingNativeInitCount,
                    tripReason = NativeEngineCircuitBreaker.tripReason,
                    onBackClick = onBackClick,
                    onRestoreStandardModeClick = {
                        NativeEngineConfig.resetSafeMode(context)
                        onShowMessage("Standard performance mode restored")
                    },
                    onLanguageClick = { showLanguageDialog = true },
                    onVideoSettingClick = { currentSubScreen = SettingsSubScreen.VIDEO_SETTINGS },
                    onFaqClick = { currentSubScreen = SettingsSubScreen.FAQ },
                    onFeedbackClick = { currentSubScreen = SettingsSubScreen.FEEDBACK },
                    onInviteFriendsClick = {
                        shareInvite(context, versionName, onShowMessage)
                    },
                    onClearCacheClick = {
                        if (isClearingCache) return@SettingsMainContent
                        if (cacheBytes <= 0L) {
                            onShowMessage("Cache is already clean")
                        } else {
                            showClearCacheDialog = true
                        }
                    },
                    onResetAdaptiveProfileClick = { showResetAdaptiveProfileDialog = true },
                    onLegalClick = { currentSubScreen = SettingsSubScreen.LEGAL },
                    onVersionClick = handleVersionRowTap,
                    onAboutClick = { showAboutDialog = true },
                    onToggleForceSafeMode = { enabled ->
                        if (enabled) {
                            NativeEngineConfig.setSafeModeEnabled(
                                context,
                                true,
                                "Forced in Developer Diagnostics"
                            )
                        } else {
                            NativeEngineConfig.resetSafeMode(context)
                        }
                    },
                    onTogglePerfHud = { enabled ->
                        NativeEngineConfig.setNativePerfHudEnabled(context, enabled)
                    },
                    onRunFoundationDiagnostics = {
                        if (isRunningDiagnostics) return@SettingsMainContent
                        isRunningDiagnostics = true
                        scope.launch {
                            val report = withContext(Dispatchers.Default) {
                                NativeEngineBridge.runFoundationDiagnostics()
                            }
                            diagnosticsReport = report
                            isRunningDiagnostics = false
                        }
                    },
                    onResetCircuitBreaker = {
                        NativeEngineConfig.resetSafeMode(context)
                        onShowMessage("Circuit breaker reset to NORMAL")
                    },
                    onHideDeveloperDiagnostics = {
                        versionTapCount = 0
                        lastVersionTapMs = 0L
                        NativeEngineConfig.setDeveloperDiagnosticsUnlocked(context, false)
                        onShowMessage("Developer Diagnostics hidden")
                    }
                )
            }

            SettingsSubScreen.VIDEO_SETTINGS -> {
                VideoSettingsSubScreen(
                    videoSettings = settings.videoSettings,
                    onBackClick = { currentSubScreen = SettingsSubScreen.MAIN },
                    onUpdate = onUpdateVideoSettings,
                    onReset = {
                        onResetVideoSettings()
                        onShowMessage("Video settings reset to recommended defaults")
                    }
                )
            }

            SettingsSubScreen.FAQ -> {
                FaqSubScreen(
                    onBackClick = { currentSubScreen = SettingsSubScreen.MAIN },
                    onOpenFeedback = { currentSubScreen = SettingsSubScreen.FEEDBACK }
                )
            }

            SettingsSubScreen.FEEDBACK -> {
                FeedbackSubScreen(
                    history = settings.feedbackHistory,
                    deviceDiagnostics = deviceDiagnostics,
                    versionName = versionName,
                    onBackClick = { currentSubScreen = SettingsSubScreen.MAIN },
                    onSubmit = { category, rating, message, email, includeDevice ->
                        onSubmitFeedback(category, rating, message, email, includeDevice)
                        val subject = SettingsLogic.buildFeedbackEmailSubject(category, versionName)
                        val body = SettingsLogic.buildFeedbackEmailBody(
                            category = category,
                            rating = rating,
                            message = message,
                            email = email,
                            deviceInfo = if (includeDevice) deviceDiagnostics else null
                        )
                        val launched = launchEmailFeedback(context, subject, body)
                        if (launched) {
                            onShowMessage("Feedback saved & email composer opened")
                        } else {
                            copyTextToClipboard(context, "FlowCut Feedback", "$subject\n\n$body")
                            onShowMessage("Feedback saved locally & copied to clipboard")
                        }
                    },
                    onCopyEntry = { entry ->
                        copyTextToClipboard(context, "FlowCut Feedback", entry.message)
                        onShowMessage("Feedback copied to clipboard")
                    },
                    onDeleteEntry = onDeleteFeedbackEntry
                )
            }

            SettingsSubScreen.LEGAL -> {
                LegalSubScreen(
                    versionName = versionName,
                    onBackClick = { currentSubScreen = SettingsSubScreen.MAIN }
                )
            }
        }
    }

    // Language Selection Dialog
    if (showLanguageDialog) {
        FlowCutCustomDialog(
            onDismissRequest = { showLanguageDialog = false },
            title = "Language",
            confirmAction = FlowCutDialogAction(
                label = "Close",
                role = FlowCutDialogActionRole.NEUTRAL,
                onClick = { showLanguageDialog = false }
            )
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                AppLanguage.entries.forEach { lang ->
                    val selected = lang == settings.language
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(FlowCutShapes.Control)
                            .background(if (selected) FlowCutTheme.colors.bgAccent else Color.Transparent)
                            .clickable {
                                onLanguageSelected(lang)
                                showLanguageDialog = false
                                onShowMessage("Language set to ${lang.displayName}")
                            }
                            .padding(horizontal = 12.dp, vertical = 11.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = lang.nativeName,
                                color = FlowCutDialogTokens.TitleColor,
                                fontSize = 14.sp,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                            )
                            if (lang.nativeName != lang.displayName) {
                                Text(
                                    text = lang.displayName,
                                    color = FlowCutDialogTokens.MutedColor,
                                    fontSize = 11.5.sp
                                )
                            }
                        }
                        if (selected) {
                            Icon(
                                imageVector = Icons.Default.Check,
                                contentDescription = "Selected",
                                tint = FlowCutTheme.colors.accent,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            }
        }
    }

    // Clear Cache Confirmation Dialog
    if (showClearCacheDialog) {
        val formattedSize = SettingsLogic.formatByteSize(cacheBytes)
        FlowCutDialog(
            onDismissRequest = { showClearCacheDialog = false },
            title = "Clear Cache",
            message = "Clear $formattedSize of temporary preview and thumbnail cache? Your saved drafts and exported videos will not be affected.",
            confirmAction = FlowCutDialogAction(
                label = "Clear",
                role = FlowCutDialogActionRole.DESTRUCTIVE,
                onClick = {
                    showClearCacheDialog = false
                    scope.launch {
                        isClearingCache = true
                        val freed = withContext(Dispatchers.IO) { onClearCache() }
                        cacheBytes = withContext(Dispatchers.IO) { onCalculateCacheBytes() }
                        isClearingCache = false
                        onShowMessage("Cleared ${SettingsLogic.formatByteSize(freed)} of cache")
                    }
                }
            ),
            dismissAction = FlowCutDialogAction(
                label = "Cancel",
                role = FlowCutDialogActionRole.NEUTRAL,
                onClick = { showClearCacheDialog = false }
            )
        )
    }

    // Reset Adaptive Device Profile Confirmation Dialog
    if (showResetAdaptiveProfileDialog) {
        FlowCutDialog(
            onDismissRequest = { showResetAdaptiveProfileDialog = false },
            title = "Reset Adaptive Device Profile",
            message = "Clear learned codec adaptations and hardware export exclusions so FlowCut re-evaluates this device from defaults?",
            confirmAction = FlowCutDialogAction(
                label = "Reset",
                role = FlowCutDialogActionRole.DESTRUCTIVE,
                onClick = {
                    showResetAdaptiveProfileDialog = false
                    com.flowcut.app.engine.perf.DeviceCapabilityStore.resetLearnedQuirks()
                    com.flowcut.app.engine.export.ExportCoordinator.resetSessionGuard(context)
                    com.flowcut.app.engine.nativeengine.NativeEngineConfig.resetSafeMode(context)
                    onShowMessage("Adaptive device profile & Safe Mode reset")
                }
            ),
            dismissAction = FlowCutDialogAction(
                label = "Cancel",
                role = FlowCutDialogActionRole.NEUTRAL,
                onClick = { showResetAdaptiveProfileDialog = false }
            )
        )
    }

    // Native Foundation Diagnostics Result Dialog
    diagnosticsReport?.let { report ->
        val overallPass = report.contains("OVERALL: PASS")
        FlowCutCustomDialog(
            onDismissRequest = { diagnosticsReport = null },
            title = if (overallPass) "Native Foundation: PASS" else "Native Foundation: CHECK",
            confirmAction = FlowCutDialogAction(
                label = "Copy Report",
                role = FlowCutDialogActionRole.PRIMARY,
                onClick = {
                    copyTextToClipboard(context, "FlowCut Native Diagnostics", report)
                    onShowMessage("Diagnostics report copied")
                }
            ),
            dismissAction = FlowCutDialogAction(
                label = "Close",
                role = FlowCutDialogActionRole.NEUTRAL,
                onClick = { diagnosticsReport = null }
            )
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 340.dp)
                    .verticalScroll(rememberScrollState())
                    .clip(FlowCutShapes.Control)
                    .background(FlowCutTheme.colors.surface0)
                    .padding(10.dp)
            ) {
                Text(
                    text = report,
                    color = FlowCutTheme.colors.textPrimary,
                    fontSize = 11.sp,
                    fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                    lineHeight = 15.sp
                )
            }
        }
    }

    // About FlowCut Dialog
    if (showAboutDialog) {
        FlowCutCustomDialog(
            onDismissRequest = { showAboutDialog = false },
            title = "About FlowCut",
            confirmAction = FlowCutDialogAction(
                label = "Copy Info",
                role = FlowCutDialogActionRole.PRIMARY,
                onClick = {
                    copyTextToClipboard(context, "FlowCut App Info", deviceDiagnostics)
                    showAboutDialog = false
                    onShowMessage("App info copied to clipboard")
                }
            ),
            dismissAction = FlowCutDialogAction(
                label = "Close",
                role = FlowCutDialogActionRole.NEUTRAL,
                onClick = { showAboutDialog = false }
            )
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                AboutInfoRow("Version", versionName)
                AboutInfoRow("Build", versionCode.toString())
                AboutInfoRow("Package", context.packageName)
                AboutInfoRow("Device", "${Build.MANUFACTURER} ${Build.MODEL}")
                AboutInfoRow("Android", "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            }
        }
    }
}

@Composable
private fun SettingsTopBar(
    title: String,
    onBackClick: () -> Unit,
    trailingAction: (@Composable () -> Unit)? = null
) {
    val colors = FlowCutTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(56.dp)
            .background(colors.surface0)
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(
            onClick = onBackClick,
            modifier = Modifier.size(48.dp)
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = "Back",
                tint = colors.textPrimary,
                modifier = Modifier.size(24.dp)
            )
        }
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = title,
            color = colors.textPrimary,
            fontSize = 20.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        if (trailingAction != null) {
            trailingAction()
        }
    }
}

@Composable
private fun SettingsMainContent(
    settings: AppSettingsState,
    cacheLabel: String,
    versionLabel: String,
    versionSubtitle: String,
    showCompatibilityBanner: Boolean,
    showDeveloperDiagnostics: Boolean,
    nativeSafeModeActive: Boolean,
    nativeSafeModeSource: NativeSafeModeSource,
    nativePerfHudEnabled: Boolean,
    isRunningDiagnostics: Boolean,
    runtimeTierLabel: String,
    pendingInitCount: Int,
    tripReason: String,
    onBackClick: () -> Unit,
    onRestoreStandardModeClick: () -> Unit,
    onLanguageClick: () -> Unit,
    onVideoSettingClick: () -> Unit,
    onFaqClick: () -> Unit,
    onFeedbackClick: () -> Unit,
    onInviteFriendsClick: () -> Unit,
    onClearCacheClick: () -> Unit,
    onResetAdaptiveProfileClick: () -> Unit,
    onLegalClick: () -> Unit,
    onVersionClick: () -> Unit,
    onAboutClick: () -> Unit,
    onToggleForceSafeMode: (Boolean) -> Unit,
    onTogglePerfHud: (Boolean) -> Unit,
    onRunFoundationDiagnostics: () -> Unit,
    onResetCircuitBreaker: () -> Unit,
    onHideDeveloperDiagnostics: () -> Unit
) {
    val colors = FlowCutTheme.colors
    val dividerColor = colors.border.copy(alpha = 0.55f)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.surface0)
    ) {
        SettingsTopBar(title = "Settings", onBackClick = onBackClick)

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(bottom = 28.dp)
        ) {
            if (showCompatibilityBanner) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 18.dp, vertical = 10.dp)
                        .clip(FlowCutShapes.Control)
                        .background(colors.surface1)
                        .border(1.dp, colors.accent.copy(alpha = 0.45f), FlowCutShapes.Control)
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "Compatibility Mode Active",
                        color = colors.textPrimary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "FlowCut automatically adjusted performance for stability on this device",
                        color = colors.textMuted,
                        fontSize = 12.5.sp,
                        lineHeight = 17.sp
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        Box(
                            modifier = Modifier
                                .clip(FlowCutShapes.Control)
                                .background(colors.bgAccent)
                                .border(1.dp, colors.accent, FlowCutShapes.Control)
                                .clickable { onRestoreStandardModeClick() }
                                .padding(horizontal = 12.dp, vertical = 7.dp)
                        ) {
                            Text(
                                text = "Restore Standard Mode",
                                color = colors.accent,
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
            }

            // Section 1: General
            SettingsSectionHeader(title = "General")

            SettingsRowItem(
                icon = Icons.Outlined.Language,
                title = "Language",
                subtitle = settings.language.nativeName,
                onClick = onLanguageClick
            )
            SettingsRowDivider(dividerColor)

            SettingsRowItem(
                icon = Icons.Outlined.VideoSettings,
                title = "Video Setting",
                subtitle = SettingsLogic.formatVideoSettingsSummary(settings.videoSettings),
                onClick = onVideoSettingClick
            )
            SettingsRowDivider(dividerColor)

            SettingsRowItem(
                icon = Icons.Outlined.HelpOutline,
                title = "FAQ",
                onClick = onFaqClick
            )
            SettingsRowDivider(dividerColor)

            SettingsRowItem(
                icon = Icons.Outlined.MarkEmailUnread,
                title = "Feedback",
                onClick = onFeedbackClick
            )
            SettingsRowDivider(dividerColor)

            SettingsRowItem(
                icon = Icons.Outlined.Share,
                title = "Invite Friends",
                onClick = onInviteFriendsClick
            )
            SettingsRowDivider(dividerColor)

            SettingsRowItem(
                icon = Icons.Outlined.CleaningServices,
                title = "Clear Cache",
                subtitle = cacheLabel,
                onClick = onClearCacheClick
            )
            SettingsRowDivider(dividerColor)

            SettingsRowItem(
                icon = Icons.Outlined.Refresh,
                title = "Reset Adaptive Device Profile",
                subtitle = "Clear learned codec & export safeguards",
                onClick = onResetAdaptiveProfileClick
            )
            SettingsRowDivider(dividerColor)

            Spacer(modifier = Modifier.height(8.dp))

            // Section 2: Others
            SettingsSectionHeader(title = "Others")

            SettingsRowItem(
                icon = Icons.Outlined.MenuBook,
                title = "Legal",
                onClick = onLegalClick
            )
            SettingsRowDivider(dividerColor)

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onVersionClick)
                    .padding(horizontal = 18.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Outlined.Info,
                    contentDescription = versionLabel,
                    tint = colors.textPrimary,
                    modifier = Modifier.size(22.dp)
                )
                Spacer(modifier = Modifier.width(24.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = versionLabel,
                        color = colors.textPrimary,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Normal,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = versionSubtitle,
                        color = colors.textMuted,
                        fontSize = 12.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Box(
                    modifier = Modifier
                        .clip(FlowCutShapes.Control)
                        .background(colors.surface1)
                        .border(0.75.dp, colors.border, FlowCutShapes.Control)
                        .clickable { onAboutClick() }
                        .padding(horizontal = 10.dp, vertical = 5.dp)
                ) {
                    Text(
                        text = "About",
                        color = colors.textSecondary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }

            if (showDeveloperDiagnostics) {
                Spacer(modifier = Modifier.height(8.dp))
                SettingsSectionHeader(title = "Developer Diagnostics")

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 18.dp)
                        .clip(FlowCutShapes.Control)
                        .background(colors.surface1)
                        .border(1.dp, colors.border, FlowCutShapes.Control)
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "Circuit Breaker: ${nativeSafeModeSource.name}",
                            color = colors.textPrimary,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "Tier: $runtimeTierLabel · Pending Inits: $pendingInitCount",
                            color = colors.textMuted,
                            fontSize = 12.sp
                        )
                        if (tripReason.isNotBlank()) {
                            Text(
                                text = "Reason: $tripReason",
                                color = colors.textSecondary,
                                fontSize = 11.5.sp
                            )
                        }
                    }

                    HorizontalDivider(thickness = 0.5.dp, color = dividerColor)

                    SettingsSwitchRow(
                        title = "Show Native Perf HUD",
                        subtitle = "Overlay live preview FPS, governor tier, HW/SW decoders & export stats",
                        checked = nativePerfHudEnabled,
                        onCheckedChange = onTogglePerfHud
                    )

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(FlowCutShapes.Control)
                            .background(colors.surface0)
                            .border(1.dp, colors.border, FlowCutShapes.Control)
                            .clickable(enabled = !isRunningDiagnostics) {
                                onRunFoundationDiagnostics()
                            }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (isRunningDiagnostics) "Running 5-Layer Diagnostics..." else "Run Foundation Diagnostics",
                                color = colors.textPrimary,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium
                            )
                            Text(
                                text = "Verifies C++20 Graph, FFmpeg, Oboe, MediaCodec & EGL/GLES3 on this device",
                                color = colors.textMuted,
                                fontSize = 11.5.sp
                            )
                        }
                        if (isRunningDiagnostics) {
                            androidx.compose.material3.CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = colors.accent
                            )
                        } else {
                            Text(
                                text = "RUN",
                                color = colors.accent,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }

                    SettingsSwitchRow(
                        title = "Force Safe Mode (QA / Software Decode)",
                        subtitle = if (nativeSafeModeActive) {
                            "Software decode & LOW-tier caps active until reset"
                        } else {
                            "Force CPU software decode/encode & conservative caps for QA testing"
                        },
                        checked = nativeSafeModeActive,
                        onCheckedChange = onToggleForceSafeMode
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(FlowCutShapes.Control)
                                .background(colors.surface0)
                                .border(1.dp, colors.border, FlowCutShapes.Control)
                                .clickable { onResetCircuitBreaker() }
                                .padding(vertical = 9.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "Reset Circuit Breaker",
                                color = colors.textPrimary,
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(FlowCutShapes.Control)
                                .background(colors.surface0)
                                .border(1.dp, colors.border, FlowCutShapes.Control)
                                .clickable { onHideDeveloperDiagnostics() }
                                .padding(vertical = 9.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "Hide Developer Diagnostics",
                                color = colors.textMuted,
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsSectionHeader(title: String) {
    Text(
        text = title,
        color = FlowCutTheme.colors.textSecondary,
        fontSize = 13.sp,
        fontWeight = FontWeight.Normal,
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 18.dp, end = 18.dp, top = 12.dp, bottom = 6.dp)
    )
}

@Composable
private fun SettingsRowItem(
    icon: ImageVector,
    title: String,
    subtitle: String? = null,
    onClick: () -> Unit
) {
    val colors = FlowCutTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = title,
            tint = colors.textPrimary,
            modifier = Modifier.size(22.dp)
        )
        Spacer(modifier = Modifier.width(24.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                color = colors.textPrimary,
                fontSize = 16.sp,
                fontWeight = FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (!subtitle.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    color = colors.textMuted,
                    fontSize = 12.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun SettingsRowDivider(color: Color) {
    HorizontalDivider(
        modifier = Modifier.padding(horizontal = 18.dp),
        thickness = 0.5.dp,
        color = color
    )
}

// =====================================================================
// Dedicated Video Setting Sub-Screen
// =====================================================================

@Composable
private fun VideoSettingsSubScreen(
    videoSettings: VideoSettings,
    onBackClick: () -> Unit,
    onUpdate: (VideoSettings) -> Unit,
    onReset: () -> Unit
) {
    val colors = FlowCutTheme.colors
    val maxExportRes = com.flowcut.app.engine.export.ExportCapabilityResolver.maxExportResolution()
    val resolutions = listOf(720, 1080, 1440, 2160).filter { it <= maxExportRes }.ifEmpty { listOf(720, 1080) }
    val frameRates = listOf(24, 30, 60)
    val bitratePresets = listOf(0, 1, 2)
    val aspectOptions = listOf(-1, 0, 1, 2, 3)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.surface0)
    ) {
        SettingsTopBar(
            title = "Video Setting",
            onBackClick = onBackClick,
            trailingAction = {
                Text(
                    text = "Reset",
                    color = colors.accent,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier
                        .clip(FlowCutShapes.Control)
                        .clickable { onReset() }
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                )
            }
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            VideoOptionGroup(
                title = "Default Export Resolution",
                subtitle = "Applied automatically when opening the Export panel",
                options = resolutions,
                selected = videoSettings.defaultResolution.coerceAtMost(maxExportRes),
                labelFor = { SettingsLogic.resolutionLabel(it) },
                onSelect = { onUpdate(videoSettings.copy(defaultResolution = it.coerceAtMost(maxExportRes))) }
            )

            VideoOptionGroup(
                title = "Default Frame Rate",
                subtitle = "Higher frame rates produce smoother motion",
                options = frameRates,
                selected = videoSettings.defaultFps,
                labelFor = { "$it fps" },
                onSelect = { onUpdate(videoSettings.copy(defaultFps = it)) }
            )

            VideoOptionGroup(
                title = "Default Quality Preset",
                subtitle = "Balances output file size and video sharpness",
                options = bitratePresets,
                selected = videoSettings.defaultBitratePreset,
                labelFor = { SettingsLogic.bitratePresetLabel(it) },
                onSelect = { onUpdate(videoSettings.copy(defaultBitratePreset = it)) }
            )

            VideoOptionGroup(
                title = "Default Canvas Aspect Ratio",
                subtitle = "Auto detects orientation from the first imported clip",
                options = aspectOptions,
                selected = videoSettings.defaultAspectRatioId,
                labelFor = { SettingsLogic.aspectRatioLabel(it) },
                onSelect = { onUpdate(videoSettings.copy(defaultAspectRatioId = it)) }
            )

            HorizontalDivider(thickness = 0.5.dp, color = colors.border.copy(alpha = 0.5f))

            SettingsSwitchRow(
                title = "Auto-Save Drafts",
                subtitle = "Automatically save timeline edits to Drafts on Home screen",
                checked = videoSettings.autoSaveEnabled,
                onCheckedChange = { onUpdate(videoSettings.copy(autoSaveEnabled = it)) }
            )

            SettingsSwitchRow(
                title = "Keep Screen On During Preview",
                subtitle = "Prevent screen sleep while reviewing long timelines",
                checked = videoSettings.keepScreenOnPreview,
                onCheckedChange = { onUpdate(videoSettings.copy(keepScreenOnPreview = it)) }
            )

            Spacer(modifier = Modifier.height(12.dp))
        }
    }
}

@Composable
private fun <T> VideoOptionGroup(
    title: String,
    subtitle: String,
    options: List<T>,
    selected: T,
    labelFor: (T) -> String,
    onSelect: (T) -> Unit
) {
    val colors = FlowCutTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = title,
            color = colors.textPrimary,
            fontSize = 15.sp,
            fontWeight = FontWeight.Medium
        )
        Text(
            text = subtitle,
            color = colors.textMuted,
            fontSize = 12.sp
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            options.forEach { option ->
                val isSelected = option == selected
                Box(
                    modifier = Modifier
                        .clip(FlowCutShapes.Control)
                        .background(if (isSelected) colors.bgAccent else colors.surface1)
                        .border(
                            width = 1.dp,
                            color = if (isSelected) colors.accent else colors.border,
                            shape = FlowCutShapes.Control
                        )
                        .clickable { onSelect(option) }
                        .padding(horizontal = 14.dp, vertical = 9.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = labelFor(option),
                        color = if (isSelected) colors.accent else colors.textPrimary,
                        fontSize = 13.sp,
                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingsSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    val colors = FlowCutTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                color = colors.textPrimary,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = subtitle,
                color = colors.textMuted,
                fontSize = 12.sp
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = colors.onAccent,
                checkedTrackColor = colors.accent,
                uncheckedThumbColor = colors.textSecondary,
                uncheckedTrackColor = colors.surface2,
                uncheckedBorderColor = colors.border
            )
        )
    }
}

// =====================================================================
// Dedicated FAQ Screen (Separate Full Screen as Requested)
// =====================================================================

@Composable
private fun FaqSubScreen(
    onBackClick: () -> Unit,
    onOpenFeedback: () -> Unit
) {
    val colors = FlowCutTheme.colors
    var searchQuery by remember { mutableStateOf("") }
    var selectedCategory by remember { mutableStateOf(FaqCategory.ALL) }
    var expandedIds by remember { mutableStateOf(setOf(SettingsLogic.DEFAULT_FAQ_ITEMS.first().id)) }

    val filteredItems = remember(searchQuery, selectedCategory) {
        SettingsLogic.filterFaqItems(SettingsLogic.DEFAULT_FAQ_ITEMS, searchQuery, selectedCategory)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.surface0)
    ) {
        SettingsTopBar(title = "FAQ", onBackClick = onBackClick)

        // Search Bar
        OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            singleLine = true,
            placeholder = {
                Text(
                    text = "Search questions...",
                    color = colors.textMuted,
                    fontSize = 13.5.sp
                )
            },
            leadingIcon = {
                Icon(
                    imageVector = Icons.Default.Search,
                    contentDescription = "Search",
                    tint = colors.textSecondary,
                    modifier = Modifier.size(19.dp)
                )
            },
            trailingIcon = if (searchQuery.isNotEmpty()) {
                {
                    IconButton(onClick = { searchQuery = "" }) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Clear search",
                            tint = colors.textSecondary,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            } else {
                null
            },
            colors = TextFieldDefaults.colors(
                focusedContainerColor = colors.surface1,
                unfocusedContainerColor = colors.surface1,
                focusedTextColor = colors.textPrimary,
                unfocusedTextColor = colors.textPrimary,
                focusedIndicatorColor = colors.accent,
                unfocusedIndicatorColor = colors.border,
                cursorColor = colors.accent
            ),
            shape = FlowCutShapes.Control,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp)
        )

        // Category Filter Row
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            FaqCategory.entries.forEach { category ->
                val isSelected = category == selectedCategory
                Box(
                    modifier = Modifier
                        .clip(FlowCutShapes.Control)
                        .background(if (isSelected) colors.bgAccent else colors.surface1)
                        .border(
                            width = 1.dp,
                            color = if (isSelected) colors.accent else colors.border,
                            shape = FlowCutShapes.Control
                        )
                        .clickable { selectedCategory = category }
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Text(
                        text = category.label,
                        color = if (isSelected) colors.accent else colors.textSecondary,
                        fontSize = 12.5.sp,
                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal
                    )
                }
            }
        }

        // FAQ Accordion List
        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (filteredItems.isEmpty()) {
                item {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 40.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = "No matching FAQ found",
                            color = colors.textPrimary,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Medium
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "Try a different keyword or send us your question.",
                            color = colors.textSecondary,
                            fontSize = 12.5.sp
                        )
                    }
                }
            } else {
                items(filteredItems, key = { it.id }) { faq ->
                    val expanded = faq.id in expandedIds
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(FlowCutShapes.Control)
                            .background(colors.surface1)
                            .border(
                                width = 0.75.dp,
                                color = if (expanded) colors.accent.copy(alpha = 0.55f) else colors.border,
                                shape = FlowCutShapes.Control
                            )
                            .clickable {
                                expandedIds = if (expanded) expandedIds - faq.id else expandedIds + faq.id
                            }
                            .padding(horizontal = 14.dp, vertical = 12.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = faq.category.label,
                                    color = colors.accent,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = faq.question,
                                    color = colors.textPrimary,
                                    fontSize = 14.5.sp,
                                    fontWeight = FontWeight.Medium,
                                    lineHeight = 20.sp
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            Icon(
                                imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                contentDescription = if (expanded) "Collapse" else "Expand",
                                tint = colors.textSecondary,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        AnimatedVisibility(visible = expanded) {
                            Column {
                                Spacer(modifier = Modifier.height(10.dp))
                                HorizontalDivider(thickness = 0.5.dp, color = colors.border)
                                Spacer(modifier = Modifier.height(10.dp))
                                Text(
                                    text = faq.answer,
                                    color = colors.textSecondary,
                                    fontSize = 13.sp,
                                    lineHeight = 19.sp
                                )
                            }
                        }
                    }
                }
            }

            // Footer CTA to jump directly to Feedback section
            item {
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(FlowCutShapes.Control)
                        .background(colors.surface1)
                        .border(0.75.dp, colors.border, FlowCutShapes.Control)
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Still need help?",
                            color = colors.textPrimary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = "Send your question directly from Feedback",
                            color = colors.textMuted,
                            fontSize = 12.sp
                        )
                    }
                    Spacer(modifier = Modifier.width(10.dp))
                    FlowCutGradientButton(
                        onClick = onOpenFeedback,
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                    ) {
                        Text(
                            text = "Feedback",
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
                Spacer(modifier = Modifier.height(16.dp))
            }
        }
    }
}

// =====================================================================
// Dedicated Feedback Section Screen (Separate Section as Requested)
// =====================================================================

@Composable
private fun FeedbackSubScreen(
    history: List<FeedbackEntry>,
    deviceDiagnostics: String,
    versionName: String,
    onBackClick: () -> Unit,
    onSubmit: (FeedbackCategory, Int, String, String, Boolean) -> Unit,
    onCopyEntry: (FeedbackEntry) -> Unit,
    onDeleteEntry: (String) -> Unit
) {
    val colors = FlowCutTheme.colors
    var selectedCategory by remember { mutableStateOf(FeedbackCategory.BUG) }
    var rating by remember { mutableIntStateOf(5) }
    var message by remember { mutableStateOf("") }
    var email by remember { mutableStateOf("") }
    var includeDeviceInfo by remember { mutableStateOf(true) }
    var validationError by remember { mutableStateOf<String?>(null) }

    val dateFormatter = remember { SimpleDateFormat("dd MMM, HH:mm", Locale.US) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.surface0)
    ) {
        SettingsTopBar(title = "Feedback", onBackClick = onBackClick)

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // 1. Category Selector
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Topic",
                    color = colors.textPrimary,
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.Medium
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FeedbackCategory.entries.forEach { category ->
                        val isSelected = category == selectedCategory
                        Box(
                            modifier = Modifier
                                .clip(FlowCutShapes.Control)
                                .background(if (isSelected) colors.bgAccent else colors.surface1)
                                .border(
                                    width = 1.dp,
                                    color = if (isSelected) colors.accent else colors.border,
                                    shape = FlowCutShapes.Control
                                )
                                .clickable { selectedCategory = category }
                                .padding(horizontal = 12.dp, vertical = 8.dp)
                        ) {
                            Text(
                                text = category.label,
                                color = if (isSelected) colors.accent else colors.textSecondary,
                                fontSize = 12.5.sp,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal
                            )
                        }
                    }
                }
            }

            // 2. Experience Rating
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "Your Experience",
                    color = colors.textPrimary,
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.Medium
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    for (star in 1..5) {
                        val filled = star <= rating
                        IconButton(
                            onClick = { rating = star },
                            modifier = Modifier.size(36.dp)
                        ) {
                            Icon(
                                imageVector = if (filled) Icons.Default.Star else Icons.Outlined.StarOutline,
                                contentDescription = "$star stars",
                                tint = if (filled) colors.accent else colors.textMuted,
                                modifier = Modifier.size(26.dp)
                            )
                        }
                    }
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "$rating / 5",
                        color = colors.textSecondary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }

            // 3. Feedback Message Input
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Details",
                        color = colors.textPrimary,
                        fontSize = 14.5.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        text = "${message.length}/${SettingsLogic.MAX_FEEDBACK_LENGTH}",
                        color = colors.textMuted,
                        fontSize = 11.5.sp
                    )
                }
                OutlinedTextField(
                    value = message,
                    onValueChange = {
                        if (it.length <= SettingsLogic.MAX_FEEDBACK_LENGTH) {
                            message = it
                            if (validationError != null) validationError = null
                        }
                    },
                    placeholder = {
                        Text(
                            text = "Describe your bug, suggestion, or export issue...",
                            color = colors.textMuted,
                            fontSize = 13.5.sp
                        )
                    },
                    minLines = 4,
                    maxLines = 7,
                    colors = TextFieldDefaults.colors(
                        focusedContainerColor = colors.surface1,
                        unfocusedContainerColor = colors.surface1,
                        focusedTextColor = colors.textPrimary,
                        unfocusedTextColor = colors.textPrimary,
                        focusedIndicatorColor = colors.accent,
                        unfocusedIndicatorColor = colors.border,
                        cursorColor = colors.accent
                    ),
                    shape = FlowCutShapes.Control,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            // 4. Optional Contact Email
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "Contact Email (Optional)",
                    color = colors.textPrimary,
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.Medium
                )
                OutlinedTextField(
                    value = email,
                    onValueChange = {
                        email = it
                        if (validationError != null) validationError = null
                    },
                    singleLine = true,
                    placeholder = {
                        Text(
                            text = "you@example.com",
                            color = colors.textMuted,
                            fontSize = 13.5.sp
                        )
                    },
                    colors = TextFieldDefaults.colors(
                        focusedContainerColor = colors.surface1,
                        unfocusedContainerColor = colors.surface1,
                        focusedTextColor = colors.textPrimary,
                        unfocusedTextColor = colors.textPrimary,
                        focusedIndicatorColor = colors.accent,
                        unfocusedIndicatorColor = colors.border,
                        cursorColor = colors.accent
                    ),
                    shape = FlowCutShapes.Control,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            // 5. Device Diagnostics Switch
            SettingsSwitchRow(
                title = "Include Device & App Info",
                subtitle = "FlowCut $versionName · ${Build.MODEL} · Android ${Build.VERSION.RELEASE}",
                checked = includeDeviceInfo,
                onCheckedChange = { includeDeviceInfo = it }
            )

            if (validationError != null) {
                Text(
                    text = validationError.orEmpty(),
                    color = colors.danger,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium
                )
            }

            // 6. Primary Send Feedback Action
            FlowCutGradientButton(
                onClick = {
                    val error = SettingsLogic.validateFeedback(message, email)
                    if (error != null) {
                        validationError = error
                    } else {
                        onSubmit(selectedCategory, rating, message.trim(), email.trim(), includeDeviceInfo)
                        message = ""
                        validationError = null
                    }
                },
                contentPadding = PaddingValues(vertical = 13.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = "Send Feedback",
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }

            // 7. Saved Feedback History Section
            if (history.isNotEmpty()) {
                Spacer(modifier = Modifier.height(4.dp))
                HorizontalDivider(thickness = 0.5.dp, color = colors.border.copy(alpha = 0.55f))
                Text(
                    text = "Recent Feedback (${history.size})",
                    color = colors.textSecondary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium
                )
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    history.forEach { entry ->
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(FlowCutShapes.Control)
                                .background(colors.surface1)
                                .border(0.75.dp, colors.border, FlowCutShapes.Control)
                                .clickable { onCopyEntry(entry) }
                                .padding(horizontal = 12.dp, vertical = 10.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = "${entry.categoryName} · ${entry.rating}/5",
                                    color = colors.accent,
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = dateFormatter.format(Date(entry.timestampMs)),
                                        color = colors.textMuted,
                                        fontSize = 11.sp
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Icon(
                                        imageVector = Icons.Default.DeleteOutline,
                                        contentDescription = "Delete feedback entry",
                                        tint = colors.textMuted,
                                        modifier = Modifier
                                            .size(18.dp)
                                            .clickable { onDeleteEntry(entry.id) }
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = entry.message,
                                color = colors.textPrimary,
                                fontSize = 13.sp,
                                lineHeight = 18.sp
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(20.dp))
        }
    }
}

// =====================================================================
// Dedicated Legal Sub-Screen (Privacy Policy, Terms, Open-Source Licenses)
// =====================================================================

@Composable
private fun LegalSubScreen(
    versionName: String,
    onBackClick: () -> Unit
) {
    val colors = FlowCutTheme.colors
    var selectedTab by remember { mutableStateOf(LegalTab.PRIVACY) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.surface0)
    ) {
        SettingsTopBar(title = "Legal", onBackClick = onBackClick)

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            LegalTab.entries.forEach { tab ->
                val isSelected = tab == selectedTab
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(FlowCutShapes.Control)
                        .background(if (isSelected) colors.bgAccent else colors.surface1)
                        .border(
                            width = 1.dp,
                            color = if (isSelected) colors.accent else colors.border,
                            shape = FlowCutShapes.Control
                        )
                        .clickable { selectedTab = tab }
                        .padding(vertical = 9.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = tab.title,
                        color = if (isSelected) colors.accent else colors.textSecondary,
                        fontSize = 12.sp,
                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            when (selectedTab) {
                LegalTab.PRIVACY -> {
                    LegalSectionBlock(
                        heading = "On-Device Processing",
                        body = "FlowCut processes all video, audio, overlay, filter, and export operations locally on your device. Your media files and drafts are never uploaded to external servers."
                    )
                    LegalSectionBlock(
                        heading = "Storage & Media Permissions",
                        body = "Media access is used strictly to import videos, photos, and audio clips that you explicitly select, and to save your finished exported videos to your device gallery."
                    )
                    LegalSectionBlock(
                        heading = "Microphone Permission",
                        body = "Microphone access is requested only when you choose to record a voiceover inside the Audio tool. Recordings remain stored locally with your project."
                    )
                    LegalSectionBlock(
                        heading = "Local Preferences & Feedback",
                        body = "Settings such as language, default export options, and feedback history are stored locally on your device. Feedback emails are only sent when you confirm inside your email app."
                    )
                }

                LegalTab.TERMS -> {
                    LegalSectionBlock(
                        heading = "Usage",
                        body = "FlowCut $versionName is provided as an on-device video editing application. You retain full ownership of all content you import, edit, and export."
                    )
                    LegalSectionBlock(
                        heading = "Content Responsibility",
                        body = "You are responsible for ensuring you have the necessary rights to any videos, images, music, or audio tracks that you edit and share using FlowCut."
                    )
                    LegalSectionBlock(
                        heading = "Local Drafts & Backups",
                        body = "Project drafts are stored locally on your device. Uninstalling the application or deleting source media from device storage may make drafts unavailable."
                    )
                }

                LegalTab.LICENSES -> {
                    LegalSectionBlock(
                        heading = "Android Jetpack & Compose",
                        body = "Licensed under the Apache License, Version 2.0. Used for UI rendering, lifecycle management, and activity navigation."
                    )
                    LegalSectionBlock(
                        heading = "Kotlin & Kotlinx Coroutines / Serialization",
                        body = "Licensed under the Apache License, Version 2.0. Used for asynchronous media processing and local project serialization."
                    )
                    LegalSectionBlock(
                        heading = "Android MediaCodec & OpenGL ES",
                        body = "System platform media APIs used for hardware-accelerated video decoding, real-time preview composition, and MP4 export."
                    )
                }
            }
            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

@Composable
private fun LegalSectionBlock(heading: String, body: String) {
    val colors = FlowCutTheme.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(FlowCutShapes.Control)
            .background(colors.surface1)
            .border(0.75.dp, colors.border, FlowCutShapes.Control)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Text(
            text = heading,
            color = colors.textPrimary,
            fontSize = 14.5.sp,
            fontWeight = FontWeight.SemiBold
        )
        Text(
            text = body,
            color = colors.textSecondary,
            fontSize = 13.sp,
            lineHeight = 19.sp
        )
    }
}

@Composable
private fun AboutInfoRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            color = FlowCutDialogTokens.MutedColor,
            fontSize = 13.sp
        )
        Spacer(modifier = Modifier.width(12.dp))
        Text(
            text = value,
            color = FlowCutDialogTokens.TitleColor,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

private fun shareInvite(
    context: Context,
    versionName: String,
    onShowMessage: (String) -> Unit
) {
    try {
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "Try FlowCut Video Editor")
            putExtra(Intent.EXTRA_TEXT, SettingsLogic.buildInviteShareText(versionName))
        }
        val chooser = Intent.createChooser(shareIntent, "Invite Friends")
        chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(chooser)
    } catch (_: Throwable) {
        copyTextToClipboard(context, "FlowCut Invite", SettingsLogic.buildInviteShareText(versionName))
        onShowMessage("Invite text copied to clipboard")
    }
}

private fun launchEmailFeedback(
    context: Context,
    subject: String,
    body: String
): Boolean {
    return try {
        val uri = Uri.Builder()
            .scheme("mailto")
            .opaquePart(SettingsLogic.SUPPORT_EMAIL)
            .build()
        val intent = Intent(Intent.ACTION_SENDTO, uri).apply {
            putExtra(Intent.EXTRA_EMAIL, arrayOf(SettingsLogic.SUPPORT_EMAIL))
            putExtra(Intent.EXTRA_SUBJECT, subject)
            putExtra(Intent.EXTRA_TEXT, body)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (intent.resolveActivity(context.packageManager) != null) {
            val chooser = Intent.createChooser(intent, "Send Feedback")
            chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(chooser)
            true
        } else {
            false
        }
    } catch (_: Throwable) {
        false
    }
}

private fun copyTextToClipboard(context: Context, label: String, text: String) {
    try {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clipboard?.setPrimaryClip(ClipData.newPlainText(label, text))
    } catch (_: Throwable) {
        // Best effort
    }
}
