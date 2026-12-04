package com.shahaabapps.filestorm.ui.browser

import com.shahaabapps.filestorm.ui.audio.MiniPlayerBar
import android.os.Build
import android.os.FileObserver
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.AutoAwesomeMosaic
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.DateRange
import androidx.compose.material.icons.rounded.DoneAll
import androidx.compose.material.icons.rounded.DriveFileRenameOutline
import androidx.compose.material.icons.rounded.RemoveDone
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.FilterAlt
import androidx.compose.material.icons.rounded.FolderOff
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.MoveToInbox
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.SwapVert
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.shahaabapps.filestorm.data.BrowserTabs
import com.shahaabapps.filestorm.data.Favorites
import com.shahaabapps.filestorm.data.FileRepository
import com.shahaabapps.filestorm.data.FsEntry
import com.shahaabapps.filestorm.data.Prefs
import com.shahaabapps.filestorm.data.SortField
import com.shahaabapps.filestorm.data.ViewMode
import com.shahaabapps.filestorm.transfer.TransferManager
import com.shahaabapps.filestorm.transfer.TransferOp
import com.shahaabapps.filestorm.transfer.TransferService
import com.shahaabapps.filestorm.ui.components.FsInfoDialog
import com.shahaabapps.filestorm.ui.components.SearchField
import com.shahaabapps.filestorm.ui.components.pressScale
import com.shahaabapps.filestorm.ui.theme.fsColors
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.io.File

/** Everything that changes which files a folder holds, or how big they are. */
private const val WATCH_MASK = FileObserver.CREATE or FileObserver.DELETE or
    FileObserver.MOVED_FROM or FileObserver.MOVED_TO or FileObserver.CLOSE_WRITE

/**
 * A watcher for one folder, or null if the folder cannot be watched — an
 * unreadable path or a filesystem without inotify is a reason to fall back to
 * refresh-on-resume, not to crash.
 */
private fun folderWatcher(path: String, onChange: (Int) -> Unit): FileObserver? = runCatching {
    if (Build.VERSION.SDK_INT >= 29) {
        object : FileObserver(File(path), WATCH_MASK) {
            override fun onEvent(event: Int, affected: String?) = onChange(event)
        }
    } else {
        @Suppress("DEPRECATION")
        object : FileObserver(path, WATCH_MASK) {
            override fun onEvent(event: Int, affected: String?) = onChange(event)
        }
    }
}.getOrNull()

class BrowserViewModel(val path: String) : ViewModel() {
    // Walking into a folder builds a fresh ViewModel, so start from whatever is
    // already in memory. Without this a folder of 30,000 files shows a spinner
    // and rebuilds its sort order every single time you step back into it.
    val entries = MutableStateFlow(FileRepository.peek(path) ?: emptyList())
    val loading = MutableStateFlow(entries.value.isEmpty())

    /** Guards against re-listing a huge folder every time the screen re-enters. */
    private var loadedWithHidden: Boolean? = null

    /**
     * Nothing used to tell the browser that a folder had changed, so a finished
     * download, or a file another app deleted, stayed invisible until you left
     * the folder and came back.
     *
     * Events arrive one per file, so copying a thousand files in would mean a
     * thousand re-listings. Each event restarts a short quiet period instead and
     * only the last one actually re-reads.
     */
    @Volatile
    private var pendingRefresh: Job? = null

    /** Set when something in the batch needs the caches bypassed. */
    @Volatile
    private var pendingForce = false
    private val watcher = folderWatcher(path) { event -> onFolderChanged(event) }

    init {
        refresh()
        runCatching { watcher?.startWatching() }
    }

    private fun onFolderChanged(event: Int) {
        // Adding, removing or renaming moves the folder's own timestamp, which is
        // exactly what the caches key on, so an ordinary refresh sees it. Writing
        // into a file that already exists does not move it — only that case has to
        // pay for a full re-walk, which on a folder of tens of thousands is the
        // difference between free and noticeable.
        if (event and FileObserver.CLOSE_WRITE != 0) pendingForce = true
        pendingRefresh?.cancel()
        pendingRefresh = viewModelScope.launch {
            delay(300)
            val force = pendingForce
            pendingForce = false
            refresh(force = force)
        }
    }

    override fun onCleared() {
        runCatching { watcher?.stopWatching() }
        super.onCleared()
    }

    fun refresh(force: Boolean = false) {
        if (force) FileRepository.invalidate(path)
        viewModelScope.launch {
            loading.value = entries.value.isEmpty()
            val fresh = FileRepository.list(path, force = force)
            // Replacing an identical list would restart every thumbnail request
            // and drop the scroll position for no reason.
            if (fresh !== entries.value) entries.value = fresh
            loadedWithHidden = Prefs.showHidden
            loading.value = false
        }
    }

    /** Only re-reads when the hidden-files setting actually changed. */
    fun refreshIfSettingsChanged() {
        if (loadedWithHidden != Prefs.showHidden) refresh()
    }

    fun resort() {
        // An order used before is already built; anything else goes through
        // list(), which re-sorts off the main thread and keeps the result.
        FileRepository.peek(path)?.let { entries.value = it; return }
        viewModelScope.launch { entries.value = FileRepository.list(path) }
    }
}

/** Dropdown listing sort fields; tapping the active field flips direction. */
@Composable
fun SortMenu(expanded: Boolean, onDismiss: () -> Unit, onChanged: () -> Unit) {
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        modifier = Modifier.background(fsColors.cardSecondary),
    ) {
        SortField.entries.forEach { field ->
            val active = Prefs.sortField == field
            DropdownMenuItem(
                text = { Text(field.label, color = if (active) fsColors.accent else fsColors.label) },
                trailingIcon = {
                    if (active) {
                        Icon(
                            if (Prefs.sortAscending) Icons.Rounded.ArrowUpward else Icons.Rounded.ArrowDownward,
                            null, tint = fsColors.accent, modifier = Modifier.size(16.dp),
                        )
                    }
                },
                onClick = {
                    if (active) Prefs.updateSort(field, !Prefs.sortAscending)
                    else Prefs.updateSort(field, field.defaultAscending)
                    onChanged()
                },
            )
        }
    }
}

/** Dropdown for switching between list/detailed/grid/gallery. */
@Composable
fun ViewModeMenu(
    expanded: Boolean,
    current: ViewMode,
    grouped: Boolean,
    onDismiss: () -> Unit,
    onSelect: (ViewMode) -> Unit,
    onGroupedChange: (Boolean) -> Unit,
) {
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        modifier = Modifier.background(fsColors.cardSecondary),
    ) {
        ViewMode.entries.filter {
            // Timeline is driven by the group-by-month switch below, and Reel
            // only appears when it has been turned on in Settings.
            it != ViewMode.TIMELINE && (it != ViewMode.REEL || Prefs.reelEnabled)
        }.forEach { mode ->
            val active = current == mode
            DropdownMenuItem(
                text = { Text(mode.label, color = if (active) fsColors.accent else fsColors.label) },
                trailingIcon = {
                    if (active) {
                        Icon(
                            Icons.Rounded.CheckCircle, null,
                            tint = fsColors.accent, modifier = Modifier.size(16.dp),
                        )
                    }
                },
                onClick = {
                    onSelect(mode)
                    onDismiss()
                },
            )
        }
        androidx.compose.material3.HorizontalDivider(color = fsColors.separator)
        DropdownMenuItem(
            text = {
                Text(
                    "Group by month",
                    color = if (grouped) fsColors.accent else fsColors.label,
                )
            },
            leadingIcon = {
                Icon(
                    Icons.Rounded.CalendarMonth, null,
                    tint = if (grouped) fsColors.accent else fsColors.secondaryLabel,
                )
            },
            trailingIcon = {
                if (grouped) {
                    Icon(
                        Icons.Rounded.CheckCircle, null,
                        tint = fsColors.accent, modifier = Modifier.size(16.dp),
                    )
                }
            },
            onClick = {
                onGroupedChange(!grouped)
                onDismiss()
            },
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun BrowserScreen(
    onExit: () -> Unit,
    onOpenTransfer: () -> Unit,
    onArrange: (String, com.shahaabapps.filestorm.data.arrange.ArrangeMode) -> Unit,
    onOpenViewer: (List<String>, Int) -> Unit,
) {
    val tabs = BrowserTabs.tabs
    if (tabs.isEmpty()) {
        // Should not happen (home always opens a path first), but never crash.
        LaunchedEffect(Unit) { BrowserTabs.open(FileRepository.rootPath) }
        return
    }
    val path = BrowserTabs.active.current

    val vm: BrowserViewModel = viewModel(key = path) { BrowserViewModel(path) }
    val entries by vm.entries.collectAsState()
    val loading by vm.loading.collectAsState()
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current

    val viewMode = com.shahaabapps.filestorm.data.FolderViews.viewFor(path)
    var dateFilter by remember(path) { mutableStateOf<ClosedRange<Long>?>(null) }
    var dateFilterLabel by remember(path) { mutableStateOf("") }
    var showFilterSheet by remember { mutableStateOf(false) }
    var query by remember(path) { mutableStateOf("") }
    var selectionMode by remember(path) { mutableStateOf(false) }
    var selected by remember(path) { mutableStateOf(setOf<String>()) }
    /** Selection as it stood when the current sweep began. */
    var sweepBaseline by remember(path) { mutableStateOf(setOf<String>()) }
    var menuOpen by remember { mutableStateOf(false) }
    var pinchAccumulator by remember { mutableStateOf(1f) }
    var collapsedMonths by remember { mutableStateOf(setOf<String>()) }
    var monthSorts by remember {
        mutableStateOf(mapOf<String, Pair<com.shahaabapps.filestorm.data.SortField, Boolean>>())
    }
    var sortMenuOpen by remember { mutableStateOf(false) }
    var viewMenuOpen by remember { mutableStateOf(false) }
    var showDateSheet by remember { mutableStateOf(false) }
    var showPicker by remember { mutableStateOf<TransferOp?>(null) }
    var busyNotice by remember { mutableStateOf<String?>(null) }
    var showNewFolder by remember { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<FsEntry?>(null) }
    var infoTarget by remember { mutableStateOf<FsEntry?>(null) }
    var styleTarget by remember { mutableStateOf<FsEntry?>(null) }
    var contextTarget by remember { mutableStateOf<FsEntry?>(null) }
    var metaTarget by remember { mutableStateOf<FsEntry?>(null) }
    var batchMetaOpen by remember { mutableStateOf(false) }
    var folderMetaRoot by remember { mutableStateOf<String?>(null) }
    var compressTargets by remember { mutableStateOf<List<FsEntry>>(emptyList()) }
    var extractTarget by remember { mutableStateOf<FsEntry?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }

    LaunchedEffect(Prefs.showHidden) { vm.refreshIfSettingsChanged() }

    // The folder watcher covers changes while the screen is up, but a watch can
    // be dropped — an unwatchable path, or the system reclaiming the handle — so
    // coming back to the app re-reads as well. This is cheap when nothing moved:
    // the listing is keyed on the folder's timestamp and returns from cache.
    androidx.lifecycle.compose.LifecycleResumeEffect(Unit) {
        vm.refresh()
        onPauseOrDispose { }
    }

    fun goBack() {
        if (!BrowserTabs.pop()) onExit()
    }
    BackHandler { goBack() }

    val visibleEntries = remember(entries, query, dateFilter) {
        var list = entries
        if (query.isNotBlank()) {
            list = list.filter { it.name.contains(query.trim(), ignoreCase = true) }
        }
        dateFilter?.let { range ->
            list = list.filter { it.lastModified in range }
        }
        list
    }
    // Resolving the selection by scanning every entry cost the whole folder on
    // each change — 37,000 comparisons to add one file, and once per frame while
    // a sweep is running, which starved the gesture it was meant to support.
    // Indexing once per listing makes the cost the size of the selection instead.
    val entryByPath = remember(entries) { entries.associateBy { it.path } }
    val selectedEntries = remember(entryByPath, selected) {
        selected.mapNotNull { entryByPath[it] }
    }

    fun exitSelection() {
        selectionMode = false
        selected = emptySet()
    }

    fun openEntryFolder(entry: FsEntry) {
        openFolderForBrowsing(context, entry.path, entry.name) { BrowserTabs.push(entry.path) }
    }

    var modeBeforeReel by remember { mutableStateOf(ViewMode.GALLERY) }

    // The reel keeps the toolbar until you ask for the whole screen with its
    // own button. Selecting files always needs the chrome, so that wins.
    val immersive = viewMode == ViewMode.REEL && !selectionMode && ReelFullscreen.on
    androidx.activity.compose.BackHandler(enabled = immersive) {
        ReelFullscreen.on = false
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(if (immersive) Color.Black else fsColors.groupedBackground)
            .then(if (immersive) Modifier else Modifier.statusBarsPadding()),
    ) {
        // ── Tab bar ─────────────────────────────────────────────────────
        var renameTabIndex by remember { mutableStateOf(-1) }
        if (!immersive) {
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            tabs.forEachIndexed { index, tab ->
                val isActive = index == BrowserTabs.activeIndex
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .clip(RoundedCornerShape(14.dp))
                        .background(
                            if (isActive) androidx.compose.ui.graphics.Brush.horizontalGradient(
                                listOf(fsColors.accent, fsColors.accent.copy(alpha = 0.82f))
                            ) else androidx.compose.ui.graphics.SolidColor(fsColors.card)
                        )
                        .combinedClickable(
                            onClick = { BrowserTabs.select(index) },
                            onLongClick = { renameTabIndex = index },
                        )
                        .padding(start = 12.dp, end = if (isActive && tabs.size > 1) 4.dp else 12.dp)
                        .padding(vertical = 5.dp),
                ) {
                    Column {
                        Text(
                            BrowserTabs.labelOf(index),
                            style = MaterialTheme.typography.labelMedium,
                            color = if (isActive) androidx.compose.ui.graphics.Color.White else fsColors.label,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.widthIn(max = 130.dp),
                        )
                        Text(
                            File(tab.current).name.ifEmpty { "Storage" },
                            style = MaterialTheme.typography.labelSmall,
                            color = if (isActive)
                                androidx.compose.ui.graphics.Color.White.copy(alpha = 0.75f)
                            else fsColors.secondaryLabel,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.widthIn(max = 130.dp),
                        )
                    }
                    if (isActive && tabs.size > 1) {
                        Spacer(Modifier.width(2.dp))
                        Icon(
                            Icons.Rounded.Close, "Close tab",
                            tint = androidx.compose.ui.graphics.Color.White.copy(alpha = 0.85f),
                            modifier = Modifier
                                .pressScale { BrowserTabs.close(index) }
                                .padding(5.dp)
                                .size(14.dp),
                        )
                    }
                }
            }
            Box(
                Modifier
                    .clip(CircleShape)
                    .background(fsColors.accent.copy(alpha = 0.14f))
                    .pressScale { BrowserTabs.newTab(FileRepository.rootPath) }
                    .padding(8.dp),
            ) {
                Icon(Icons.Rounded.Add, "New tab", tint = fsColors.accent, modifier = Modifier.size(16.dp))
            }
        }
        if (renameTabIndex >= 0) {
            val idx = renameTabIndex
            NameDialog(
                title = "Rename Tab",
                initial = BrowserTabs.labelOf(idx),
                confirmLabel = "Rename",
                onDismiss = { renameTabIndex = -1 },
                onConfirm = { name ->
                    renameTabIndex = -1
                    BrowserTabs.rename(idx, name)
                },
            )
        }

        // ── Navigation bar ──────────────────────────────────────────────
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (selectionMode) {
                Text(
                    "Cancel",
                    color = fsColors.accent,
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier
                        .pressScale { exitSelection() }
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                )
                Text(
                    "${selected.size} selected",
                    style = MaterialTheme.typography.titleMedium,
                    color = fsColors.label,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    modifier = Modifier.weight(1f),
                )
                val allSelected = selected.size == visibleEntries.size && visibleEntries.isNotEmpty()
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .clip(RoundedCornerShape(18.dp))
                        .background(if (allSelected) fsColors.accent else fsColors.accent.copy(alpha = 0.14f))
                        .pressScale {
                            selected = if (allSelected) emptySet()
                            else visibleEntries.map { it.path }.toSet()
                        }
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                ) {
                    Icon(
                        if (allSelected) Icons.Rounded.RemoveDone else Icons.Rounded.DoneAll,
                        null,
                        tint = if (allSelected) Color.White else fsColors.accent,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        if (allSelected) "Deselect" else "All",
                        color = if (allSelected) Color.White else fsColors.accent,
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            } else {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .pressScale { goBack() }
                        .padding(horizontal = 6.dp, vertical = 6.dp),
                ) {
                    Icon(
                        Icons.AutoMirrored.Rounded.KeyboardArrowLeft, null,
                        tint = fsColors.accent, modifier = Modifier.size(18.dp),
                    )
                    Text("Back", color = fsColors.accent, style = MaterialTheme.typography.bodyLarge)
                }
                Spacer(Modifier.weight(1f))
                Box {
                    Icon(
                        Icons.Rounded.GridView, "View",
                        tint = fsColors.accent,
                        modifier = Modifier
                            .pressScale { viewMenuOpen = true }
                            .padding(8.dp)
                            .size(21.dp),
                    )
                    ViewModeMenu(
                        expanded = viewMenuOpen,
                        current = viewMode,
                        grouped = com.shahaabapps.filestorm.data.FolderViews.groupedFor(path),
                        onDismiss = { viewMenuOpen = false },
                        onSelect = {
                            // Remember where to come back to when the reel exits.
                            if (it == ViewMode.REEL && viewMode != ViewMode.REEL) {
                                modeBeforeReel = viewMode
                            }
                            com.shahaabapps.filestorm.data.FolderViews.setView(path, it)
                        },
                        onGroupedChange = {
                            com.shahaabapps.filestorm.data.FolderViews.setGrouped(path, it)
                        },
                    )
                }
                Box {
                    Icon(
                        Icons.Rounded.SwapVert, "Sort",
                        tint = fsColors.accent,
                        modifier = Modifier
                            .pressScale { sortMenuOpen = true }
                            .padding(8.dp)
                            .size(22.dp),
                    )
                    SortMenu(
                        expanded = sortMenuOpen,
                        onDismiss = { sortMenuOpen = false },
                        onChanged = { vm.resort() },
                    )
                }
                Box {
                    Icon(
                        Icons.Rounded.MoreHoriz, "More",
                        tint = fsColors.accent,
                        modifier = Modifier
                            .pressScale { menuOpen = true }
                            .padding(8.dp)
                            .size(24.dp),
                    )
                    DropdownMenu(
                        expanded = menuOpen,
                        onDismissRequest = { menuOpen = false },
                        modifier = Modifier.background(fsColors.cardSecondary),
                    ) {
                        DropdownMenuItem(
                            text = { Text("Select", color = fsColors.label) },
                            leadingIcon = { Icon(Icons.Rounded.CheckCircle, null, tint = fsColors.accent) },
                            onClick = {
                                selectionMode = true
                                menuOpen = false
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Select all", color = fsColors.label) },
                            leadingIcon = { Icon(Icons.Rounded.DoneAll, null, tint = fsColors.accent) },
                            onClick = {
                                menuOpen = false
                                selectionMode = true
                                selected = visibleEntries.map { it.path }.toSet()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Auto arrange into months…", color = fsColors.label) },
                            leadingIcon = { Icon(Icons.Rounded.AutoAwesomeMosaic, null, tint = fsColors.accent) },
                            onClick = {
                                menuOpen = false
                                onArrange(path, com.shahaabapps.filestorm.data.arrange.ArrangeMode.MONTHLY)
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Gather all files into this folder…", color = fsColors.label) },
                            leadingIcon = { Icon(Icons.Rounded.MoveToInbox, null, tint = fsColors.accent) },
                            onClick = {
                                menuOpen = false
                                onArrange(path, com.shahaabapps.filestorm.data.arrange.ArrangeMode.FLATTEN)
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Fix dates in this folder…", color = fsColors.label) },
                            leadingIcon = { Icon(Icons.Rounded.Schedule, null, tint = fsColors.accent) },
                            onClick = {
                                menuOpen = false
                                folderMetaRoot = path
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Filter by date…", color = fsColors.label) },
                            leadingIcon = { Icon(Icons.Rounded.FilterAlt, null, tint = fsColors.accent) },
                            onClick = {
                                menuOpen = false
                                showFilterSheet = true
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Select by date…", color = fsColors.label) },
                            leadingIcon = { Icon(Icons.Rounded.DateRange, null, tint = fsColors.accent) },
                            onClick = {
                                menuOpen = false
                                showDateSheet = true
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("New folder", color = fsColors.label) },
                            leadingIcon = { Icon(Icons.Rounded.CreateNewFolder, null, tint = fsColors.accent) },
                            onClick = {
                                menuOpen = false
                                showNewFolder = true
                            },
                        )
                        DropdownMenuItem(
                            text = {
                                Text(
                                    if (Prefs.showHidden) "Hide hidden files" else "Show hidden files",
                                    color = fsColors.label,
                                )
                            },
                            leadingIcon = {
                                Icon(
                                    if (Prefs.showHidden) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                    null, tint = fsColors.accent,
                                )
                            },
                            onClick = {
                                menuOpen = false
                                Prefs.updateShowHidden(!Prefs.showHidden)
                            },
                        )
                    }
                }
            }
        }

        // ── Title + search ──────────────────────────────────────────────
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 16.dp),
        ) {
            Text(
                if (path == FileRepository.rootPath) "Internal Storage" else File(path).name,
                style = MaterialTheme.typography.headlineLarge,
                color = fsColors.label,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (com.shahaabapps.filestorm.data.FolderLocks.isLocked(path)) {
                Spacer(Modifier.width(8.dp))
                Icon(
                    Icons.Rounded.Lock, "Locked folder",
                    tint = fsColors.orange, modifier = Modifier.size(18.dp),
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        SearchField(
            value = query,
            onValueChange = { query = it },
            placeholder = "Search this folder",
            modifier = Modifier.padding(horizontal = 16.dp),
        )
        if (dateFilter != null) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .clip(RoundedCornerShape(16.dp))
                        .background(fsColors.accent.copy(alpha = 0.15f))
                        .pressScale {
                            dateFilter = null
                            dateFilterLabel = ""
                        }
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Icon(
                        Icons.Rounded.FilterAlt, null,
                        tint = fsColors.accent, modifier = Modifier.size(15.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        dateFilterLabel,
                        color = fsColors.accent,
                        style = MaterialTheme.typography.labelMedium,
                    )
                    Spacer(Modifier.width(6.dp))
                    Icon(
                        Icons.Rounded.Close, "Clear filter",
                        tint = fsColors.accent, modifier = Modifier.size(14.dp),
                    )
                }
                Spacer(Modifier.weight(1f))
                Text(
                    "${visibleEntries.size} shown",
                    style = MaterialTheme.typography.labelSmall,
                    color = fsColors.secondaryLabel,
                )
            }
        }

        Spacer(Modifier.height(12.dp))
        } // end of chrome, hidden while a reel is playing

        // ── File list ───────────────────────────────────────────────────
        Box(Modifier.weight(1f)) {
            // Tabs are restored across launches and a folder can be encrypted
            // while a tab still points at it, so the listing itself has to
            // refuse rather than relying on the tap being routed.
            val isVaultHere = remember(path, entries) {
                com.shahaabapps.filestorm.data.vault.VaultFolder.isVault(File(path))
            }
            when {
                isVaultHere -> Column(
                    Modifier.fillMaxSize(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Icon(
                        Icons.Rounded.Lock, null,
                        tint = fsColors.accent, modifier = Modifier.size(46.dp),
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(
                        "This folder is encrypted",
                        style = MaterialTheme.typography.titleMedium,
                        color = fsColors.label,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Its contents are stored as sealed containers. Open the " +
                            "vault to see the real names.",
                        style = MaterialTheme.typography.bodySmall,
                        color = fsColors.secondaryLabel,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        modifier = Modifier.padding(horizontal = 40.dp),
                    )
                    Spacer(Modifier.height(18.dp))
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(14.dp))
                            .background(fsColors.accent)
                            .pressScale { onOpenVault?.invoke(path) }
                            .padding(horizontal = 26.dp, vertical = 12.dp),
                    ) {
                        Text(
                            "Open Vault",
                            style = MaterialTheme.typography.titleMedium,
                            color = Color.White,
                        )
                    }
                }
                loading -> com.shahaabapps.filestorm.ui.components.FsLoadingState(
                    title = "Opening folder",
                    detail = File(path).name.ifEmpty { "Internal storage" },
                )
                visibleEntries.isEmpty() -> Column(
                    Modifier.fillMaxSize(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Icon(
                        Icons.Rounded.FolderOff, null,
                        tint = fsColors.secondaryLabel.copy(alpha = 0.4f),
                        modifier = Modifier.size(52.dp),
                    )
                    Spacer(Modifier.height(10.dp))
                    Text(
                        if (query.isBlank()) "This folder is empty" else "No results for \"$query\"",
                        color = fsColors.secondaryLabel,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                else -> FileListView(
                    entries = visibleEntries,
                    scrollResetKey = listOf(query, dateFilter, Prefs.sortField, Prefs.sortAscending),
                    selectionMode = selectionMode,
                    selected = selected,
                    // The reel is edge to edge; every other view is inset.
                    contentPadding = if (immersive) PaddingValues(0.dp)
                    else PaddingValues(
                        start = 16.dp, end = 16.dp,
                        bottom = 120.dp + MiniPlayerBar.height,
                    ),
                    viewMode = viewMode,
                    onExitReel = {
                        com.shahaabapps.filestorm.data.FolderViews.setView(path, modeBeforeReel)
                    },
                    columns = com.shahaabapps.filestorm.data.FolderViews.columnsFor(path, viewMode),
                    grouped = com.shahaabapps.filestorm.data.FolderViews.groupedFor(path),
                    collapsedMonths = collapsedMonths,
                    onToggleMonth = { month ->
                        collapsedMonths = if (month in collapsedMonths) collapsedMonths - month
                        else collapsedMonths + month
                    },
                    monthSorts = monthSorts,
                    onMonthSort = { month, field, ascending ->
                        monthSorts = monthSorts + (month to (field to ascending))
                    },
                    onZoom = { zoom -> pinchAccumulator = applyPinch(path, viewMode, pinchAccumulator * zoom) },
                    onClick = { entry ->
                        if (selectionMode) {
                            selected = if (entry.path in selected) selected - entry.path
                            else selected + entry.path
                        } else if (entry.isDirectory) {
                            openEntryFolder(entry)
                        } else {
                            // Only fields the listing already holds — no disk access
                            // per entry. This used to stat every visible file before
                            // the tap could do anything at all, so in a folder of
                            // tens of thousands it froze the UI for seconds and the
                            // tap read as having been ignored.
                            val media = visibleEntries.filter {
                                !it.isDirectory &&
                                    (it.kind == com.shahaabapps.filestorm.data.FileKind.IMAGE ||
                                        it.kind == com.shahaabapps.filestorm.data.FileKind.VIDEO)
                            }
                            val index = media.indexOfFirst { it.path == entry.path }
                            com.shahaabapps.filestorm.data.Diagnostics.log(
                                "TAP",
                                "folder=${File(path).name} tapped=" +
                                    com.shahaabapps.filestorm.data.Diagnostics.describe(entry) +
                                    " media=${media.size} index=$index " +
                                    "action=" + (if (index >= 0) "VIEWER" else "EXTERNAL"),
                            )
                            if (index >= 0) onOpenViewer(media.map { it.path }, index)
                            else openFile(context, entry)
                        }
                    },
                    onLongClick = { entry ->
                        if (!selectionMode) {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            contextTarget = entry
                        }
                    },
                    onSweepStart = {
                        // What was already selected is kept, so several sweeps add up
                        // instead of each one throwing the last away.
                        sweepBaseline = selected
                        selectionMode = true
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    },
                    onSweepSelect = { swept -> selected = sweepBaseline + swept },
                )
            }

            // ── Selection action bar ────────────────────────────────────
            androidx.compose.animation.AnimatedVisibility(
                visible = selectionMode,
                enter = slideInVertically(initialOffsetY = { it }) + fadeIn(),
                exit = slideOutVertically(targetOffsetY = { it }) + fadeOut(),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    // Sit above the mini player rather than under it.
                    .padding(bottom = MiniPlayerBar.height),
            ) {
                Column {
                    if (selected.isNotEmpty()) {
                        val single = if (selected.size == 1) {
                            entries.firstOrNull { it.path == selected.first() }
                        } else null
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState())
                                .padding(horizontal = 16.dp, vertical = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
                        ) {
                            if (single != null) {
                                SelectionPill(Icons.Rounded.Info, "Info") { infoTarget = single }
                                SelectionPill(Icons.Rounded.DriveFileRenameOutline, "Rename") { renameTarget = single }
                                if (single.isDirectory) {
                                    SelectionPill(Icons.Rounded.Palette, "Style") { styleTarget = single }
                                    val fav = Favorites.isFavorite(single.path)
                                    SelectionPill(
                                        if (fav) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                                        if (fav) "Unfavorite" else "Favorite",
                                    ) { Favorites.toggle(single.path) }
                                } else {
                                    SelectionPill(Icons.Rounded.Schedule, "Edit date") { metaTarget = single }
                                }
                            } else if (selectedEntries.any { !it.isDirectory }) {
                                SelectionPill(Icons.Rounded.Schedule, "Fix dates") { batchMetaOpen = true }
                            }
                        }
                    }
                    SelectionActionBar(
                        selectedCount = selected.size,
                        onShare = { shareFiles(context, selectedEntries) },
                        shareEnabled = selectedEntries.any { !it.isDirectory },
                        onCompress = { compressTargets = selectedEntries },
                        onCopy = { showPicker = TransferOp.COPY },
                        onMove = { showPicker = TransferOp.MOVE },
                        onDelete = { confirmDelete = true },
                    )
                }
            }
        }
    }

    // ── Sheets & dialogs ────────────────────────────────────────────────
    if (showFilterSheet) {
        DateFilterSheet(
            entries = entries,
            onDismiss = { showFilterSheet = false },
            onPick = { range, label ->
                showFilterSheet = false
                dateFilter = range
                dateFilterLabel = label
            },
            onClear = {
                showFilterSheet = false
                dateFilter = null
                dateFilterLabel = ""
            },
        )
    }

    if (showDateSheet) {
        DateRangeSheet(
            onDismiss = { showDateSheet = false },
            onConfirm = { start, end ->
                showDateSheet = false
                selectionMode = true
                selected = visibleEntries
                    .filter { it.lastModified in start..end }
                    .map { it.path }
                    .toSet()
            },
        )
    }

    busyNotice?.let { text ->
        FsInfoDialog(
            title = "Nothing was transferred",
            message = text,
            onDismiss = { busyNotice = null },
        )
    }

    showPicker?.let { op ->
        FolderPickerSheet(
            title = if (op == TransferOp.MOVE) "Move ${selected.size} item(s) to" else "Copy ${selected.size} item(s) to",
            confirmLabel = if (op == TransferOp.MOVE) "Move Here" else "Copy Here",
            excludedPaths = selected,
            onDismiss = { showPicker = null },
            onConfirm = { dest ->
                showPicker = null
                // The engine is process-wide and outlives this screen, so another
                // transfer may already be running. Navigating regardless showed
                // that one's progress climbing and left the user believing these
                // files had been moved, when nothing had been touched.
                if (TransferManager.start(selectedEntries, dest, op)) {
                    TransferService.start(context)
                    exitSelection()
                    onOpenTransfer()
                } else {
                    busyNotice = "A transfer is already running. Wait for it to " +
                        "finish and try again — nothing has been copied or moved."
                }
            },
        )
    }

    if (showNewFolder) {
        NameDialog(
            title = "New Folder",
            initial = "",
            confirmLabel = "Create",
            onDismiss = { showNewFolder = false },
            onConfirm = { name ->
                showNewFolder = false
                FileRepository.createFolder(path, name)
                vm.refresh()
            },
        )
    }

    contextTarget?.let { target ->
        EntryContextSheet(
            entry = target,
            onDismiss = { contextTarget = null },
            onOpen = {
                if (target.isDirectory) openEntryFolder(target) else openFile(context, target)
            },
            onOpenInNewTab = if (target.isDirectory) {
                {
                    openFolderForBrowsing(context, target.path, target.name) {
                        BrowserTabs.newTab(target.path)
                    }
                }
            } else null,
            onArrange = if (target.isDirectory) ({
                onArrange(target.path, com.shahaabapps.filestorm.data.arrange.ArrangeMode.MONTHLY)
            }) else null,
            onFlatten = if (target.isDirectory) ({
                onArrange(target.path, com.shahaabapps.filestorm.data.arrange.ArrangeMode.FLATTEN)
            }) else null,
            onProperties = { infoTarget = target },
            onRename = { renameTarget = target },
            onEditDate = {
                if (target.isDirectory) folderMetaRoot = target.path else metaTarget = target
            },
            onStyle = if (target.isDirectory) ({ styleTarget = target }) else null,
            onCopy = {
                selected = setOf(target.path)
                showPicker = TransferOp.COPY
            },
            onMove = {
                selected = setOf(target.path)
                showPicker = TransferOp.MOVE
            },
            onDelete = {
                selected = setOf(target.path)
                confirmDelete = true
            },
            onSelect = {
                selectionMode = true
                selected = setOf(target.path)
            },
            onShare = if (!target.isDirectory) ({ shareFiles(context, listOf(target)) }) else null,
            onExtract = if (com.shahaabapps.filestorm.data.archive.ArchiveManager.isArchive(target.toFile())) {
                { extractTarget = target }
            } else null,
            onCompress = { compressTargets = listOf(target) },
            onEncrypt = if (target.isDirectory) {
                { com.shahaabapps.filestorm.ui.browser.onOpenVault?.invoke(target.path) }
            } else null,
            encryptLabel = if (
                com.shahaabapps.filestorm.data.vault.VaultFolder.isVault(target.toFile())
            ) "Open vault…" else "Encrypt folder…",
        )
    }

    infoTarget?.let { target ->
        InfoSheet(entry = target, onDismiss = { infoTarget = null })
    }

    metaTarget?.let { target ->
        com.shahaabapps.filestorm.ui.meta.MetadataSheet(
            entry = target,
            onDismiss = {
                metaTarget = null
                vm.refresh()
            },
        )
    }

    if (batchMetaOpen) {
        com.shahaabapps.filestorm.ui.meta.BatchDateSheet(
            entries = selectedEntries,
            onDismiss = {
                batchMetaOpen = false
                exitSelection()
                vm.refresh()
            },
        )
    }

    if (compressTargets.isNotEmpty()) {
        CompressSheet(
            entries = compressTargets,
            destinationFolder = path,
            onDismiss = { compressTargets = emptyList() },
            onFinished = {
                exitSelection()
                vm.refresh(force = true)
            },
        )
    }

    extractTarget?.let { archive ->
        ExtractSheet(
            archive = archive,
            onDismiss = { extractTarget = null },
            onFinished = { vm.refresh(force = true) },
        )
    }

    folderMetaRoot?.let { root ->
        com.shahaabapps.filestorm.ui.meta.BatchDateSheet(
            folderRoot = root,
            onDismiss = {
                folderMetaRoot = null
                vm.refresh()
            },
        )
    }

    styleTarget?.let { target ->
        FolderStyleSheet(entry = target, onDismiss = { styleTarget = null })
    }

    renameTarget?.let { target ->
        NameDialog(
            title = "Rename",
            initial = target.name,
            confirmLabel = "Rename",
            onDismiss = { renameTarget = null },
            onConfirm = { name ->
                renameTarget = null
                FileRepository.rename(target, name)
                exitSelection()
                vm.refresh()
            },
        )
    }

    if (confirmDelete) {
        ConfirmDeleteDialog(
            entries = selectedEntries,
            onDismiss = { confirmDelete = false },
            onConfirm = {
                confirmDelete = false
                val toDelete = selectedEntries
                exitSelection()
                vm.viewModelScope.launch {
                    com.shahaabapps.filestorm.data.TrashManager.moveToTrash(toDelete)
                    vm.refresh()
                }
            },
        )
    }

    // Re-read only when a transfer actually finishes while this folder is open,
    // never merely because the screen came back into composition.
    val transfer by TransferManager.state.collectAsState()
    var lastTransferState by remember { mutableStateOf(transfer.state) }
    LaunchedEffect(transfer.state) {
        if (transfer.state != lastTransferState) {
            val finished = !transfer.isActive
            lastTransferState = transfer.state
            if (finished) vm.refresh(force = true)
        }
    }
}

@Composable
private fun SelectionPill(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .clip(RoundedCornerShape(20.dp))
            .background(fsColors.card)
            .pressScale(onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
    ) {
        Icon(icon, null, tint = fsColors.accent, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(6.dp))
        Text(label, color = fsColors.accent, style = MaterialTheme.typography.labelLarge)
    }
}
