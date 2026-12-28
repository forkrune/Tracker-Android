package com.adsamcik.tracker.statistics.fragment

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.LoadState
import androidx.compose.ui.res.stringResource
import com.adsamcik.tracker.shared.preferences.tracking.TrackingParamsRepository
import com.adsamcik.tracker.statistics.presenter.StatsFrame
import com.adsamcik.tracker.statistics.presenter.StatsWindow
import com.adsamcik.tracker.statistics.R
import com.adsamcik.tracker.statistics.presenter.StatsPresenterViewModel
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import com.adsamcik.tracker.shared.preferences.tracking.TrackingParamsState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

@EntryPoint
@InstallIn(SingletonComponent::class)
private interface StatsRouteEntryPoint {
    fun trackingParamsRepository(): TrackingParamsRepository
}

/**
 * Entry point composable for Statistics tab. Uses Hilt for dependency injection.
 */
@Composable
fun StatsRoute(
    destinationVisible: Boolean,
    vm: StatsPresenterViewModel = hiltViewModel(),
    params: Flow<TrackingParamsState> = statisticsPreferences(),
    onTripClick: (Long) -> Unit = {},
    onTripViewOnMap: (Long, Long, Long) -> Unit = { _, _, _ -> },
    onNavigateToHistory: () -> Unit = {},
    onNavigateToTracker: () -> Unit = {},
    onNavigateToSummary: () -> Unit = {},
    onNavigateToWifiStats: () -> Unit = {},
    onNavigateToSignalReport: () -> Unit = {},
) {
    val context = LocalContext.current
    val app = context.applicationContext
    val frame = collectVisibleStats(destinationVisible, remember(vm, app) {
        { vm.windows.open(listenForClockChanges = app::listenForClockChanges) }
    })
    val pages = frame.pages
    val selected by vm.query.collectAsState()
    val activeDateFilter = selected.filter
    val pagingItems = key(pages, selected) {
        if (pages == null) null else remember(pages, selected) { vm.trips(pages, selected) }.collectAsLazyPagingItems()
    }
    val stepsSelection = remember(params) { params.stepsSelection() }
    val stepsSelected = key(pages) {
        if (pages == null) null else stepsSelection.collectAsStateWithLifecycle(initialValue = null).value
    }

    // Date range remains a dialog because it's a tool that filters this very
    // screen; Summary and Wi-Fi stats are destination content and are now
    // dedicated routes (see SummaryRoute / WifiStatsRoute).
    var showDateRangeDialog by remember { mutableStateOf(false) }

    val charts = frame.charts
    val selectedDateRange = activeDateFilter?.let { formatDateRange(it.startMs, it.endMs) }
    val selectedHeaderAction: StatsHeaderAction? = when {
        showDateRangeDialog || activeDateFilter != null -> StatsHeaderAction.Dates
        else -> null
    }

    val refreshState = if (pagingItems == null) {
        RefreshUiState.Empty
    } else {
        when (pagingItems.loadState.refresh) {
            is LoadState.Loading -> RefreshUiState.Loading
            is LoadState.Error -> RefreshUiState.Error
            is LoadState.NotLoading -> when {
                pagingItems.itemCount > 0 -> RefreshUiState.Content
                else -> RefreshUiState.Empty
            }
        }
    }
    val appendState = when (pagingItems?.loadState?.append) {
        null -> AppendUiState.NotLoading
        is LoadState.Loading -> AppendUiState.Loading
        is LoadState.Error -> AppendUiState.Error
        is LoadState.NotLoading -> AppendUiState.NotLoading
    }
    key(pages, selected) {
        StatsScreen(
            tripScroll = selected.scroll,
            refreshState = refreshState,
            appendState = appendState,
            sessions = pagingItems,
            onRetry = { pagingItems?.retry() },
            onShowSummary = onNavigateToSummary,
            onShowWeek = { showDateRangeDialog = true },
            onOpenWifi = onNavigateToWifiStats,
            onOpenSignalReport = onNavigateToSignalReport,
            onNavigateToHistory = onNavigateToHistory,
            selectedHeaderAction = selectedHeaderAction,
            weeklyBars = charts?.weeklyBars.orEmpty(),
            weeklyStepsSummary = frame.steps,
            stepsSelected = stepsSelected == true,
            stepsSelectionKnown = stepsSelected != null,
            structuralStatus = frame.status,
            incompleteWeek = frame.incompleteWeek,
            chartEnded = frame.chartEnded,
            onRetrySteps = if (frame.retrySteps) { vm.windows::retrySteps } else { null },
            onRetryCharts = if (pages == null) { vm.windows::retryAdmission } else { vm.windows::retryCharts },
            heatmapData = charts?.heatmapData.orEmpty(),
            onTripClick = onTripClick,
            onTripViewOnMap = onTripViewOnMap,
            onTripDelete = vm::deleteTrip,
            onExportGpx = { trip -> vm.exportTripGpx(context, trip) },
            activeDateFilterLabel = selectedDateRange?.let {
                stringResource(R.string.stats_filter_active_label, it)
            },
            onStartTracking = onNavigateToTracker,
        )
    }

    if (showDateRangeDialog) {
        com.adsamcik.tracker.statistics.ui.compose.StatsDateRangeDialog(
            initialStartMs = activeDateFilter?.startMs,
            initialEndMs = activeDateFilter?.endMs,
            onConfirm = { startMs, endMs ->
                vm.setDateRange(startMs = startMs, endMs = endMs)
                showDateRangeDialog = false
            },
            onClear = {
                vm.clearDateRange()
                showDateRangeDialog = false
            },
            onDismiss = { showDateRangeDialog = false },
        )
    }
}

@Composable
private fun statisticsPreferences(): Flow<TrackingParamsState> {
    val app = LocalContext.current.applicationContext
    return remember(app) {
        EntryPointAccessors.fromApplication(app, StatsRouteEntryPoint::class.java).trackingParamsRepository().data
    }
}

internal fun Flow<TrackingParamsState>.stepsSelection(): Flow<Boolean?> =
    map { state -> state.sourcePolicyRevision?.let { state.stepsEnabled } }.distinctUntilChanged()

/** STARTED in split screen remains visible. A new cell follows actual absence. */
@Composable
internal fun collectVisibleStats(visible: Boolean, open: () -> StatsWindow.Subscription): StatsFrame {
    if (!visible) return StatsFrame()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var subscription by remember(lifecycle, open) { mutableStateOf<StatsWindow.Subscription?>(null) }
    DisposableEffect(lifecycle, open) {
        fun release() {
            subscription?.close()
            subscription = null
        }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> if (subscription == null) subscription = open()
                Lifecycle.Event.ON_STOP, Lifecycle.Event.ON_DESTROY -> release()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            release()
        }
    }
    val current = subscription ?: return StatsFrame()
    return key(current) { current.qualify(current.values.collectAsState(initial = StatsFrame()).value) }
}

private fun Context.listenForClockChanges(refresh: () -> Unit): () -> Unit {
    val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = refresh()
    }
    val filter = IntentFilter().apply {
        addAction(Intent.ACTION_TIME_CHANGED)
        addAction(Intent.ACTION_TIMEZONE_CHANGED)
        addAction(Intent.ACTION_DATE_CHANGED)
    }
    ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    return { unregisterReceiver(receiver) }
}

private val statsDateFormatter: DateTimeFormatter = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)

private fun formatDateRange(startMs: Long, endMs: Long): String {
    val zoneId = ZoneId.systemDefault()
    val start = Instant.ofEpochMilli(startMs).atZone(zoneId).toLocalDate()
    val end = Instant.ofEpochMilli(endMs).atZone(zoneId).toLocalDate()
    return if (start == end) {
        statsDateFormatter.format(start)
    } else {
        "${statsDateFormatter.format(start)} – ${statsDateFormatter.format(end)}"
    }
}
