package com.flowcut.app.ui

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.flowcut.app.storage.GalleryColorPreset
import com.flowcut.app.storage.GalleryLogic
import com.flowcut.app.storage.GalleryMediaItem
import com.flowcut.app.storage.GalleryMediaKind
import com.flowcut.app.storage.GalleryMediaRepository
import com.flowcut.app.storage.GallerySelectionItem
import com.flowcut.app.storage.GalleryTab
import com.flowcut.app.storage.GalleryThumbnailCache
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

@Composable
fun GalleryScreen(
    maxSelectable: Int,
    isImporting: Boolean = false,
    onBackClick: () -> Unit,
    onConfirmSelection: (List<GallerySelectionItem>) -> Unit,
    onShowMessage: (String) -> Unit = {}
) {
    val colors = FlowCutTheme.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val tabs = remember { GalleryTab.entries }
    val pagerState = rememberPagerState(initialPage = 0, pageCount = { tabs.size })

    val videoGridState = rememberLazyGridState()
    val photoGridState = rememberLazyGridState()
    val colorGridState = rememberLazyGridState()

    val requiredPermissions = remember {
        GalleryLogic.requiredMediaPermissions(Build.VERSION.SDK_INT)
    }

    var grantedPermissions by remember {
        mutableStateOf(readGrantedPermissions(context, requiredPermissions))
    }
    var mediaReloadToken by remember { mutableIntStateOf(0) }
    var permissionRequestedOnce by remember { mutableStateOf(false) }

    val hasMediaAccess by remember(grantedPermissions) {
        derivedStateOf {
            GalleryLogic.hasAnyGalleryMediaAccess(Build.VERSION.SDK_INT, grantedPermissions)
        }
    }
    val isPartialAccess by remember(grantedPermissions) {
        derivedStateOf {
            GalleryLogic.isPartialMediaAccessOnly(Build.VERSION.SDK_INT, grantedPermissions)
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        grantedPermissions = readGrantedPermissions(context, requiredPermissions)
        mediaReloadToken++
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    var hasResumedOnce by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        val currentGranted = readGrantedPermissions(context, requiredPermissions)
        grantedPermissions = currentGranted
        if (!GalleryLogic.hasAnyGalleryMediaAccess(Build.VERSION.SDK_INT, currentGranted) && !permissionRequestedOnce) {
            permissionRequestedOnce = true
            permissionLauncher.launch(requiredPermissions.toTypedArray())
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                val updatedGranted = readGrantedPermissions(context, requiredPermissions)
                val permsChanged = updatedGranted != grantedPermissions
                if (permsChanged) {
                    grantedPermissions = updatedGranted
                }
                if (hasResumedOnce || permsChanged) {
                    mediaReloadToken++
                }
                hasResumedOnce = true
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    var videos by remember { mutableStateOf<List<GalleryMediaItem>>(emptyList()) }
    var photos by remember { mutableStateOf<List<GalleryMediaItem>>(emptyList()) }
    var isLoadingMedia by remember { mutableStateOf(true) }

    LaunchedEffect(hasMediaAccess, mediaReloadToken) {
        if (!hasMediaAccess) {
            videos = emptyList()
            photos = emptyList()
            isLoadingMedia = false
            return@LaunchedEffect
        }
        isLoadingMedia = videos.isEmpty() && photos.isEmpty()
        coroutineScope {
            val videosDeferred = async { GalleryMediaRepository.queryVideos(context) }
            val photosDeferred = async { GalleryMediaRepository.queryPhotos(context) }
            videos = videosDeferred.await()
            photos = photosDeferred.await()
        }
        isLoadingMedia = false
    }

    var selectedItems by remember { mutableStateOf<List<GallerySelectionItem>>(emptyList()) }
    val selectionOrderMap by remember {
        derivedStateOf { GalleryLogic.selectionOrderMap(selectedItems) }
    }

    val toggleMediaItem: (GalleryMediaItem) -> Unit = remember(maxSelectable) {
        { item ->
            val candidate = GalleryLogic.fromMediaItem(item)
            val updated = GalleryLogic.toggleSelection(selectedItems, candidate, maxSelectable)
            if (updated.size == selectedItems.size && candidate.selectionKey !in selectionOrderMap) {
                onShowMessage("Maximum $maxSelectable clips can be selected")
            } else {
                selectedItems = updated
            }
        }
    }

    val toggleColorPreset: (GalleryColorPreset) -> Unit = remember(maxSelectable) {
        { preset ->
            val candidate = GalleryLogic.fromColorPreset(preset)
            val updated = GalleryLogic.toggleSelection(selectedItems, candidate, maxSelectable)
            if (updated.size == selectedItems.size && candidate.selectionKey !in selectionOrderMap) {
                onShowMessage("Maximum $maxSelectable clips can be selected")
            } else {
                selectedItems = updated
            }
        }
    }

    val removeSelectionByKey: (String) -> Unit = remember {
        { key ->
            selectedItems = GalleryLogic.removeSelection(selectedItems, key)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.surface0)
    ) {
        // 1. Top Navigation & Tab Bar (VIDEO | PHOTO | COLOR)
        GalleryTopTabBar(
            tabs = tabs,
            pagerState = pagerState,
            onBackClick = onBackClick,
            onTabClick = { index ->
                scope.launch {
                    pagerState.animateScrollToPage(
                        page = index,
                        animationSpec = tween(durationMillis = 220)
                    )
                }
            }
        )

        // Subtle Android 14+ partial access strip when viewing Videos/Photos
        if (isPartialAccess && pagerState.currentPage != GalleryTab.COLOR.ordinal) {
            GalleryPartialAccessBanner(
                onManageClick = {
                    permissionLauncher.launch(requiredPermissions.toTypedArray())
                }
            )
        }

        // 2. Main Swipable 4-Column Grid + Bottom Tray with Overlapping Circular Next Button
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                HorizontalPager(
                    state = pagerState,
                    beyondViewportPageCount = 1,
                    key = { tabs[it].name },
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .background(colors.surface1)
                ) { pageIndex ->
                    when (tabs[pageIndex]) {
                        GalleryTab.VIDEO -> {
                            GalleryMediaGridPage(
                                items = videos,
                                kind = GalleryMediaKind.VIDEO,
                                hasPermission = hasMediaAccess,
                                isLoading = isLoadingMedia,
                                gridState = videoGridState,
                                selectionOrderMap = selectionOrderMap,
                                onToggleItem = toggleMediaItem,
                                onRequestPermission = {
                                    permissionLauncher.launch(requiredPermissions.toTypedArray())
                                }
                            )
                        }

                        GalleryTab.PHOTO -> {
                            GalleryMediaGridPage(
                                items = photos,
                                kind = GalleryMediaKind.PHOTO,
                                hasPermission = hasMediaAccess,
                                isLoading = isLoadingMedia,
                                gridState = photoGridState,
                                selectionOrderMap = selectionOrderMap,
                                onToggleItem = toggleMediaItem,
                                onRequestPermission = {
                                    permissionLauncher.launch(requiredPermissions.toTypedArray())
                                }
                            )
                        }

                        GalleryTab.COLOR -> {
                            GalleryColorGridPage(
                                presets = GalleryLogic.COLOR_PRESETS,
                                gridState = colorGridState,
                                selectionOrderMap = selectionOrderMap,
                                onTogglePreset = toggleColorPreset
                            )
                        }
                    }
                }

                // Bottom selection tray matching screenshot proportions & FlowCut dark theme
                GalleryBottomSelectionTray(
                    selectedItems = selectedItems,
                    onRemoveItem = removeSelectionByKey,
                    onClearAll = { selectedItems = emptyList() }
                )
            }

            // Floating circular "->" confirm button straddling the grid / bottom tray edge
            val canProceed = selectedItems.isNotEmpty() && !isImporting
            val buttonScale by animateFloatAsState(
                targetValue = if (canProceed) 1f else 0.94f,
                animationSpec = tween(durationMillis = 160),
                label = "galleryConfirmScale"
            )

            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .navigationBarsPadding()
                    .padding(end = 16.dp, bottom = 108.dp)
                    .size(56.dp)
                    .graphicsLayer {
                        scaleX = buttonScale
                        scaleY = buttonScale
                    }
                    .then(
                        if (canProceed) {
                            Modifier.shadow(elevation = 8.dp, shape = CircleShape)
                        } else {
                            Modifier
                        }
                    )
                    .clip(CircleShape)
                    .background(
                        brush = if (canProceed) {
                            FlowCutAccentGradient
                        } else {
                            Brush.horizontalGradient(listOf(Color(0xFF44444D), Color(0xFF44444D)))
                        }
                    )
                    .clickable(enabled = canProceed) {
                        onConfirmSelection(selectedItems)
                    },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowForward,
                    contentDescription = "Continue",
                    tint = if (canProceed) Color.White else Color(0xFFA8A8B3),
                    modifier = Modifier.size(26.dp)
                )
            }
        }
    }
}

@Composable
private fun GalleryTopTabBar(
    tabs: List<GalleryTab>,
    pagerState: PagerState,
    onBackClick: () -> Unit,
    onTabClick: (Int) -> Unit
) {
    val colors = FlowCutTheme.colors
    val density = LocalDensity.current
    val indicatorWidthDp = 30.dp
    val indicatorWidthPx = with(density) { indicatorWidthDp.toPx() }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.surface0)
            .statusBarsPadding()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .width(44.dp)
                    .fillMaxHeight()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onBackClick
                    ),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = "Back",
                    tint = colors.textPrimary,
                    modifier = Modifier.size(22.dp)
                )
            }

            BoxWithConstraints(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
            ) {
                val tabCount = tabs.size
                val tabWidthPx = constraints.maxWidth.toFloat() / tabCount.coerceAtLeast(1)

                Row(modifier = Modifier.fillMaxSize()) {
                    tabs.forEachIndexed { index, tab ->
                        val isSelected by remember(pagerState, index) {
                            derivedStateOf { pagerState.currentPage == index }
                        }
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                    onClick = { onTabClick(index) }
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = tab.label,
                                color = if (isSelected) colors.textPrimary else colors.textSecondary,
                                fontSize = 14.sp,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                letterSpacing = 0.6.sp,
                                maxLines = 1
                            )
                        }
                    }
                }

                // Pure GPU-translated sliding underline indicator: zero recomposition per swipe frame
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(bottom = 5.dp)
                        .graphicsLayer {
                            val pagePosition = pagerState.currentPage + pagerState.currentPageOffsetFraction
                            val centerX = (pagePosition + 0.5f) * tabWidthPx
                            translationX = centerX - (indicatorWidthPx * 0.5f)
                        }
                        .width(indicatorWidthDp)
                        .height(3.dp)
                        .clip(RoundedCornerShape(50))
                        .background(FlowCutAccentGradient)
                )
            }

            // Symmetric right spacer so the middle tab (PHOTO) sits dead-center
            Spacer(modifier = Modifier.width(44.dp))
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(0.5.dp)
                .background(colors.border)
        )
    }
}

@Composable
private fun GalleryPartialAccessBanner(onManageClick: () -> Unit) {
    val colors = FlowCutTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.surface1)
            .padding(horizontal = 14.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = "Showing selected media",
            color = colors.textSecondary,
            fontSize = 12.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = "Manage",
            color = colors.accent,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier
                .clip(FlowCutShapes.Control)
                .clickable(onClick = onManageClick)
                .padding(horizontal = 8.dp, vertical = 3.dp)
        )
    }
}

@Composable
private fun GalleryMediaGridPage(
    items: List<GalleryMediaItem>,
    kind: GalleryMediaKind,
    hasPermission: Boolean,
    isLoading: Boolean,
    gridState: LazyGridState,
    selectionOrderMap: Map<String, Int>,
    onToggleItem: (GalleryMediaItem) -> Unit,
    onRequestPermission: () -> Unit
) {
    val colors = FlowCutTheme.colors

    if (!hasPermission) {
        GalleryEmptyOrPermissionState(
            isPermissionMissing = true,
            kind = kind,
            onRequestPermission = onRequestPermission
        )
        return
    }

    if (isLoading) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(
                color = colors.accent,
                strokeWidth = 2.5.dp,
                modifier = Modifier.size(32.dp)
            )
        }
        return
    }

    if (items.isEmpty()) {
        GalleryEmptyOrPermissionState(
            isPermissionMissing = false,
            kind = kind,
            onRequestPermission = onRequestPermission
        )
        return
    }

    LazyVerticalGrid(
        columns = GridCells.Fixed(4),
        state = gridState,
        modifier = Modifier.fillMaxSize(),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
        contentPadding = PaddingValues(bottom = 44.dp)
    ) {
        items(
            items = items,
            key = { it.id },
            contentType = { it.kind }
        ) { item ->
            GalleryMediaTile(
                item = item,
                selectionOrder = selectionOrderMap[item.selectionKey],
                onClick = { onToggleItem(item) }
            )
        }
    }
}

@Composable
private fun GalleryMediaTile(
    item: GalleryMediaItem,
    selectionOrder: Int?,
    onClick: () -> Unit
) {
    val colors = FlowCutTheme.colors
    val context = LocalContext.current
    val isSelected = selectionOrder != null

    // Synchronous O(1) memory hit avoids any blank-frame flash when scrolling back
    var thumbnail by remember(item.cacheKey) {
        mutableStateOf(GalleryThumbnailCache.getCached(item.cacheKey))
    }

    LaunchedEffect(item.cacheKey) {
        if (thumbnail == null) {
            val loaded = GalleryThumbnailCache.loadThumbnail(
                context = context,
                cacheKey = item.cacheKey,
                uriString = item.uriString,
                kind = item.kind,
                sizePx = 0
            )
            if (loaded != null) {
                thumbnail = loaded
            }
        }
    }

    val durationLabel = remember(item.durationMs, item.kind) {
        if (item.kind == GalleryMediaKind.VIDEO) {
            GalleryLogic.formatVideoDuration(item.durationMs)
        } else {
            null
        }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            .background(colors.surface2)
            .clickable(onClick = onClick)
    ) {
        val bmp: ImageBitmap? = thumbnail
        if (bmp != null) {
            Image(
                bitmap = bmp,
                contentDescription = item.displayName,
                contentScale = ContentScale.Crop,
                filterQuality = FilterQuality.Low,
                modifier = Modifier.fillMaxSize()
            )
        }

        // Bottom gradient scrim & duration label for videos (matches reference screenshot)
        if (durationLabel != null) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(28.dp)
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(Color.Transparent, Color.Black.copy(alpha = 0.62f))
                        )
                    )
            )
            Text(
                text = durationLabel,
                color = Color.White,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(start = 5.dp, bottom = 3.dp)
            )
        }

        if (isSelected) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(colors.accent.copy(alpha = 0.16f))
                    .border(width = 2.dp, color = colors.accent)
            )
            SelectionOrderBadge(
                order = selectionOrder,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(5.dp)
            )
        }
    }
}

@Composable
private fun GalleryColorGridPage(
    presets: List<GalleryColorPreset>,
    gridState: LazyGridState,
    selectionOrderMap: Map<String, Int>,
    onTogglePreset: (GalleryColorPreset) -> Unit
) {
    LazyVerticalGrid(
        columns = GridCells.Fixed(4),
        state = gridState,
        modifier = Modifier.fillMaxSize(),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
        contentPadding = PaddingValues(bottom = 44.dp)
    ) {
        items(
            items = presets,
            key = { it.id },
            contentType = { GalleryMediaKind.COLOR }
        ) { preset ->
            GalleryColorTile(
                preset = preset,
                selectionOrder = selectionOrderMap[preset.selectionKey],
                onClick = { onTogglePreset(preset) }
            )
        }
    }
}

@Composable
private fun GalleryColorTile(
    preset: GalleryColorPreset,
    selectionOrder: Int?,
    onClick: () -> Unit
) {
    val colors = FlowCutTheme.colors
    val isSelected = selectionOrder != null
    val primaryColor = remember(preset.primaryArgb) { Color(preset.primaryArgb) }
    val secondaryColor = remember(preset.secondaryArgb) { preset.secondaryArgb?.let { Color(it) } }
    val isLightSwatch = remember(preset.primaryArgb, preset.secondaryArgb) {
        if (secondaryColor != null) {
            (primaryColor.luminance() + secondaryColor.luminance()) * 0.5f > 0.58f
        } else {
            primaryColor.luminance() > 0.58f
        }
    }

    val backgroundModifier = remember(primaryColor, secondaryColor) {
        if (secondaryColor != null) {
            Modifier.background(Brush.linearGradient(colors = listOf(primaryColor, secondaryColor)))
        } else {
            Modifier.background(primaryColor)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            .then(backgroundModifier)
            .border(
                width = if (isSelected) 2.dp else 0.5.dp,
                color = if (isSelected) colors.accent else Color.White.copy(alpha = 0.08f)
            )
            .clickable(onClick = onClick)
    ) {
        Text(
            text = preset.name,
            color = if (isLightSwatch) Color(0xFF141416) else Color(0xFFF7F7FA),
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(horizontal = 6.dp, vertical = 5.dp)
        )

        if (isSelected) {
            SelectionOrderBadge(
                order = selectionOrder,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(5.dp)
            )
        }
    }
}

@Composable
private fun SelectionOrderBadge(
    order: Int,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .size(22.dp)
            .clip(CircleShape)
            .background(FlowCutAccentGradient)
            .border(width = 1.dp, color = Color.White.copy(alpha = 0.85f), shape = CircleShape),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = order.toString(),
            color = Color.White,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1
        )
    }
}

@Composable
private fun GalleryBottomSelectionTray(
    selectedItems: List<GallerySelectionItem>,
    onRemoveItem: (String) -> Unit,
    onClearAll: () -> Unit
) {
    val colors = FlowCutTheme.colors

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.surface0)
            .navigationBarsPadding()
            .height(136.dp)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(0.5.dp)
                .background(colors.border)
        )

        if (selectedItems.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 24.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "You can select video(s) / photo(s) / color(s)",
                    color = colors.textSecondary,
                    fontSize = 14.sp,
                    textAlign = TextAlign.Center,
                    maxLines = 2
                )
            }
        } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 14.dp, end = 86.dp, top = 12.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "Selected (${selectedItems.size})",
                    color = colors.textPrimary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1
                )
                Text(
                    text = "Clear",
                    color = colors.textSecondary,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier
                        .clip(FlowCutShapes.Control)
                        .clickable(onClick = onClearAll)
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                )
            }

            LazyRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentPadding = PaddingValues(start = 14.dp, end = 14.dp, bottom = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                items(
                    items = selectedItems,
                    key = { it.selectionKey }
                ) { item ->
                    SelectedTrayThumb(
                        item = item,
                        onRemove = { onRemoveItem(item.selectionKey) }
                    )
                }
            }
        }
    }
}

@Composable
private fun SelectedTrayThumb(
    item: GallerySelectionItem,
    onRemove: () -> Unit
) {
    val colors = FlowCutTheme.colors
    val context = LocalContext.current
    val cacheKey = item.cacheKey
    var thumb by remember(cacheKey) {
        mutableStateOf(if (cacheKey != null) GalleryThumbnailCache.getCached(cacheKey) else null)
    }

    LaunchedEffect(cacheKey) {
        if (cacheKey != null && thumb == null && item.uriString != null) {
            thumb = GalleryThumbnailCache.loadThumbnail(
                context = context,
                cacheKey = cacheKey,
                uriString = item.uriString,
                kind = item.kind,
                sizePx = 160
            )
        }
    }

    Box(
        modifier = Modifier
            .size(64.dp)
            .clip(FlowCutShapes.Control)
            .background(colors.surface2)
            .border(width = 1.dp, color = colors.border, shape = FlowCutShapes.Control)
    ) {
        when (item.kind) {
            GalleryMediaKind.COLOR -> {
                val preset = item.colorPreset
                if (preset != null) {
                    val primary = Color(preset.primaryArgb)
                    val secondary = preset.secondaryArgb?.let { Color(it) }
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .then(
                                if (secondary != null) {
                                    Modifier.background(Brush.linearGradient(listOf(primary, secondary)))
                                } else {
                                    Modifier.background(primary)
                                }
                            )
                    )
                }
            }

            GalleryMediaKind.VIDEO, GalleryMediaKind.PHOTO -> {
                val bmp = thumb
                if (bmp != null) {
                    Image(
                        bitmap = bmp,
                        contentDescription = item.displayName,
                        contentScale = ContentScale.Crop,
                        filterQuality = FilterQuality.Low,
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }
        }

        if (item.kind == GalleryMediaKind.VIDEO) {
            val label = remember(item.durationMs) { GalleryLogic.formatVideoDuration(item.durationMs) }
            Text(
                text = label,
                color = Color.White,
                fontSize = 10.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .background(Color.Black.copy(alpha = 0.58f), RoundedCornerShape(topEnd = 4.dp))
                    .padding(horizontal = 4.dp, vertical = 1.dp)
            )
        }

        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(3.dp)
                .size(18.dp)
                .clip(CircleShape)
                .background(Color.Black.copy(alpha = 0.72f))
                .clickable(onClick = onRemove),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Rounded.Close,
                contentDescription = "Remove",
                tint = Color.White,
                modifier = Modifier.size(12.dp)
            )
        }
    }
}

@Composable
private fun GalleryEmptyOrPermissionState(
    isPermissionMissing: Boolean,
    kind: GalleryMediaKind,
    onRequestPermission: () -> Unit
) {
    val colors = FlowCutTheme.colors
    val icon = if (kind == GalleryMediaKind.VIDEO) Icons.Rounded.Videocam else Icons.Rounded.PhotoLibrary
    val title = when {
        isPermissionMissing -> "Allow Media Access"
        kind == GalleryMediaKind.VIDEO -> "No videos found"
        else -> "No photos found"
    }
    val subtitle = when {
        isPermissionMissing -> "Grant gallery access to browse your videos and photos."
        kind == GalleryMediaKind.VIDEO -> "Videos on your device will appear here."
        else -> "Photos on your device will appear here."
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 32.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = colors.textMuted,
                modifier = Modifier.size(38.dp)
            )
            Text(
                text = title,
                color = colors.textPrimary,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center
            )
            Text(
                text = subtitle,
                color = colors.textSecondary,
                fontSize = 13.sp,
                textAlign = TextAlign.Center
            )
            if (isPermissionMissing) {
                Spacer(modifier = Modifier.height(6.dp))
                FlowCutGradientButton(
                    onClick = onRequestPermission,
                    contentPadding = PaddingValues(horizontal = 22.dp, vertical = 10.dp)
                ) {
                    Text(
                        text = "Allow Access",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }
    }
}

private fun readGrantedPermissions(context: Context, permissions: List<String>): Set<String> {
    val granted = HashSet<String>(permissions.size)
    for (perm in permissions) {
        if (ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED) {
            granted.add(perm)
        }
    }
    return granted
}
