package com.adsamcik.tracker.statistics.ui.compose

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.test.performScrollToKey
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import com.adsamcik.tracker.shared.base.database.AppDatabase
import com.adsamcik.tracker.shared.base.database.data.SessionSegment
import com.adsamcik.tracker.shared.base.mapper.toModel
import com.adsamcik.tracker.statistics.presenter.TripScroll
import java.util.concurrent.atomic.AtomicBoolean
import androidx.paging.PagingData
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.map
import com.adsamcik.tracker.statistics.presenter.StatsRow
import kotlinx.coroutines.flow.map
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.adsamcik.tracker.shared.base.extension.formatReadable
import com.adsamcik.tracker.shared.model.SegmentSource
import com.adsamcik.tracker.shared.model.Trip
import com.adsamcik.tracker.stats.api.repository.StepsNumericDay
import com.adsamcik.tracker.stats.api.repository.StepsDailyDisplay
import com.adsamcik.tracker.stats.api.repository.StepsDailyDisplayDay
import com.adsamcik.tracker.stats.api.repository.StepsDailyDisplayValue
import com.adsamcik.tracker.stats.api.repository.StepsNumericUnverifiableReason
import com.adsamcik.tracker.statistics.fragment.AppendUiState
import com.adsamcik.tracker.statistics.fragment.RefreshUiState
import com.adsamcik.tracker.statistics.fragment.StatsScreen
import com.adsamcik.tracker.statistics.fragment.StatsRoute
import com.adsamcik.tracker.statistics.fragment.stepsSelection
import com.adsamcik.tracker.statistics.presenter.StatsPresenterViewModel
import com.adsamcik.tracker.shared.preferences.lifecycle.CollectedDataLifecycleStore
import com.adsamcik.tracker.shared.preferences.lifecycle.CollectedDataLifecycleSnapshot
import com.adsamcik.tracker.shared.preferences.tracking.TrackingParamsState
import com.adsamcik.tracker.stats.api.repository.ChartHistory
import com.adsamcik.tracker.stats.api.repository.DailyChartWindow
import com.adsamcik.tracker.stats.api.repository.DailySummaryRepository
import com.adsamcik.tracker.stats.api.repository.StepsNumericSummaryRepository
import com.adsamcik.tracker.stats.api.repository.TripPresentationRepository
import androidx.paging.PagingSource
import androidx.paging.PagingState
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.SavedStateHandle
import io.mockk.mockk
import io.mockk.every
import io.mockk.coEvery
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.CompletableDeferred
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.longClick
import kotlinx.coroutines.runBlocking
import com.adsamcik.tracker.statistics.presenter.StructuralStatus
import com.adsamcik.tracker.statistics.viewmodel.DayBar
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.LocalDate

/**
 * Compose UI tests for [StatsScreen] covering all refresh states and content sections.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
// One StatsScreen contract spans paging, retained Steps and collector visibility under the same Compose rule.
@Suppress("LargeClass")
class StatsScreenComposeTest {

	@get:Rule
	val composeTestRule = createComposeRule()

	@Test
	@GraphicsMode(GraphicsMode.Mode.NATIVE)
	@Config(qualifiers = "w412dp-h892dp-xxhdpi")
	fun `empty saved week is not busy and updates when steps arrive or are removed`() {
		val today = LocalDate.now().toEpochDay()
		val emptyWeek = StepsDailyDisplay.Snapshot(1L, (today - 6L..today).map {
			StepsDailyDisplayDay(it, StepsDailyDisplayValue.Unavailable(StepsNumericUnverifiableReason.NOT_CAPTURED))
		})
		val summaries = MutableStateFlow<StepsDailyDisplay>(emptyWeek)
		lateinit var renderedView: View
		composeTestRule.setContent {
			renderedView = LocalView.current
			MaterialTheme(colorScheme = lightColorScheme()) {
				SessionlessStepsStatistics(summaries = summaries, stepsSelected = true)
			}
		}
		composeTestRule.waitForIdle()
		composeTestRule.onNode(hasText("Not captured") and hasAnyAncestor(hasTestTag("stats_summary_steps")))
			.assertIsDisplayed()
		composeTestRule.onNodeWithText("Updating…").assertDoesNotExist()
		composeTestRule.onAllNodesWithText("Not captured").fetchSemanticsNodes().size shouldBe 1
		val todayLabel = LocalDate.ofEpochDay(today).format(java.time.format.DateTimeFormatter.ofPattern("EEE"))
		composeTestRule.onNodeWithContentDescription("$todayLabel, Not captured").assertIsDisplayed()
		if (System.getenv("TRACKER_CAPTURE_STATISTICS") == "true") {
			composeTestRule.runOnIdle {
				val image = Bitmap.createBitmap(renderedView.width, renderedView.height, Bitmap.Config.ARGB_8888)
				renderedView.draw(Canvas(image))
				val output = File("build/reports/statistics/empty-week.png")
				checkNotNull(output.parentFile).mkdirs()
				output.outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
			}
		}
		composeTestRule.runOnIdle {
			summaries.value = emptyWeek.copy(sourceEvidenceRevision = 2L, days = emptyWeek.days.dropLast(1) +
				StepsDailyDisplayDay(today, StepsDailyDisplayValue.Recorded(17L,
					setOf(com.adsamcik.tracker.stats.api.repository.AmbientStepsHistoryCause.PARTIAL_COVERAGE))))
		}
		composeTestRule.waitForIdle()
		composeTestRule.onNode(hasText("17 recorded") and hasAnyAncestor(hasTestTag("stats_summary_steps")))
			.assertIsDisplayed()
		composeTestRule.onNodeWithText("Updating…").assertDoesNotExist()
		composeTestRule.runOnIdle { summaries.value = emptyWeek.copy(sourceEvidenceRevision = 3L) }
		composeTestRule.waitForIdle()
		composeTestRule.onNode(hasText("Not captured") and hasAnyAncestor(hasTestTag("stats_summary_steps")))
			.assertIsDisplayed()
		composeTestRule.onNodeWithText("17 recorded").assertDoesNotExist()
	}

	@Test
	fun `daily display shows complete and recorded counts together with three sessions`() {
		val today = LocalDate.now().toEpochDay()
		val summaries = MutableStateFlow<StepsDailyDisplay>(StepsDailyDisplay.Snapshot(4L, listOf(
			StepsDailyDisplayDay(today - 1L, StepsDailyDisplayValue.Complete(5L)),
			StepsDailyDisplayDay(today, StepsDailyDisplayValue.Recorded(11L,
				setOf(com.adsamcik.tracker.stats.api.repository.AmbientStepsHistoryCause.PARTIAL_COVERAGE))),
		)))
		composeTestRule.setContent {
			MaterialTheme(colorScheme = lightColorScheme()) {
				DenseStepsStatistics(summaries, MutableStateFlow(true), weeklyBars = listOf(
					DayBar("Yesterday", 0f, epochDay = today - 1L), DayBar("Today", 0f, epochDay = today),
				))
			}
		}
		scrollToWeeklyStepsSummary()
		composeTestRule.onNode(hasText("16 recorded") and hasAnyAncestor(hasTestTag("stats_summary_steps"))).assertIsDisplayed()
		composeTestRule.onNodeWithContentDescription("Yesterday, 5").assertIsDisplayed()
		composeTestRule.onNodeWithContentDescription("Today, 11 recorded").assertIsDisplayed()
	}

	@Test
	fun `missing day keeps its state while another daily number remains visible`() {
		val today = LocalDate.now().toEpochDay()
		val summaries = MutableStateFlow<StepsDailyDisplay>(StepsDailyDisplay.Snapshot(4L, listOf(
			StepsDailyDisplayDay(today - 1L, StepsDailyDisplayValue.Complete(8L)),
			StepsDailyDisplayDay(today, StepsDailyDisplayValue.Unavailable(
				StepsNumericUnverifiableReason.SOURCE_EVIDENCE_UNAVAILABLE,
				setOf(com.adsamcik.tracker.stats.api.repository.AmbientStepsHistoryCause.FACT_OVERLAP))),
		)))
		composeTestRule.setContent {
			MaterialTheme(colorScheme = lightColorScheme()) {
				SessionlessStepsStatistics(summaries, weeklyBars = listOf(
					DayBar("Yesterday", 0f, epochDay = today - 1L), DayBar("Today", 0f, epochDay = today),
				))
			}
		}
		scrollToWeeklyStepsSummary()
		composeTestRule.onNodeWithContentDescription("Yesterday, 8").assertIsDisplayed()
		composeTestRule.onNodeWithContentDescription("Today, Unavailable").assertIsDisplayed()
		composeTestRule.onNode(hasText("8 recorded") and hasAnyAncestor(hasTestTag("stats_summary_steps"))).assertIsDisplayed()
		composeTestRule.onNode(hasText("≥ 1") and hasAnyAncestor(hasTestTag("stats_summary_active_days"))).assertIsDisplayed()
	}

	// ─── Loading state ──────────────────────────────────────────────────

	@Test
	fun `loading state shows loading text`() {
		composeTestRule.setContent {
			MaterialTheme(colorScheme = lightColorScheme()) {
				StatsScreen(
					refreshState = RefreshUiState.Loading,
					appendState = AppendUiState.NotLoading,
					onRetry = {},
					onShowSummary = {},
					onShowWeek = {},
					onOpenWifi = {},
				)
			}
		}
		composeTestRule.onNodeWithText("Loading sessions…").assertIsDisplayed()
	}

	// ─── Empty state ────────────────────────────────────────────────────

	@Test
	fun `empty state shows no sessions message`() {
		composeTestRule.setContent {
			MaterialTheme(colorScheme = lightColorScheme()) {
				StatsScreen(
					refreshState = RefreshUiState.Empty,
					appendState = AppendUiState.NotLoading,
					onRetry = {},
					onShowSummary = {},
					onShowWeek = {},
					onOpenWifi = {},
				)
			}
		}
		composeTestRule.onNodeWithText("No tracking sessions yet").assertIsDisplayed()
	}

	// ─── Error state ────────────────────────────────────────────────────

	@Test
	fun `error state shows error message and retry button`() {
		composeTestRule.setContent {
			MaterialTheme(colorScheme = lightColorScheme()) {
				StatsScreen(
					refreshState = RefreshUiState.Error,
					appendState = AppendUiState.NotLoading,
					onRetry = {},
					onShowSummary = {},
					onShowWeek = {},
					onOpenWifi = {},
				)
			}
		}
		composeTestRule.onNodeWithText("Something went wrong").assertIsDisplayed()
		composeTestRule.onNodeWithText("Retry").assertIsDisplayed()
		composeTestRule.onNodeWithText("Retry").assertHasClickAction()
	}

	@Test
	fun `error state retry button triggers callback`() {
		var retried = false
		composeTestRule.setContent {
			MaterialTheme(colorScheme = lightColorScheme()) {
				StatsScreen(
					refreshState = RefreshUiState.Error,
					appendState = AppendUiState.NotLoading,
					onRetry = { retried = true },
					onShowSummary = {},
					onShowWeek = {},
					onOpenWifi = {},
				)
			}
		}
		composeTestRule.onNodeWithText("Retry").performClick()
		assert(retried) { "onRetry should have been called" }
	}

	// ─── Content state (placeholder mode - no paging items) ──────────────

	@Test
	fun `content state shows header action chips`() {
		composeTestRule.setContent {
			MaterialTheme(colorScheme = lightColorScheme()) {
				StatsScreen(
					refreshState = RefreshUiState.Content,
					appendState = AppendUiState.NotLoading,
					onRetry = {},
					onShowSummary = {},
					onShowWeek = {},
					onOpenWifi = {},
				)
			}
		}
		composeTestRule.onNodeWithText("Summary").assertIsDisplayed()
	}

	// ─── Header action chips are clickable and trigger callbacks ─────────

	@Test
	fun `summary chip is clickable and triggers callback`() {
		var summaryClicked = false
		composeTestRule.setContent {
			MaterialTheme(colorScheme = lightColorScheme()) {
				StatsScreen(
					refreshState = RefreshUiState.Content,
					appendState = AppendUiState.NotLoading,
					onRetry = {},
					onShowSummary = { summaryClicked = true },
					onShowWeek = {},
					onOpenWifi = {},
				)
			}
		}
		composeTestRule.onNodeWithText("Summary").assertIsDisplayed()
		composeTestRule.onNodeWithText("Summary").assertHasClickAction()
		composeTestRule.onNodeWithText("Summary").performClick()
		assert(summaryClicked) { "onShowSummary should have been called" }
	}

	@Test
	fun `dates chip is clickable and triggers callback`() {
		var weekClicked = false
		composeTestRule.setContent {
			MaterialTheme(colorScheme = lightColorScheme()) {
				StatsScreen(
					refreshState = RefreshUiState.Content,
					appendState = AppendUiState.NotLoading,
					onRetry = {},
					onShowSummary = {},
					onShowWeek = { weekClicked = true },
					onOpenWifi = {},
				)
			}
		}
		composeTestRule.onNodeWithText("Dates").assertIsDisplayed()
		composeTestRule.onNodeWithText("Dates").assertHasClickAction()
		composeTestRule.onNodeWithText("Dates").performClick()
		assert(weekClicked) { "onShowWeek should have been called" }
	}

	@Test
	fun `wifi chip is clickable and triggers callback`() {
		var wifiClicked = false
		composeTestRule.setContent {
			MaterialTheme(colorScheme = lightColorScheme()) {
				StatsScreen(
					refreshState = RefreshUiState.Content,
					appendState = AppendUiState.NotLoading,
					onRetry = {},
					onShowSummary = {},
					onShowWeek = {},
					onOpenWifi = { wifiClicked = true },
				)
			}
		}
		val wifiLabel = "Wi\u2011Fi stats"
		composeTestRule.onNodeWithText(wifiLabel).assertIsDisplayed()
		composeTestRule.onNodeWithText(wifiLabel).assertHasClickAction()
		composeTestRule.onNodeWithText(wifiLabel).performClick()
		assert(wifiClicked) { "onOpenWifi should have been called" }
	}

	// ─── Content with heatmap data ───────────────────────────────────────

	@Test
	fun `content state with heatmap data shows heatmap section`() {
		val today = LocalDate.now()
		val heatmap = mapOf(today to 0.5f, today.minusDays(1) to 0.3f)
		composeTestRule.setContent {
			MaterialTheme(colorScheme = lightColorScheme()) {
				StatsScreen(
					refreshState = RefreshUiState.Content,
					appendState = AppendUiState.NotLoading,
					onRetry = {},
					onShowSummary = {},
					onShowWeek = {},
					onOpenWifi = {},
					heatmapData = heatmap,
				)
			}
		}
		composeTestRule.onNodeWithText("Activity").assertIsDisplayed()
		composeTestRule.onNodeWithTag("stats_calendar_heatmap").assertIsDisplayed()
	}

	@Test
	fun `Location-only sparse days keep distance and duration when Steps is off`() {
		val today = LocalDate.now().toEpochDay()
		val bars = listOf(
			DayBar("Yesterday", 304f, epochDay = today - 1L, sessionCount = 1),
			DayBar("Today", 0f, epochDay = today, sessionCount = 1, durationMs = 57_000L),
		)
		composeTestRule.setContent {
			MaterialTheme(colorScheme = lightColorScheme()) {
				StatsScreenWithSingleSession(sparseSummaryTrip(), bars,
					weeklyStepsSummary = testDisplayUnavailable(StepsNumericUnverifiableReason.NOT_CAPTURED),
					stepsSelected = false)
			}
		}
		composeTestRule.onNodeWithContentDescription("Yesterday, 304 m").performScrollTo().assertIsDisplayed()
		composeTestRule.onNodeWithContentDescription("Today, 57 s").performScrollTo().assertIsDisplayed()
		composeTestRule.onNodeWithContentDescription("Today, Not captured").assertDoesNotExist()
		composeTestRule.onNode(hasText("N/A") and hasAnyAncestor(hasTestTag("stats_summary_steps"))).assertIsDisplayed()
	}

	@Test
	fun `selected missing Steps keeps its day state instead of borrowing Location distance`() {
		val today = LocalDate.now().toEpochDay()
		composeTestRule.setContent {
			MaterialTheme(colorScheme = lightColorScheme()) {
				StatsScreenWithSingleSession(sparseSummaryTrip(), listOf(
					DayBar("Today", 304f, epochDay = today, sessionCount = 1, durationMs = 57_000L)),
					weeklyStepsSummary = testDisplayUnavailable(StepsNumericUnverifiableReason.NOT_CAPTURED),
					stepsSelected = true)
			}
		}
		composeTestRule.onNodeWithContentDescription("Today, Not captured").performScrollTo().assertIsDisplayed()
		composeTestRule.onNodeWithContentDescription("Today, 304 m").assertDoesNotExist()
		composeTestRule.onNode(hasText("Not captured") and hasAnyAncestor(hasTestTag("stats_summary_steps"))).assertIsDisplayed()
	}

	@Test
	fun `sparse summary daily activity shows distance when today session has no steps`() {
		val today = LocalDate.now()
		val todayEpochDay = today.toEpochDay()
		val trip = Trip(
			id = 1L,
			startTimeMs = System.currentTimeMillis() - 57_000L,
			endTimeMs = System.currentTimeMillis(),
			distanceM = 304f,
			steps = 0,
			primaryActivity = null,
			activityConfidence = null,
			sampleCount = 4,
			source = SegmentSource.USER_CREATED,
			createdAt = System.currentTimeMillis(),
		)
		val weeklyBars = listOf(
			DayBar(
				dayLabel = "Today",
				distanceM = 304f,
				epochDay = todayEpochDay,
				sessionCount = 1,
				durationMs = 57_000L,
			),
		)

		composeTestRule.setContent {
			MaterialTheme(colorScheme = lightColorScheme()) {
				StatsScreenWithSingleSession(
					trip = trip,
					weeklyBars = weeklyBars,
				)
			}
		}

		composeTestRule.waitForIdle()
		composeTestRule.onNodeWithTag("stats_sparse_summary").assertIsDisplayed()
		composeTestRule.onNodeWithContentDescription("Today, 304 m")
			.performScrollTo()
			.assertIsDisplayed()
		composeTestRule.onNode(hasText("N/A") and hasAnyAncestor(hasTestTag("stats_summary_steps")))
			.assertIsDisplayed()
	}

	@Test
	fun `sparse summary keeps partial Steps nonnumeric`() {
		val todayEpochDay = LocalDate.now().toEpochDay()
		val trip = sparseSummaryTrip()
		val weeklyBars = List(3) { index ->
			DayBar(
				dayLabel = "Day $index",
				distanceM = 0f,
				epochDay = todayEpochDay - index,
				sessionCount = 1,
			)
		}

		composeTestRule.setContent {
			MaterialTheme(colorScheme = lightColorScheme()) {
				StatsScreenWithSingleSession(
					trip = trip,
					weeklyBars = weeklyBars,
					weeklyStepsSummary = testDisplayUnavailable(
						StepsNumericUnverifiableReason.PARTIAL_CAPTURE,
					),
				)
			}
		}

		composeTestRule.waitForIdle()
		composeTestRule.onNode(hasText("Incomplete") and hasAnyAncestor(hasTestTag("stats_summary_steps")))
			.assertIsDisplayed()
		composeTestRule.onNode(hasText("0") and hasAnyAncestor(hasTestTag("stats_summary_steps")))
			.assertDoesNotExist()
	}

	@Test
	fun `sparse summary displays source-qualified covered zero`() {
		val todayEpochDay = LocalDate.now().toEpochDay()

		composeTestRule.setContent {
			MaterialTheme(colorScheme = lightColorScheme()) {
				StatsScreenWithSingleSession(
					trip = sparseSummaryTrip(),
					weeklyBars = listOf(
						DayBar(
							dayLabel = "Today",
							distanceM = 0f,
							epochDay = todayEpochDay,
							sessionCount = 1,
						),
					),
					weeklyStepsSummary = testDisplayReady(
						listOf(StepsNumericDay(epochDay = todayEpochDay, steps = 0L)),
					),
				)
			}
		}

		composeTestRule.waitForIdle()
		composeTestRule.onAllNodesWithText("0").fetchSemanticsNodes().size shouldBe 2
		composeTestRule.onNodeWithContentDescription("Today, 0")
			.performScrollTo()
			.assertIsDisplayed()
	}

	@Test
	fun `sparse summary keeps materializing Steps nonnumeric`() {
		val todayEpochDay = LocalDate.now().toEpochDay()
		composeTestRule.setContent {
			MaterialTheme(colorScheme = lightColorScheme()) {
				StatsScreenWithSingleSession(
					trip = sparseSummaryTrip(),
					weeklyBars = listOf(
						DayBar(
							dayLabel = "Today",
							distanceM = 0f,
							epochDay = todayEpochDay,
						),
					),
					weeklyStepsSummary = StepsDailyDisplay.Materializing,
				)
			}
		}

		composeTestRule.waitForIdle()
		composeTestRule.onNode(hasText("N/A") and hasAnyAncestor(hasTestTag("stats_summary_steps")))
			.assertIsDisplayed()
		composeTestRule.onNodeWithContentDescription("Today, —")
			.performScrollTo()
			.assertIsDisplayed()
	}

	@Test
	fun `saved all-day Steps render without sessions and keep Summary and History reachable`() {
		val today = LocalDate.now().toEpochDay()
		val summaries = MutableStateFlow<StepsDailyDisplay>(
			testDisplayReady(listOf(StepsNumericDay(today, 42L))),
		)
		var summaryOpened = false
		var historyOpened = false
		composeTestRule.setContent {
			MaterialTheme(colorScheme = lightColorScheme()) {
				SessionlessStepsStatistics(
					summaries = summaries,
					weeklyBars = listOf(DayBar("Today", distanceM = 0f, epochDay = today)),
					onShowSummary = { summaryOpened = true },
					onNavigateToHistory = { historyOpened = true },
				)
			}
		}
		composeTestRule.waitForIdle()
		summaries.subscriptionCount.value shouldBe 1
		composeTestRule.onNode(hasText("42") and hasAnyAncestor(hasTestTag("stats_summary_steps")))
			.assertIsDisplayed()
		composeTestRule.onNode(hasText("1") and hasAnyAncestor(hasTestTag("stats_summary_active_days")))
			.assertIsDisplayed()
		composeTestRule.onNodeWithContentDescription("Today, 42").assertIsDisplayed()
		composeTestRule.onNodeWithText("Distance").assertDoesNotExist()
		composeTestRule.onNodeWithText("Start Tracking").assertDoesNotExist()
		composeTestRule.onNodeWithText("No tracking sessions yet").assertDoesNotExist()
		composeTestRule.onNodeWithText("Summary").performClick()
		composeTestRule.onNodeWithText("History").performScrollTo().performClick()
		summaryOpened shouldBe true
		historyOpened shouldBe true
	}

	@Test
	fun `sessionless covered zero remains a measured Steps zero`() {
		val today = LocalDate.now().toEpochDay()
		composeTestRule.setContent {
			MaterialTheme(colorScheme = lightColorScheme()) {
				SessionlessStepsStatistics(
					summaries = remember {
						MutableStateFlow<StepsDailyDisplay>(
							testDisplayReady(listOf(StepsNumericDay(today, 0L))),
						)
					},
					weeklyBars = listOf(DayBar("Today", distanceM = 0f, epochDay = today)),
				)
			}
		}
		composeTestRule.waitForIdle()
		composeTestRule.onNode(hasText("0") and hasAnyAncestor(hasTestTag("stats_summary_steps")))
			.assertIsDisplayed()
		composeTestRule.onNode(hasText("0") and hasAnyAncestor(hasTestTag("stats_summary_active_days")))
			.assertIsDisplayed()
		composeTestRule.onNodeWithContentDescription("Today, 0").assertIsDisplayed()
		composeTestRule.onNodeWithText("Distance").assertDoesNotExist()
		composeTestRule.onNodeWithText("Start Tracking").assertDoesNotExist()
	}

	@Test
	fun `sessionless retained Steps updates keep initial partial and unavailable states nonnumeric`() {
		val today = LocalDate.now().toEpochDay()
		val summaries = MutableStateFlow<StepsDailyDisplay>(StepsDailyDisplay.Materializing)
		composeTestRule.setContent {
			MaterialTheme(colorScheme = lightColorScheme()) {
				SessionlessStepsStatistics(
					summaries = summaries,
					weeklyBars = listOf(DayBar("Today", distanceM = 0f, epochDay = today)),
				)
			}
		}
		composeTestRule.waitForIdle()
		composeTestRule.onNode(hasText("—") and hasAnyAncestor(hasTestTag("stats_summary_steps"))).assertIsDisplayed()
		composeTestRule.onNodeWithText("Updating…").assertDoesNotExist()
		composeTestRule.onNodeWithText("Start Tracking").assertDoesNotExist()
		composeTestRule.onNode(hasText("N/A") and hasAnyAncestor(hasTestTag("stats_summary_active_days")))
			.assertIsDisplayed()

		composeTestRule.runOnIdle {
			summaries.value = testDisplayReady(listOf(StepsNumericDay(today, 53L)))
		}
		composeTestRule.waitForIdle()
		composeTestRule.onNode(hasText("53") and hasAnyAncestor(hasTestTag("stats_summary_steps")))
			.assertIsDisplayed()

		listOf(
			StepsNumericUnverifiableReason.PARTIAL_CAPTURE to "Incomplete",
			StepsNumericUnverifiableReason.SOURCE_EVIDENCE_UNAVAILABLE to "Unavailable",
			StepsNumericUnverifiableReason.CALENDAR_AUTHORITY_UNAVAILABLE to "Unavailable",
			StepsNumericUnverifiableReason.STORAGE_UNAVAILABLE to "Unavailable",
		).forEach { (reason, text) ->
			composeTestRule.runOnIdle { summaries.value = testDisplayUnavailable(reason) }
			composeTestRule.waitForIdle()
			composeTestRule.onNode(hasText(text) and hasAnyAncestor(hasTestTag("stats_summary_steps"))).assertIsDisplayed()
			composeTestRule.onNode(hasText("53") and hasAnyAncestor(hasTestTag("stats_summary_steps")))
				.assertDoesNotExist()
			composeTestRule.onNodeWithText("Start Tracking").assertDoesNotExist()
			composeTestRule.onNode(hasText("N/A") and hasAnyAncestor(hasTestTag("stats_summary_active_days")))
				.assertIsDisplayed()
			if (reason == StepsNumericUnverifiableReason.PARTIAL_CAPTURE) {
				composeTestRule.onNodeWithContentDescription("Today, $text").assertIsDisplayed()
			} else {
				// No saved count/coverage and Steps off: the generic sparse summary keeps its non-Step fallback.
				composeTestRule.onNodeWithContentDescription("Today, —").assertIsDisplayed()
			}
		}
	}

	@Test
	fun `sessionless not-captured data keeps existing Start action and History access`() {
		val summaries = MutableStateFlow<StepsDailyDisplay>(
			testDisplayUnavailable(StepsNumericUnverifiableReason.NOT_CAPTURED),
		)
		var started = false
		var historyOpened = false
		composeTestRule.setContent {
			MaterialTheme(colorScheme = lightColorScheme()) {
				SessionlessStepsStatistics(
					summaries = summaries,
					onStartTracking = { started = true },
					onNavigateToHistory = { historyOpened = true },
				)
			}
		}
		composeTestRule.waitForIdle()
		composeTestRule.onNodeWithText("Start Tracking").performScrollTo().performClick()
		composeTestRule.onNodeWithText("History").performScrollTo().performClick()
		composeTestRule.onNodeWithTag("stats_sparse_summary").assertDoesNotExist()
		started shouldBe true
		historyOpened shouldBe true
	}

	@Test
	fun `known weekly activity without qualified Steps keeps data actions instead of Start prompt`() {
		val today = LocalDate.now().toEpochDay()
		composeTestRule.setContent {
			MaterialTheme(colorScheme = lightColorScheme()) {
				SessionlessStepsStatistics(
					summaries = remember {
						MutableStateFlow<StepsDailyDisplay>(
							testDisplayUnavailable(StepsNumericUnverifiableReason.NOT_CAPTURED),
						)
					},
					weeklyBars = listOf(
						DayBar("Today", distanceM = 0f, durationMs = 60_000L, epochDay = today),
					),
				)
			}
		}
		composeTestRule.waitForIdle()
		composeTestRule.onNodeWithText("Not captured").assertIsDisplayed()
		composeTestRule.onNodeWithText("Start Tracking").assertDoesNotExist()
		composeTestRule.onNodeWithText("Summary").assertHasClickAction()
		composeTestRule.onNodeWithText("History").assertHasClickAction()
	}

	@Test
	fun `empty saved Steps screen never inserts test placeholder sessions`() {
		val today = LocalDate.now().toEpochDay()
		composeTestRule.setContent {
			MaterialTheme(colorScheme = lightColorScheme()) {
				StatsScreen(
					refreshState = RefreshUiState.Empty,
					appendState = AppendUiState.NotLoading,
					onRetry = {},
					onShowSummary = {},
					onShowWeek = {},
					onOpenWifi = {},
					weeklyBars = listOf(DayBar("Today", distanceM = 0f, epochDay = today)),
					weeklyStepsSummary = testDisplayReady(listOf(StepsNumericDay(today, 19L))),
				)
			}
		}
		composeTestRule.onNode(hasText("19") and hasAnyAncestor(hasTestTag("stats_summary_steps")))
			.assertIsDisplayed()
		composeTestRule.onNodeWithText("session").assertDoesNotExist()
		composeTestRule.onNodeWithText("Distance").assertDoesNotExist()
	}

	@Test
	@Config(qualifiers = "cs-rCZ")
	fun `Czech sessionless empty copy does not claim all recorded data is absent`() {
		composeTestRule.setContent {
			MaterialTheme(colorScheme = lightColorScheme()) {
				StatsScreen(
					refreshState = RefreshUiState.Empty,
					appendState = AppendUiState.NotLoading,
					onRetry = {},
					onShowSummary = {},
					onShowWeek = {},
					onOpenWifi = {},
				)
			}
		}
		composeTestRule.onNodeWithText("Zatím žádné relace").assertIsDisplayed()
		composeTestRule.onNodeWithText("Nebyly nalezeny žádné záznamy. Zatím.").assertDoesNotExist()
	}

	@Test
	fun `session paging loading does not hide saved all-day Steps`() {
		val summaries = MutableStateFlow<StepsDailyDisplay>(
			testDisplayReady(listOf(StepsNumericDay(LocalDate.now().toEpochDay(), 32L))),
		)
		composeTestRule.setContent {
			MaterialTheme(colorScheme = lightColorScheme()) {
				SessionlessStepsStatistics(summaries = summaries, refreshState = RefreshUiState.Loading)
			}
		}
		composeTestRule.waitForIdle()
		summaries.subscriptionCount.value shouldBe 1
		composeTestRule.onNodeWithText("Loading sessions…").performScrollTo().assertIsDisplayed()
		composeTestRule.onNode(hasText("32") and hasAnyAncestor(hasTestTag("stats_summary_steps")))
			.performScrollTo().assertIsDisplayed()
		composeTestRule.onNode(hasText("1") and hasAnyAncestor(hasTestTag("stats_summary_active_days")))
			.assertIsDisplayed()
		composeTestRule.onNodeWithText("Distance").assertDoesNotExist()
		composeTestRule.onNodeWithText("Start Tracking").assertDoesNotExist()
		composeTestRule.onNodeWithText("Summary").assertHasClickAction()
	}

	@Test
	fun `session paging failure preserves retained Steps and existing Retry action`() {
		val summaries = MutableStateFlow<StepsDailyDisplay>(
			testDisplayReady(listOf(StepsNumericDay(LocalDate.now().toEpochDay(), 44L))),
		)
		var retried = false
		composeTestRule.setContent {
			MaterialTheme(colorScheme = lightColorScheme()) {
				SessionlessStepsStatistics(
					summaries = summaries,
					refreshState = RefreshUiState.Error,
					onRetry = { retried = true },
				)
			}
		}
		composeTestRule.waitForIdle()
		composeTestRule.onNodeWithText("Something went wrong").assertIsDisplayed()
		composeTestRule.onNodeWithText("Retry").performScrollTo().assertIsDisplayed().performClick()
		composeTestRule.onNode(hasText("44") and hasAnyAncestor(hasTestTag("stats_summary_steps")))
			.performScrollTo().assertIsDisplayed()
		composeTestRule.onNode(hasText("1") and hasAnyAncestor(hasTestTag("stats_summary_active_days")))
			.assertIsDisplayed()
		composeTestRule.onNodeWithText("Distance").assertDoesNotExist()
		composeTestRule.onNodeWithText("Start Tracking").assertDoesNotExist()
		composeTestRule.onNodeWithText("History").assertHasClickAction()
		retried shouldBe true
	}

	@Test
	fun `qualified Steps day rows and active days do not wait for session summary bars`() {
		val today = LocalDate.of(2026, 10, 3).toEpochDay()
		val bars = mutableStateOf(emptyList<DayBar>())
		val readiness = mutableStateOf(StructuralStatus.Pending)
		val summaries = MutableStateFlow<StepsDailyDisplay>(
			testDisplayReady(
				listOf(StepsNumericDay(today - 1L, 6L), StepsNumericDay(today, 11L)),
			),
		)
		composeTestRule.setContent {
			MaterialTheme(colorScheme = lightColorScheme()) {
				SessionlessStepsStatistics(summaries = summaries, weeklyBars = bars.value, status = readiness.value)
			}
		}
		composeTestRule.waitForIdle()
		composeTestRule.onNode(hasText("17") and hasAnyAncestor(hasTestTag("stats_summary_steps")))
			.assertIsDisplayed()
		composeTestRule.onNode(hasText("≥ 2") and hasAnyAncestor(hasTestTag("stats_summary_active_days")))
			.assertIsDisplayed()
		composeTestRule.onNodeWithContentDescription("Fri, 6").assertIsDisplayed()
		composeTestRule.onNodeWithContentDescription("Sat, 11").assertIsDisplayed()
		composeTestRule.runOnIdle {
			readiness.value = StructuralStatus.Ready
			bars.value = listOf(DayBar("Today", distanceM = 0f, epochDay = today))
		}
		composeTestRule.waitForIdle()
		composeTestRule.onNodeWithContentDescription("Fri, 6").assertIsDisplayed()
		composeTestRule.onNodeWithContentDescription("Today, 11").assertIsDisplayed()
		composeTestRule.onNode(hasText("2") and hasAnyAncestor(hasTestTag("stats_summary_active_days")))
			.assertIsDisplayed()
	}

	@Test
	fun `authoritative selection keeps unknown distinct from confirmed off`() = runBlocking<Unit> {
		val enabled = TrackingParamsState(stepsEnabled = true, sourcePolicyRevision = 8)
		val unknown = TrackingParamsState(stepsEnabled = false, sourcePolicyRevision = null)
		val off = unknown.copy(sourcePolicyRevision = 9)
		flowOf(enabled, unknown, unknown, off).stepsSelection().toList() shouldBe listOf(true, null, false)
	}

	@Test
	fun `real destination retains visible focus loss but retires cached rows on coverage and erase`() {
		val scenario = DestinationScenario()
		try {
			scenario.mount()
			scenario.coverAndReturn()
			scenario.rejectStaleActions()
			scenario.erase()
		} finally {
			scenario.close()
		}
	}

	private inner class DestinationScenario {
		val owner = TestLifecycleOwner()
		val visible = mutableStateOf(true)
		val store = ViewModelStore()
		val history = MutableStateFlow(CollectedDataLifecycleSnapshot(0L, null))
		val durable = mockk<CollectedDataLifecycleStore>()
		var hold: CompletableDeferred<Unit>? = null
		var blocked = 0
		val charts = mockk<DailySummaryRepository>()
		val steps = mockk<StepsNumericSummaryRepository>()
		val trips = mockk<TripPresentationRepository>()
		val prefs = MutableStateFlow(TrackingParamsState(stepsEnabled = false, sourcePolicyRevision = null))
		var admissions = 0
		var sources = 0
		val retired = java.util.concurrent.atomic.AtomicInteger()
		var clicked: Long? = null
		val starts = mutableListOf<Int>()
		lateinit var current: PagingSource<Int, Trip>
		private val noon = LocalDate.of(2026, 2, 2).atTime(12, 0)
		private val data = List(100) { index ->
			val start = noon.minusMinutes(index.toLong()).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
			sparseSummaryTrip().copy(id = index + 1L, startTimeMs = start, endTimeMs = start + 57_000L)
		}
		private val time = noon.minusMinutes(64).format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"))
		private fun targetRow() = composeTestRule.onNode(hasTestTag("stats_session_row") and
			androidx.compose.ui.test.hasContentDescription(time, substring = true))
		fun source(): PagingSource<Int, Trip> {
			sources++
			val rows = if (history.value.epoch == 0L) { data } else { emptyList() }
			return object : PagingSource<Int, Trip>() {
				init { registerInvalidatedCallback { retired.incrementAndGet() } }
				override fun getRefreshKey(state: PagingState<Int, Trip>): Int? = null
				override suspend fun load(params: LoadParams<Int>): LoadResult<Int, Trip> {
					val start = when (params) {
						is LoadParams.Prepend -> (params.key - params.loadSize).coerceAtLeast(0)
						else -> params.key ?: 0
					}.coerceAtMost(rows.size)
					if (params is LoadParams.Refresh) { starts += start }
					// First fixture presents a deep loaded history. Return uses only a positioned page.
					val end = when {
						params is LoadParams.Prepend -> params.key
						sources == 1 -> rows.size
						else -> minOf(rows.size, start + params.loadSize)
					}
					return LoadResult.Page(rows.subList(start, end), start.takeIf { it > 0 },
						end.takeIf { it < rows.size }, start, rows.size - end)
				}
			}.also { current = it }
		}
		fun stamp() = ChartHistory(history.value.epoch, null, 1L)
		init {
			every { durable.snapshots } returns history
			coEvery { durable.snapshot() } coAnswers {
				hold?.let { waiting ->
					hold = null
					blocked++
					waiting.await()
				}
				history.value
			}
			every { trips.getPagedTrips() } answers { source() }
			every { trips.getPagedTripsOverlapping(any(), any()) } answers { source() }
			coEvery { charts.awaitHistory(any(), any()) } coAnswers {
				admissions++
				stamp()
			}
			every { charts.observeChartWindow(any(), any(), any()) } answers {
				MutableStateFlow(DailyChartWindow(stamp(), emptyList(), true))
			}
			every { steps.observeDisplay(any()) } answers {
				MutableStateFlow<StepsDailyDisplay>(
					testDisplayUnavailable(StepsNumericUnverifiableReason.NOT_CAPTURED).copy(history = stamp()),
				)
			}
		}
		val vm = routePresenter(trips, charts, steps, durable)
		init {
			store.put("stats", vm)
		}
		private lateinit var old: com.adsamcik.tracker.statistics.presenter.StatsPages
		fun mount() {
			composeTestRule.setContent {
				CompositionLocalProvider(LocalLifecycleOwner provides owner) {
					MaterialTheme(colorScheme = lightColorScheme()) {
						StatsRoute(destinationVisible = visible.value, vm = vm, params = prefs, onTripClick = { clicked = it })
					}
				}
			}
			composeTestRule.runOnIdle {
				owner.moveTo(Lifecycle.Event.ON_CREATE)
				owner.moveTo(Lifecycle.Event.ON_START)
			}
			composeTestRule.waitForIdle()
			composeTestRule.onAllNodesWithTag("stats_session_row")[0].performScrollTo().assertIsDisplayed()
			old = requireNotNull(vm.windows.current.pages)
			composeTestRule.runOnIdle {
				owner.moveTo(Lifecycle.Event.ON_RESUME)
				owner.moveTo(Lifecycle.Event.ON_PAUSE)
			}
			composeTestRule.waitForIdle()
			composeTestRule.onAllNodesWithTag("stats_session_row")[0].assertIsDisplayed()
			admissions shouldBe 1
			sources shouldBe 1
		}

		fun coverAndReturn() {
			composeTestRule.onNode(hasScrollToIndexAction()).performScrollToKey(65L)
			composeTestRule.waitForIdle()
			val top = targetRow().assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top
			composeTestRule.runOnIdle { visible.value = false }
			composeTestRule.waitForIdle()
			history.subscriptionCount.value shouldBe 0
			retired.get() shouldBe 1
			vm.windows.current.pages shouldBe null
			val anchor = requireNotNull(vm.query.value.scroll.anchor)
			(anchor.position > 40) shouldBe true
			anchor.id shouldBe 65L
			anchor.position shouldBe 64
			composeTestRule.runOnIdle { visible.value = true }
			composeTestRule.waitForIdle()
			starts.last() shouldBe anchor.position - 20
			vm.query.value.scroll.anchor shouldBe anchor
			targetRow().assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top shouldBe top
			targetRow().performClick()
			composeTestRule.waitForIdle()
			clicked shouldBe anchor.id
			clicked = null
		}

		fun rejectStaleActions() {
			// Hold the authority read after tapping. A refreshed source with the same row
			// and a different date query must each retire the original action.
			for (event in 1..2) {
				val waiting = CompletableDeferred<Unit>()
				composeTestRule.runOnIdle { hold = waiting }
				targetRow().assertIsDisplayed().performClick()
				composeTestRule.runOnIdle {
					blocked shouldBe event
					if (event == 1) { current.invalidate() } else { vm.setDateRange(1L, 2L) }
					waiting.complete(Unit)
				}
				composeTestRule.waitForIdle()
				clicked shouldBe null
			}
			vm.query.value.scroll.anchor shouldBe null
			composeTestRule.runOnIdle { vm.clearDateRange() }
			composeTestRule.waitForIdle()
		}

		fun erase() {
			composeTestRule.runOnIdle { visible.value = false }
			composeTestRule.waitForIdle()
			val beforeErase = sources
			var staleActions = 0
			composeTestRule.runOnIdle {
				history.value = CollectedDataLifecycleSnapshot(1L, null)
				visible.value = true
			}
			composeTestRule.waitForIdle()
			composeTestRule.runOnIdle { vm.windows.withCurrentPages(old) { staleActions++ } }
			composeTestRule.onNodeWithTag("stats_session_row").assertDoesNotExist()
			composeTestRule.onNodeWithText("Start Tracking").assertDoesNotExist()
			composeTestRule.runOnIdle { prefs.value = prefs.value.copy(sourcePolicyRevision = 3L) }
			composeTestRule.onNodeWithText("Start Tracking").performScrollTo().assertIsDisplayed()
			staleActions shouldBe 0
			admissions shouldBe 3
			sources shouldBe beforeErase + 1
			vm.query.value.scroll.anchor shouldBe null
			starts.last() shouldBe 0
			composeTestRule.runOnIdle {
				owner.moveTo(Lifecycle.Event.ON_STOP)
				owner.moveTo(Lifecycle.Event.ON_START)
			}
			composeTestRule.waitForIdle()
			composeTestRule.onNodeWithTag("stats_session_row").assertDoesNotExist()
			admissions shouldBe 4
		}

		fun close() {
			composeTestRule.runOnIdle {
				owner.moveTo(Lifecycle.Event.ON_DESTROY)
				store.clear()
			}
		}

	}

	private fun routePresenter(
		trips: TripPresentationRepository,
		charts: DailySummaryRepository,
		steps: StepsNumericSummaryRepository,
		durable: CollectedDataLifecycleStore,
	) = StatsPresenterViewModel(
			tripPresentationRepository = trips, sessionStatsRepository = mockk(),
			dailySummaryRepository = charts, stepsNumericSummaryRepository = steps,
			wifiObservationRepository = mockk(), cellSignalRepository = mockk(), gpxShareHelper = mockk(),
			sessionStatsUiFormatter = mockk(), savedStateHandle = SavedStateHandle(),
			clock = com.adsamcik.tracker.shared.base.time.SystemClock, lifecycle = durable,
			dispatchers = com.adsamcik.tracker.shared.base.concurrency.DefaultDispatchersProvider,
		)

	@Test
	@Config(qualifiers = "w412dp-h892dp-xxhdpi")
	fun `Room ties keep a nonzero deep anchor across NavHost coverage and failed refresh with both edge retries`() {
		val scenario = RoomScenario()
		try {
			scenario.mount()
			scenario.coverAndReturn()
			scenario.retryRefresh()
			scenario.retryEdges()
		} finally {
			scenario.close()
		}
	}

	private inner class RoomScenario {
		val db = AppDatabase.testDatabase(ApplicationProvider.getApplicationContext())
		val store = ViewModelStore()
		val expectedIds = runBlocking {
			db.sessionSegmentDao().insert(List(120) { index ->
				SessionSegment(
					startTimeMs = 1_000L, endTimeMs = 20_000L - index,
					distanceM = 0f, steps = null, primaryActivity = null, activityConfidence = null,
					sampleCount = 1, source = SegmentSource.USER_CREATED, inferenceVersion = null, createdAt = 1_000L,
				)
			}).reversed()
		}
		val failRefresh = AtomicBoolean(false)
		val failPrepend = AtomicBoolean(true)
		val failAppend = AtomicBoolean(true)
		val releasePrepend = CompletableDeferred<Unit>()
		val loaded = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
		val starts = java.util.concurrent.CopyOnWriteArrayList<Int>()
		val trips = mockk<TripPresentationRepository>()
		init {
			every { trips.getPagedTrips() } answers {
				val raw = db.tripDao().getAllPaged()
				object : PagingSource<Int, Trip>() {
					init {
						raw.registerInvalidatedCallback { invalidate() }
						registerInvalidatedCallback { raw.invalidate() }
					}

					override fun getRefreshKey(state: PagingState<Int, Trip>): Int? = null
					override suspend fun load(params: LoadParams<Int>): LoadResult<Int, Trip> {
						val fail = when (params) {
							is LoadParams.Refresh -> {
								starts += params.key ?: 0
								failRefresh.getAndSet(false)
							}
							is LoadParams.Prepend -> {
								releasePrepend.await()
								failPrepend.getAndSet(false)
							}
							is LoadParams.Append -> failAppend.getAndSet(false)
						}
						if (fail) { return LoadResult.Error(java.io.IOException("injected")) }
						return when (val page = raw.load(params)) {
							is LoadResult.Page -> LoadResult.Page(
								page.data.map {
									loaded.add(it.id)
									it.toModel()
								},
								page.prevKey, page.nextKey, page.itemsBefore, page.itemsAfter,
							)
							is LoadResult.Error -> LoadResult.Error(page.throwable)
							is LoadResult.Invalid -> LoadResult.Invalid()
						}
					}
				}
			}
		}
		val durable = mockk<CollectedDataLifecycleStore>()
		val lifecycle = CollectedDataLifecycleSnapshot(0L, null)
		val stamp = ChartHistory(0L, null, 1L)
		val charts = mockk<DailySummaryRepository>()
		val steps = mockk<StepsNumericSummaryRepository>()
		init {
			every { durable.snapshots } returns MutableStateFlow(lifecycle)
			coEvery { durable.snapshot() } returns lifecycle
			coEvery { charts.awaitHistory(any(), any()) } returns stamp
			every { charts.observeChartWindow(any(), any(), any()) } returns
				MutableStateFlow(DailyChartWindow(stamp, emptyList(), true))
			every { steps.observeDisplay(any()) } returns MutableStateFlow<StepsDailyDisplay>(
				testDisplayUnavailable(StepsNumericUnverifiableReason.NOT_CAPTURED).copy(history = stamp),
			)
		}
		val prefs = MutableStateFlow(TrackingParamsState(stepsEnabled = false, sourcePolicyRevision = 1L))
		val vm = routePresenter(trips, charts, steps, durable)
		val selected = vm.query.value
		val target = TripScroll.Anchor(expectedIds[60], 60, 96)
		init {
			store.put("stats", vm)
			selected.admit(lifecycle)
			selected.scroll.anchor = target
		}
		lateinit var nav: NavHostController
		var clicked: Long? = null
		val list = composeTestRule.onNode(hasScrollToIndexAction())
		fun waitForTag(tag: String) {
			composeTestRule.waitUntil(10_000) {
				composeTestRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
			}
		}
		fun checkPosition() {
			waitForTag("stats_session_row")
			composeTestRule.waitForIdle()
			composeTestRule.onAllNodesWithTag("stats_session_row")[0].performClick()
			composeTestRule.runOnIdle {
				clicked shouldBe target.id
				clicked = null
				starts.last() shouldBe 40
				selected.scroll.anchor shouldBe target
			}
		}
		fun mount() {
			composeTestRule.setContent {
				nav = rememberNavController()
				MaterialTheme(colorScheme = lightColorScheme()) {
					NavHost(navController = nav, startDestination = "stats") {
						composable("stats") { entry ->
							StatsRoute(
								destinationVisible = entry in nav.visibleEntries.collectAsState().value,
								vm = vm, params = prefs, onTripClick = { clicked = it },
							)
						}
						composable("covered") { androidx.compose.material3.Text("Other destination") }
					}
				}
			}
			checkPosition()
		}

		fun coverAndReturn() {
			composeTestRule.runOnIdle {
				// Prove disposal actually re-measures the position instead of reusing the seed.
				selected.scroll.anchor = null
				nav.navigate("covered")
			}
			composeTestRule.waitForIdle()
			vm.windows.current.pages shouldBe null
			selected.scroll.anchor shouldBe target
			composeTestRule.runOnIdle { nav.popBackStack() }
			checkPosition()
		}

		fun retryRefresh() {
			failRefresh.set(true)
			runBlocking {
				val segment = requireNotNull(db.sessionSegmentDao().getById(target.id))
				db.sessionSegmentDao().update(segment.copy(createdAt = 9_000L))
			}
			waitForTag("stats_retry_sessions")
			composeTestRule.onNodeWithTag("stats_session_row").assertDoesNotExist()
			selected.scroll.anchor shouldBe target
			composeTestRule.onNodeWithTag("stats_retry_sessions").performScrollTo().performClick()
			checkPosition()
		}

		fun retryEdges() {
			// Initial positioned window covers offsets 40 through 79.
			list.performScrollToKey(expectedIds[40])
			list.performScrollToIndex(0)
			waitForTag("stats_prepend_loading")
			releasePrepend.complete(Unit)
			waitForTag("stats_prepend_error_retry")
			composeTestRule.onNodeWithTag("stats_prepend_error_retry").performScrollTo().performClick()
			composeTestRule.waitUntil(10_000) { expectedIds[39] in loaded }
			composeTestRule.waitForIdle()
			list.performScrollToKey(expectedIds[39])
			list.performScrollToKey(expectedIds[79])
			composeTestRule.waitUntil(10_000) { !failAppend.get() }
			list.performScrollToKey("append_state_footer")
			waitForTag("stats_append_error_retry")
			composeTestRule.onNodeWithTag("stats_append_error_retry").performScrollTo().performClick()
			composeTestRule.waitUntil(10_000) { expectedIds[80] in loaded }
			composeTestRule.waitForIdle()
			list.performScrollToKey(expectedIds[80])
			composeTestRule.runOnIdle { loaded.containsAll(expectedIds.subList(20, 100)) shouldBe true }
		}

		fun close() {
			releasePrepend.complete(Unit)
			composeTestRule.runOnIdle { store.clear() }
			composeTestRule.waitForIdle()
			db.close()
		}

	}

	@Test
	fun `missing saved trip never applies its old offset to the replacement at that position`() {
		val scroll = TripScroll().apply { anchor = TripScroll.Anchor(999L, 2, 91) }
		val rows = MutableStateFlow(PagingData.from(denseSummaryTrips()))
		composeTestRule.setContent {
			val loaded = rows.collectRows()
			MaterialTheme(colorScheme = lightColorScheme()) {
				StatsScreen(
					RefreshUiState.Content, AppendUiState.NotLoading, {}, {}, {}, {},
					sessions = loaded, tripScroll = scroll,
				)
			}
		}
		composeTestRule.waitForIdle()
		scroll.anchor shouldBe null
		composeTestRule.onNode(hasScrollToIndexAction()).performScrollToKey(1L)
	}

	@Test
	fun `delete confirmation cannot migrate to the row replacing the selected trip`() {
		val rows = MutableStateFlow(PagingData.from(denseSummaryTrips()))
		val deletes = mutableListOf<Long>()
		composeTestRule.setContent {
			val loaded = rows.collectRows()
			MaterialTheme(colorScheme = lightColorScheme()) {
				StatsScreen(
					RefreshUiState.Content, AppendUiState.NotLoading, {}, {}, {}, {},
					sessions = loaded, onTripDelete = { deletes += it },
				)
			}
		}
		fun selectFirst() {
			composeTestRule.onAllNodesWithTag("stats_session_row")[0].performTouchInput { longClick() }
			composeTestRule.onNodeWithText("Delete").performClick()
			composeTestRule.onNodeWithText("Delete trip?").assertIsDisplayed()
		}
		selectFirst()
		composeTestRule.runOnIdle { rows.value = PagingData.from(denseSummaryTrips().drop(1)) }
		composeTestRule.waitForIdle()
		composeTestRule.onNodeWithText("Delete trip?").assertDoesNotExist()
		deletes.isEmpty() shouldBe true
		selectFirst()
		composeTestRule.onNodeWithText("Delete").performClick()
		deletes shouldBe listOf(2L)
	}

	@Test
	fun `older trips cannot authorize a zero for pending Steps or damaged structural days`() {
		val today = LocalDate.now().toEpochDay()
		val steps = mutableStateOf<StepsDailyDisplay>(StepsDailyDisplay.Materializing)
		val gap = mutableStateOf(false)
		composeTestRule.setContent {
			val items = remember { flowOf(PagingData.from(denseSummaryTrips().take(2))) }.collectRows()
			MaterialTheme(colorScheme = lightColorScheme()) {
				StatsScreen(
					refreshState = RefreshUiState.Content, appendState = AppendUiState.NotLoading,
					onRetry = {}, onShowSummary = {}, onShowWeek = {}, onOpenWifi = {},
					sessions = items, weeklyStepsSummary = steps.value, incompleteWeek = gap.value,
					weeklyBars = List(7) { DayBar("Day $it", 0f, today - 6 + it) },
				)
			}
		}
		fun expectDays(text: String) {
			scrollToWeeklyStepsSummary()
			composeTestRule.onNode(hasText(text) and hasAnyAncestor(hasTestTag("stats_summary_active_days")))
				.assertIsDisplayed()
		}
		expectDays("N/A")
		composeTestRule.runOnIdle { steps.value = StepsDailyDisplay.StorageUnavailable }
		expectDays("N/A")
		composeTestRule.runOnIdle {
			gap.value = true
			steps.value = testDisplayReady((today - 6..today).map { StepsNumericDay(it, 0L) })
		}
		expectDays("N/A")
		composeTestRule.runOnIdle { gap.value = false }
		expectDays("0")
	}

	@Test
	fun `one and two trips never claim zero days while charts are pending or unavailable`() {
		val status = mutableStateOf(StructuralStatus.Pending)
		val count = mutableStateOf(1)
		val today = LocalDate.now().toEpochDay()
		val steps = mutableStateOf<StepsDailyDisplay>(StepsDailyDisplay.Materializing)
		composeTestRule.setContent {
			val sessions = remember(count.value) {
				flowOf(PagingData.from(denseSummaryTrips().take(count.value)))
			}.collectRows()
			MaterialTheme(colorScheme = lightColorScheme()) {
				StatsScreen(
					refreshState = RefreshUiState.Content, appendState = AppendUiState.NotLoading,
					onRetry = {}, onShowSummary = {}, onShowWeek = {}, onOpenWifi = {},
					structuralStatus = status.value, sessions = sessions, weeklyStepsSummary = steps.value,
					weeklyBars = if (status.value == StructuralStatus.Ready) {
						listOf(DayBar("Today", 42f, epochDay = today, sessionCount = count.value))
					} else { emptyList() },
				)
			}
		}
		for (size in 1..2) {
			composeTestRule.runOnIdle { count.value = size }
			for (state in listOf(StructuralStatus.Pending, StructuralStatus.Unavailable)) {
				composeTestRule.runOnIdle { status.value = state }
				scrollToWeeklyStepsSummary()
				composeTestRule.onNode(hasText("N/A") and hasAnyAncestor(hasTestTag("stats_summary_active_days")))
					.assertIsDisplayed()
				composeTestRule.onNode(hasText("0") and hasAnyAncestor(hasTestTag("stats_summary_active_days")))
					.assertDoesNotExist()
			}
			composeTestRule.runOnIdle { steps.value = testDisplayUnavailable(StepsNumericUnverifiableReason.NOT_CAPTURED) }
		}
		composeTestRule.runOnIdle { status.value = StructuralStatus.Ready }
		scrollToWeeklyStepsSummary()
		composeTestRule.onNode(hasText("≥ 1") and hasAnyAncestor(hasTestTag("stats_summary_active_days")))
			.assertIsDisplayed()
	}

	@Test
	fun `structural failure leaves paging retry reports History and qualified Steps independent`() {
		val refresh = mutableStateOf<RefreshUiState>(RefreshUiState.Error)
		val status = mutableStateOf(StructuralStatus.Unavailable)
		val steps = mutableStateOf<StepsDailyDisplay>(testDisplayReady(listOf(StepsNumericDay(LocalDate.now().toEpochDay(), 49L))))
		var chartsRetried = 0
		var pagingRetried = 0
		composeTestRule.setContent {
			MaterialTheme(colorScheme = lightColorScheme()) {
				StatsScreen(
					refreshState = refresh.value, appendState = AppendUiState.NotLoading,
					onRetry = { pagingRetried++ }, onShowSummary = {}, onShowWeek = {}, onOpenWifi = {},
					weeklyStepsSummary = steps.value, structuralStatus = status.value,
					onRetryCharts = { chartsRetried++ },
				)
			}
		}
		composeTestRule.onNodeWithText("Summary").assertHasClickAction()
		composeTestRule.onNodeWithText("History").assertHasClickAction()
		composeTestRule.onNode(hasText("49") and hasAnyAncestor(hasTestTag("stats_summary_steps")))
			.performScrollTo().assertIsDisplayed()
		composeTestRule.onNode(hasScrollToIndexAction()).performScrollToKey("chart_status")
		composeTestRule.onNodeWithTag("stats_retry_charts")
			.performScrollTo().assertIsDisplayed().performClick()
		chartsRetried shouldBe 1
		pagingRetried shouldBe 0
		composeTestRule.onNode(hasScrollToIndexAction()).performScrollToKey("sessions_error")
		composeTestRule.onNodeWithTag("stats_retry_sessions")
			.performScrollTo().assertIsDisplayed().performClick()
		pagingRetried shouldBe 1
		chartsRetried shouldBe 1
		composeTestRule.runOnIdle {
			refresh.value = RefreshUiState.Empty
			steps.value = testDisplayUnavailable(StepsNumericUnverifiableReason.NOT_CAPTURED)
		}
		for (state in listOf(StructuralStatus.Unavailable, StructuralStatus.Pending)) {
			composeTestRule.runOnIdle { status.value = state }
			composeTestRule.onNode(hasScrollToIndexAction()).performScrollToKey("chart_status")
			composeTestRule.onNodeWithTag("stats_retry_charts").performScrollTo().assertHasClickAction()
			composeTestRule.onNodeWithText("Start Tracking").assertDoesNotExist()
			composeTestRule.onNodeWithText("Loading sessions…").assertDoesNotExist()
		}
		composeTestRule.runOnIdle { status.value = StructuralStatus.Ready }
		composeTestRule.onNode(hasScrollToIndexAction()).performScrollToKey("empty_collection")
		composeTestRule.onNodeWithText("Start Tracking").performScrollTo().assertHasClickAction()
	}

	@Test
	fun `empty prompt requires a known selection and successful unfiltered paging`() {
		val selectionKnown = mutableStateOf(false)
		val filter = mutableStateOf<String?>("January")
		val append = mutableStateOf<AppendUiState>(AppendUiState.Error)
		composeTestRule.setContent {
			MaterialTheme(colorScheme = lightColorScheme()) {
				StatsScreen(
					refreshState = RefreshUiState.Empty, appendState = append.value,
					onRetry = {}, onShowSummary = {}, onShowWeek = {}, onOpenWifi = {},
					stepsSelectionKnown = selectionKnown.value, activeDateFilterLabel = filter.value,
					weeklyStepsSummary = testDisplayUnavailable(StepsNumericUnverifiableReason.NOT_CAPTURED),
				)
			}
		}
		composeTestRule.onNodeWithText("Start Tracking").assertDoesNotExist()
		composeTestRule.runOnIdle { append.value = AppendUiState.NotLoading }
		composeTestRule.onNodeWithText("Start Tracking").assertDoesNotExist()
		composeTestRule.runOnIdle { selectionKnown.value = true }
		composeTestRule.onNodeWithText("Start Tracking").assertDoesNotExist()
		composeTestRule.runOnIdle { filter.value = null }
		composeTestRule.onNodeWithText("Start Tracking").performScrollTo().assertHasClickAction()
	}

	// ─── Active filter label ─────────────────────────────────────────────

	@Test
	fun `three sessions preserve saved all-day Steps when Steps is off`() {
		val today = LocalDate.now().toEpochDay()
		val largeCount = Int.MAX_VALUE.toLong() + 8L
		val summaries = MutableStateFlow<StepsDailyDisplay>(
			testDisplayReady(List(7) { index ->
				StepsNumericDay(today - 6L + index, if (index == 6) {
					largeCount
				} else {
					0L
				})
			}),
		)
		var openedTrip: Long? = null
		var historyOpened = false
		var loadedSessionCount = 0
		composeTestRule.setContent {
			MaterialTheme(colorScheme = lightColorScheme()) {
				DenseStepsStatistics(
					summaries = summaries,
					stepsSelection = remember { MutableStateFlow(false) },
					onTripClick = { openedTrip = it },
					onNavigateToHistory = { historyOpened = true },
					onSessionCount = { loadedSessionCount = it },
					weeklyBars = List(7) { index ->
						DayBar("Day $index", distanceM = 0f, epochDay = today - 6L + index)
					},
				)
			}
		}
		composeTestRule.waitForIdle()
		summaries.subscriptionCount.value shouldBe 1
		loadedSessionCount shouldBe 3
		composeTestRule.onNodeWithTag("stats_summary_steps").assertIsDisplayed()
		composeTestRule.onNode(hasScrollToIndexAction())
			.performScrollToNode(hasTestTag("stats_session_row"))
		composeTestRule.onAllNodesWithTag("stats_session_row")[0].performClick()
		openedTrip shouldBe 1L
		scrollToWeeklyStepsSummary()
		composeTestRule.onNode(hasText(largeCount.formatReadable()) and hasAnyAncestor(hasTestTag("stats_summary_steps")))
			.assertIsDisplayed()
		composeTestRule.onNode(hasText("1") and hasAnyAncestor(hasTestTag("stats_summary_active_days")))
			.assertIsDisplayed()
		composeTestRule.onNodeWithContentDescription("Day 0, 0").assertIsDisplayed()
		composeTestRule.onNodeWithContentDescription("Day 6, ${largeCount.formatReadable()}").assertIsDisplayed()
		composeTestRule.onNodeWithText("Distance").assertDoesNotExist()
		composeTestRule.onNodeWithText("Only 3 sessions are visible", substring = true).assertDoesNotExist()
		scrollToStatisticsHeader()
		composeTestRule.onNodeWithText("History").performScrollTo().performClick()
		historyOpened shouldBe true
	}

	@Test
	fun `saved Steps appears before a long session history without scrolling`() {
		val today = LocalDate.now().toEpochDay()
		val summaries = MutableStateFlow<StepsDailyDisplay>(
			testDisplayReady(listOf(StepsNumericDay(today, 123L))),
		)
		val trips = List(50) { index -> sparseSummaryTrip().copy(id = index.toLong() + 1L) }
		var loadedSessionCount = 0
		composeTestRule.setContent {
			MaterialTheme(colorScheme = lightColorScheme()) {
				DenseStepsStatistics(
					summaries = summaries,
					stepsSelection = remember { MutableStateFlow(false) },
					sessionPages = remember { MutableStateFlow(PagingData.from(trips)) },
					onSessionCount = { loadedSessionCount = it },
				)
			}
		}
		composeTestRule.waitForIdle()
		loadedSessionCount shouldBe 50
		composeTestRule.onNodeWithTag("stats_summary_steps").assertIsDisplayed()
		composeTestRule.onNode(hasText("123") and hasAnyAncestor(hasTestTag("stats_summary_steps")))
			.assertIsDisplayed()
		composeTestRule.onNodeWithText("History").performScrollTo().assertIsDisplayed()
		summaries.subscriptionCount.value shouldBe 1
	}

	@Test
	fun `selected Steps keeps waiting and incomplete states alongside three sessions`() {
		val summaries = MutableStateFlow<StepsDailyDisplay>(
			testDisplayUnavailable(StepsNumericUnverifiableReason.NOT_CAPTURED),
		)
		val selected = MutableStateFlow(true)
		composeTestRule.setContent {
			MaterialTheme(colorScheme = lightColorScheme()) {
				DenseStepsStatistics(summaries = summaries, stepsSelection = selected)
			}
		}
		val states = listOf(
			testDisplayUnavailable(StepsNumericUnverifiableReason.NOT_CAPTURED) to "Not captured",
			StepsDailyDisplay.Materializing to "—",
			StepsDailyDisplay.Snapshot(1L, listOf(StepsDailyDisplayDay(LocalDate.now().toEpochDay(),
				StepsDailyDisplayValue.Materializing))) to "—",
			testDisplayUnavailable(StepsNumericUnverifiableReason.PARTIAL_CAPTURE) to "Incomplete",
			testDisplayUnavailable(StepsNumericUnverifiableReason.SOURCE_EVIDENCE_UNAVAILABLE) to "Unavailable",
			testDisplayUnavailable(StepsNumericUnverifiableReason.CALENDAR_AUTHORITY_UNAVAILABLE) to "Unavailable",
			testDisplayUnavailable(StepsNumericUnverifiableReason.STORAGE_UNAVAILABLE) to "Unavailable",
		)
		states.forEach { (state, label) ->
			composeTestRule.runOnIdle { summaries.value = state }
			composeTestRule.waitForIdle()
			scrollToWeeklyStepsSummary()
			composeTestRule.onNode(hasText(label) and hasAnyAncestor(hasTestTag("stats_summary_steps")))
				.assertIsDisplayed()
			if (state is StepsDailyDisplay.Snapshot) {
				val day = state.days.last().epochDay
				val dayLabel = LocalDate.ofEpochDay(day).format(java.time.format.DateTimeFormatter.ofPattern("EEE"))
				composeTestRule.onNodeWithContentDescription("$dayLabel, $label").assertIsDisplayed()
			}
			composeTestRule.onNode(hasText("0") and hasAnyAncestor(hasTestTag("stats_summary_steps")))
				.assertDoesNotExist()
			composeTestRule.onNode(hasText("N/A") and hasAnyAncestor(hasTestTag("stats_summary_active_days")))
				.assertIsDisplayed()
			composeTestRule.onNodeWithText("Distance").assertDoesNotExist()
			scrollToStatisticsHeader()
			composeTestRule.onNodeWithText("History").assertHasClickAction()
		}
		summaries.subscriptionCount.value shouldBe 1
	}

	@Test
	fun `saved incomplete Steps stays visible after switching Steps off with three sessions`() {
		val summaries = MutableStateFlow<StepsDailyDisplay>(
			testDisplayUnavailable(StepsNumericUnverifiableReason.PARTIAL_CAPTURE),
		)
		val selected = MutableStateFlow(true)
		composeTestRule.setContent {
			MaterialTheme(colorScheme = lightColorScheme()) {
				DenseStepsStatistics(summaries = summaries, stepsSelection = selected)
			}
		}
		composeTestRule.waitForIdle()
		composeTestRule.runOnIdle { selected.value = false }
		composeTestRule.waitForIdle()
		scrollToWeeklyStepsSummary()
		composeTestRule.onNode(hasText("Incomplete") and hasAnyAncestor(hasTestTag("stats_summary_steps")))
			.assertIsDisplayed()
		composeTestRule.onNode(hasText("0") and hasAnyAncestor(hasTestTag("stats_summary_steps")))
			.assertDoesNotExist()
		scrollToStatisticsHeader()
		composeTestRule.onNodeWithText("History").assertHasClickAction()
		summaries.subscriptionCount.value shouldBe 1
	}

	@Test
	fun `off Steps without saved coverage does not add a weekly card to three sessions`() {
		val summaries = MutableStateFlow<StepsDailyDisplay>(
			testDisplayUnavailable(StepsNumericUnverifiableReason.NOT_CAPTURED),
		)
		val selected = MutableStateFlow(false)
		var historyOpened = false
		var loadedSessionCount = 0
		composeTestRule.setContent {
			MaterialTheme(colorScheme = lightColorScheme()) {
				DenseStepsStatistics(
					summaries = summaries,
					stepsSelection = selected,
					onNavigateToHistory = { historyOpened = true },
					onSessionCount = { loadedSessionCount = it },
				)
			}
		}
		listOf(
			testDisplayUnavailable(StepsNumericUnverifiableReason.NOT_CAPTURED),
			StepsDailyDisplay.Materializing,
			testDisplayUnavailable(StepsNumericUnverifiableReason.STORAGE_UNAVAILABLE),
			testDisplayUnavailable(StepsNumericUnverifiableReason.CALENDAR_AUTHORITY_UNAVAILABLE),
			testDisplayUnavailable(StepsNumericUnverifiableReason.SOURCE_EVIDENCE_UNAVAILABLE),
		).forEach { state ->
			composeTestRule.runOnIdle { summaries.value = state }
			composeTestRule.waitForIdle()
			composeTestRule.onNodeWithTag("stats_sparse_summary").assertDoesNotExist()
			loadedSessionCount shouldBe 3
			composeTestRule.onAllNodesWithTag("stats_session_row")[0].assertIsDisplayed()
		}
		composeTestRule.onNodeWithText("History").performScrollTo().performClick()
		historyOpened shouldBe true
		summaries.subscriptionCount.value shouldBe 1
	}

	@Test
	fun `loading a third session cannot unsubscribe saved Steps or block later count updates`() {
		val today = LocalDate.now().toEpochDay()
		val summaries = MutableStateFlow<StepsDailyDisplay>(
			testDisplayReady(listOf(StepsNumericDay(today, 61L))),
		)
		val sessions = MutableStateFlow(PagingData.from(denseSummaryTrips().take(2)))
		var loadedSessionCount = 0
		composeTestRule.setContent {
			MaterialTheme(colorScheme = lightColorScheme()) {
				DenseStepsStatistics(
					summaries = summaries,
					stepsSelection = remember { MutableStateFlow(false) },
					sessionPages = sessions,
					onSessionCount = { loadedSessionCount = it },
				)
			}
		}
		composeTestRule.waitForIdle()
		loadedSessionCount shouldBe 2
		scrollToWeeklyStepsSummary()
		composeTestRule.onNode(hasText("61") and hasAnyAncestor(hasTestTag("stats_summary_steps")))
			.assertIsDisplayed()
		composeTestRule.runOnIdle { sessions.value = PagingData.from(denseSummaryTrips()) }
		composeTestRule.waitForIdle()
		loadedSessionCount shouldBe 3
		summaries.subscriptionCount.value shouldBe 1
		composeTestRule.runOnIdle {
			summaries.value = testDisplayReady(listOf(StepsNumericDay(today, 77L)))
		}
		composeTestRule.waitForIdle()
		scrollToWeeklyStepsSummary()
		composeTestRule.onNode(hasText("77") and hasAnyAncestor(hasTestTag("stats_summary_steps")))
			.assertIsDisplayed()
		composeTestRule.onNode(hasText("61") and hasAnyAncestor(hasTestTag("stats_summary_steps")))
			.assertDoesNotExist()
		composeTestRule.onNodeWithText("Distance").assertDoesNotExist()
		scrollToStatisticsHeader()
		composeTestRule.onNodeWithText("History").assertHasClickAction()
		summaries.subscriptionCount.value shouldBe 1
	}

	@Test
	fun `content state with active date filter shows filter label with correct text`() {
		composeTestRule.setContent {
			MaterialTheme(colorScheme = lightColorScheme()) {
				StatsScreen(
					refreshState = RefreshUiState.Content,
					appendState = AppendUiState.NotLoading,
					onRetry = {},
					onShowSummary = {},
					onShowWeek = {},
					onOpenWifi = {},
					activeDateFilterLabel = "Jan 1 – Jan 31",
				)
			}
		}
		composeTestRule.onNodeWithText("Jan 1 – Jan 31").assertIsDisplayed()
	}

	@Test
	fun `content state with different date filter shows correct label`() {
		composeTestRule.setContent {
			MaterialTheme(colorScheme = lightColorScheme()) {
				StatsScreen(
					refreshState = RefreshUiState.Content,
					appendState = AppendUiState.NotLoading,
					onRetry = {},
					onShowSummary = {},
					onShowWeek = {},
					onOpenWifi = {},
					activeDateFilterLabel = "Mar 15 – Apr 15",
				)
			}
		}
		composeTestRule.onNodeWithText("Mar 15 – Apr 15").assertIsDisplayed()
	}

	@Composable
	private fun SessionlessStepsStatistics(
		summaries: StateFlow<StepsDailyDisplay>,
		weeklyBars: List<DayBar> = emptyList(),
		stepsSelected: Boolean = false,
		refreshState: RefreshUiState = RefreshUiState.Empty,
		status: StructuralStatus = StructuralStatus.Ready,
		onRetry: () -> Unit = {},
		onShowSummary: () -> Unit = {},
		onNavigateToHistory: () -> Unit = {},
		onStartTracking: () -> Unit = {},
	) {
		val sessions = remember { flowOf(PagingData.empty<Trip>()) }.collectRows()
		val summary = summaries.collectAsStateWithLifecycle().value
		StatsScreen(
			refreshState = refreshState,
			structuralStatus = status,
			appendState = AppendUiState.NotLoading,
			onRetry = onRetry,
			onShowSummary = onShowSummary,
			onShowWeek = {},
			onOpenWifi = {},
			onNavigateToHistory = onNavigateToHistory,
			onStartTracking = onStartTracking,
			sessions = sessions,
			weeklyBars = weeklyBars,
			weeklyStepsSummary = summary,
			stepsSelected = stepsSelected,
		)
	}

	@Composable
	private fun DenseStepsStatistics(
		summaries: StateFlow<StepsDailyDisplay>,
		stepsSelection: StateFlow<Boolean>,
		weeklyBars: List<DayBar> = emptyList(),
		sessionPages: StateFlow<PagingData<Trip>> = remember {
			MutableStateFlow(PagingData.from(denseSummaryTrips()))
		},
		onTripClick: (Long) -> Unit = {},
		onNavigateToHistory: () -> Unit = {},
		onSessionCount: (Int) -> Unit = {},
	) {
		val sessions = sessionPages.collectRows()
		onSessionCount(sessions.itemCount)
		val selected = stepsSelection.collectAsStateWithLifecycle().value
		val summary = summaries.collectAsStateWithLifecycle().value
		StatsScreen(
			refreshState = RefreshUiState.Content,
			appendState = AppendUiState.NotLoading,
			onRetry = {},
			onShowSummary = {},
			onShowWeek = {},
			onOpenWifi = {},
			onTripClick = onTripClick,
			onNavigateToHistory = onNavigateToHistory,
			sessions = sessions,
			weeklyBars = weeklyBars,
			weeklyStepsSummary = summary,
			stepsSelected = selected,
		)
	}

	private fun denseSummaryTrips() = List(3) { index ->
		sparseSummaryTrip().copy(id = index.toLong() + 1L)
	}

	private fun scrollToWeeklyStepsSummary() {
		composeTestRule.onNode(hasScrollToIndexAction())
			.performScrollToNode(hasTestTag("stats_summary_steps"))
	}

	private fun scrollToStatisticsHeader() {
		composeTestRule.onNode(hasScrollToIndexAction()).performScrollToIndex(0)
	}

	@Composable
	private fun StatsScreenWithSingleSession(
		trip: Trip,
		weeklyBars: List<DayBar>,
		weeklyStepsSummary: StepsDailyDisplay = testDisplayUnavailable(
			StepsNumericUnverifiableReason.NOT_CAPTURED,
		),
		stepsSelected: Boolean = false,
	) {
		val sessions = remember(trip) { flowOf(PagingData.from(listOf(trip))) }.collectRows()
		StatsScreen(
			refreshState = RefreshUiState.Content,
			appendState = AppendUiState.NotLoading,
			onRetry = {},
			onShowSummary = {},
			onShowWeek = {},
			onOpenWifi = {},
			sessions = sessions,
			weeklyBars = weeklyBars,
			weeklyStepsSummary = weeklyStepsSummary,
			stepsSelected = stepsSelected,
		)
	}

	@Composable
	private fun kotlinx.coroutines.flow.Flow<PagingData<Trip>>.collectRows() =
		remember(this) { map { data -> data.map { StatsRow(it) } } }.collectAsLazyPagingItems()

	private fun sparseSummaryTrip() = Trip(
		id = 1L,
		startTimeMs = System.currentTimeMillis() - 57_000L,
		endTimeMs = System.currentTimeMillis(),
		distanceM = 0f,
		steps = 0,
		primaryActivity = null,
		activityConfidence = null,
		sampleCount = 0,
		source = SegmentSource.USER_CREATED,
		createdAt = System.currentTimeMillis(),
	)

	private class TestLifecycleOwner : LifecycleOwner {
		private val registry = LifecycleRegistry(this)
		override val lifecycle: Lifecycle = registry

		fun moveTo(event: Lifecycle.Event) {
			registry.handleLifecycleEvent(event)
		}
	}

}

private fun testDisplayReady(days: List<com.adsamcik.tracker.stats.api.repository.StepsNumericDay>) =
	StepsDailyDisplay.Snapshot(1L, days.map { StepsDailyDisplayDay(it.epochDay, StepsDailyDisplayValue.Complete(it.steps)) })

private fun testDisplayUnavailable(reason: com.adsamcik.tracker.stats.api.repository.StepsNumericUnverifiableReason) =
	StepsDailyDisplay.Snapshot(1L, List(7) { index ->
		StepsDailyDisplayDay(LocalDate.now().toEpochDay() - 6L + index, StepsDailyDisplayValue.Unavailable(reason))
	})
