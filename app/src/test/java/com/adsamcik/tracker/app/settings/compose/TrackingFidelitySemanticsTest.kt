package com.adsamcik.tracker.app.settings.compose

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performScrollToNode
import com.adsamcik.tracker.app.settings.tracking.TrackingSettingsContent
import com.adsamcik.tracker.app.settings.tracking.SourceDetailLabel
import com.adsamcik.tracker.app.onboarding.ui.steps.HowToTrackStep
import com.adsamcik.tracker.app.settings.tracking.detailChoices
import com.adsamcik.tracker.app.settings.tracking.inheritingSources
import com.adsamcik.tracker.app.settings.tracking.needsPreviewAttention
import com.adsamcik.tracker.app.settings.tracking.radioDefault
import com.adsamcik.tracker.app.settings.tracking.showRecordingDetail
import com.adsamcik.tracker.shared.preferences.tracking.SourcePolicyRevisionReconciliationDebt
import com.adsamcik.tracker.shared.preferences.tracking.SourcePolicyRevisionReconciliationFailure
import com.adsamcik.tracker.shared.preferences.tracking.TrackingParamsState
import com.adsamcik.tracker.tracker.source.coordinator.SemanticAcquisitionPlanFactory
import com.adsamcik.tracker.tracker.source.coordinator.SourcePlanEnvironment
import com.adsamcik.tracker.tracker.source.model.LocationBackend
import com.adsamcik.tracker.tracker.source.model.StepsPlan
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import com.adsamcik.tracker.app.settings.TrackingSettingsUiState
import com.adsamcik.tracker.app.settings.tracking.EffectiveTrackingStatusCard
import com.adsamcik.tracker.app.settings.tracking.SourceBalanceOverrideItem
import com.adsamcik.tracker.app.settings.tracking.SourceBalanceSettingsItem
import com.adsamcik.tracker.shared.preferences.tracking.SourceBalanceOverrides
import com.adsamcik.tracker.shared.preferences.tracking.SourceCollectionFrequency
import com.adsamcik.tracker.shared.preferences.tracking.TrackingSourceComponent
import com.adsamcik.tracker.shared.utils.style.compose.AppTheme
import com.adsamcik.tracker.tracker.source.coordinator.EffectiveSourceState
import com.adsamcik.tracker.tracker.source.coordinator.EffectiveSourceStatus
import com.adsamcik.tracker.tracker.source.model.SourceKind
import io.kotest.matchers.shouldBe
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TrackingFidelitySemanticsTest {
    @get:Rule val compose = createComposeRule()

    private val saved = TrackingSettingsUiState(
        sourcePolicyAvailable = true, sourcePolicyRevision = 3L, isLoaded = true,
        balanceProfileVersion = 1, overallBalanceLevel = 1, locationProfileVersion = 1, locationBalanceLevel = 1,
    )

    @Test
    @Config(qualifiers = "de-rDE-w320dp-h640dp-port")
    fun collapsedDetailNamesTheFixedRouteAndKeepsDormantStepsSeparate() {
        val state = saved.copy(
            overallBalanceLevel = 5, sourceBalanceOverrides = SourceBalanceOverrides(location = 1),
            activityEnabled = true, stepsEnabled = false, ambientStepsEnabled = false,
            wifiEnabled = false, barometerEnabled = false, trackingTurnedOff = true,
        )
        var choice: Pair<TrackingSourceComponent, Int?>? = null
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f)) {
                AppTheme {
                    TrackingSettingsContent(
                        uiState = state,
                        onSourceBalanceSelected = { source, level -> choice = source to level },
                        onStepsEnabledChanged = { error("Unexpected Steps change") },
                        onResumeTracking = { error("Unexpected resume") },
                    )
                }
            }
        }
        val list = compose.onNodeWithTag("trackingSettingsList")
        list.performScrollToNode(hasTestTag("trackingBalance"))
        compose.onNodeWithTag("trackingBalance").assert(hasText("Höchste Detailstufe"))
        list.performScrollToNode(hasTestTag("sourceDetailToggle"))
        val toggle = compose.onNodeWithTag("sourceDetailToggle")
        toggle.assert(hasText("Standort · Überblick")).assertHasClickAction().assertHeightIsAtLeast(48.dp)
        val nestedClick = hasAnyAncestor(hasTestTag("sourceDetailToggle")) and hasClickAction()
        compose.onAllNodes(nestedClick, useUnmergedTree = true).assertCountEquals(0)
        toggle.assert(hasText("Schrittzahl", substring = true).not()).performClick()
        toggle.assert(hasText("Standort · Überblick").not())
        list.performScrollToNode(hasTestTag("stepHistoryDetail"))
        compose.onNodeWithTag("stepHistoryDetail").assert(hasText("Schrittzahl · Wenn aktiviert")).performClick()
        compose.onNodeWithTag("stepHistoryDetail-inherit").performScrollTo().assertIsSelected().performClick()
        choice shouldBe null
        compose.onNodeWithTag("stepHistoryDetail").performClick()
        compose.onNodeWithTag("stepHistoryDetail-2").performScrollTo().performClick()
        choice shouldBe (TrackingSourceComponent.STEPS to 2)
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp-port")
    fun allSourcesOffStillAllowsPreparingAStepPreference() {
        val state = stepsOnly.copy(stepsEnabled = false, ambientStepsEnabled = false, trackingTurnedOff = true)
        val choices = mutableListOf<Pair<TrackingSourceComponent, Int?>>()
        compose.setContent {
            AppTheme {
                TrackingSettingsContent(
                    uiState = state,
                    onSourceBalanceSelected = { source, level -> choices += source to level },
                    onBalanceSelected = { error("Unexpected profile adoption") },
                    onStepsEnabledChanged = { error("Unexpected Steps change") },
                    onResumeTracking = { error("Unexpected resume") },
                )
            }
        }

        val list = compose.onNodeWithTag("trackingSettingsList")
        list.performScrollToNode(hasTestTag("sourceDetailToggle"))
        compose.onNodeWithTag("trackingBalance").assertDoesNotExist()
        compose.onNodeWithTag("stepHistoryDetail").assertDoesNotExist()
        compose.onNodeWithTag("sourceDetailToggle").assertHasClickAction().performClick()

        list.performScrollToNode(hasTestTag("stepHistoryDetail"))
        val steps = compose.onNodeWithTag("stepHistoryDetail")
        steps.assert(hasText("Step count · When enabled")).assertHeightIsAtLeast(48.dp).performClick()
        compose.onNodeWithTag("stepHistoryDetail-inherit").performScrollTo().assertIsSelected().performClick()
        choices shouldBe emptyList()
        steps.performClick()
        compose.onNodeWithTag("stepHistoryDetail-2").performScrollTo().performClick()
        choices shouldBe listOf(TrackingSourceComponent.STEPS to 2)
    }

    @Test
    fun summaryKeepsEqualFixedLevelsDistinctFromInheritance() {
        val ui = mutableStateOf(saved.copy(sourceBalanceOverrides = SourceBalanceOverrides(location = 1)))
        compose.setContent { AppTheme { SourceDetailLabel(ui.value, false, "Show details") } }
        compose.onNodeWithText("Location · Overview").assertIsDisplayed()
        compose.runOnIdle { ui.value = saved }
        compose.onNodeWithText("Location · Overview").assertDoesNotExist()
        compose.onNodeWithText("Step count · Overview").assertDoesNotExist()
        compose.runOnIdle { ui.value = stepsOnly }
        compose.onNodeWithText("Step count · Overview").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w412dp-h892dp-port")
    fun previewOnlyNamesLimitedOrUnavailableSourcesWhileSaved() {
        val limited = EffectiveSourceStatus(
            SourceKind.LOCATION, null, SourceCollectionFrequency.BALANCED, "HIGH_ACCURACY", "PASSIVE",
            EffectiveSourceState.DEGRADED, emptySet(), null, null,
        )
        val blocked = limited.copy(source = SourceKind.WIFI, state = EffectiveSourceState.BLOCKED)
        val stale = limited.copy(source = SourceKind.STEPS, desiredRevision = 7L, appliedRevision = 7L)
        val ui = mutableStateOf(saved.copy(sourceStatuses = listOf(limited, blocked, stale).associateBy { it.source }))
        compose.setContent { AppTheme { EffectiveTrackingStatusCard(ui.value) } }
        compose.onNodeWithText("Saved requests", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Location · May be limited").assertIsDisplayed()
        compose.onNodeWithText("Direct step counter", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Unavailable", substring = true).assertIsDisplayed()
        compose.runOnIdle { ui.value = ui.value.copy(settingsEditPending = true) }
        compose.onNodeWithText("Saved requests", substring = true).assertDoesNotExist()
        compose.onNodeWithText("May be limited", substring = true).assertDoesNotExist()
        compose.runOnIdle { ui.value = ui.value.copy(settingsEditPending = false, settingsSaveFailed = true) }
        compose.onNodeWithText("Saved requests", substring = true).assertDoesNotExist()
        compose.runOnIdle { ui.value = ui.value.copy(settingsSaveFailed = false) }
        compose.onNodeWithText("Location · May be limited").assertIsDisplayed()
    }

    @Test
    fun sameOverallChoiceAndStoredStepDetailDoNotWrite() {
        val state = saved.copy(sourceBalanceOverrides = SourceBalanceOverrides(steps = 4))
        var writes = 0
        compose.setContent {
            AppTheme {
                Column {
                    SourceBalanceSettingsItem(state) { writes++ }
                    SourceBalanceOverrideItem(TrackingSourceComponent.STEPS, state) { _, _ -> writes++ }
                }
            }
        }
        compose.onNodeWithTag("trackingBalance").performClick()
        compose.onNodeWithTag("trackingBalance-1").performScrollTo().assertIsSelected().performClick()
        compose.onNodeWithTag("stepHistoryDetail").performClick()
        compose.onNodeWithTag("stepHistoryDetail-4").performScrollTo().assertIsSelected().performClick()
        writes shouldBe 0
    }

    private val stepsOnly = saved.copy(
        locationEnabled = false, activityEnabled = false, barometerEnabled = false,
        cellEnabled = false, wifiEnabled = false, stepsEnabled = true,
    )

    @Test
    fun stepsOnlyHasNoAccuracyScaleAndKeepsAnExplicitReset() {
        val state = stepsOnly.copy(sourceBalanceOverrides = SourceBalanceOverrides(steps = 2))
        var reset = false
        compose.setContent {
            AppTheme {
                Column {
                    SourceBalanceSettingsItem(state) { error("Unexpected write") }
                    SourceBalanceOverrideItem(TrackingSourceComponent.STEPS, state) { source, level ->
                        reset = source == TrackingSourceComponent.STEPS && level == null
                    }
                }
            }
        }
        compose.onNodeWithTag("trackingBalance").assertDoesNotExist()
        compose.onNodeWithTag("sourceBalance-STEPS").assertDoesNotExist()
        compose.onNodeWithTag("stepHistoryDetail").performClick()
        compose.onNodeWithText("preference for step updates", substring = true).assertIsDisplayed()
        compose.onNodeWithTag("stepHistoryDetail-2").performScrollTo().assertIsSelected()
        compose.onNodeWithTag("stepHistoryDetail-inherit").performScrollTo().performClick()
        reset shouldBe true
    }

    @Test
    fun defaultGroupsOnlyInheritedRadioSourcesAndPreservesSelection() {
        val state = stepsOnly.copy(
            wifiEnabled = true, cellEnabled = true, locationEnabled = true, stepsEnabled = false,
            sourceBalanceOverrides = SourceBalanceOverrides(location = 4),
        )
        var writes = 0
        compose.setContent {
            AppTheme {
                Column {
                    SourceBalanceSettingsItem(state) { writes++ }
                    SourceBalanceOverrideItem(TrackingSourceComponent.CELL, state) { _, _ -> writes++ }
                }
            }
        }
        compose.onNodeWithTag("trackingBalance").performClick()
        compose.onNodeWithTag("trackingBalance-2").assertDoesNotExist()
        compose.onNodeWithTag("trackingBalance-3").assertDoesNotExist()
        compose.onNodeWithTag("trackingBalance-4").performScrollTo().assertHasClickAction()
        compose.onNodeWithTag("trackingBalance-5").performScrollTo().assertHasClickAction()
        compose.onNodeWithTag("trackingBalance-1").performScrollTo().assertIsSelected().performClick()
        compose.onNodeWithTag("sourceBalance-CELL").performClick()
        compose.onNodeWithTag("sourceBalance-CELL-inherit").performScrollTo().assertIsSelected().performClick()
        writes shouldBe 0
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp-port")
    fun compactScreenKeepsDormantRadioPreferenceAndSeparatesStepHistory() {
        var writes = 0
        val state = saved.copy(wifiEnabled = false, sourceBalanceOverrides = SourceBalanceOverrides(wifi = 2))
        compose.setContent {
            AppTheme {
                Column {
                    SourceBalanceOverrideItem(TrackingSourceComponent.STEPS, state) { _, _ -> writes++ }
                    SourceBalanceOverrideItem(TrackingSourceComponent.WIFI, state) { _, _ -> writes++ }
                }
            }
        }
        compose.onNodeWithTag("sourceBalance-STEPS").assertDoesNotExist()
        compose.onNodeWithTag("stepHistoryDetail").assertHasClickAction()
        compose.onNodeWithTag("sourceBalance-WIFI").performClick()
        compose.onNodeWithTag("sourceBalance-WIFI-1").assertDoesNotExist()
        compose.onNodeWithTag("sourceBalance-WIFI-3").assertDoesNotExist()
        compose.onNodeWithTag("sourceBalance-WIFI-2").performScrollTo().assertIsSelected().performClick()
        writes shouldBe 0
    }

    @Test
    @Config(qualifiers = "de-rDE-w320dp-h640dp-port")
    fun translatedDefaultAndSelectedValueAreReadableWithoutAWritingAction() {
        compose.setContent { AppTheme { SourceBalanceSettingsItem(saved) { error("Unexpected write") } } }
        compose.onNodeWithText("Aufzeichnungsdetails").assertHasClickAction().performClick()
        compose.onNodeWithTag("trackingBalance-1").performScrollTo().assertIsSelected().performClick()
        compose.onNodeWithText("Überblick").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp-port")
    fun twiceNormalTextKeepsAllRadioChoicesReachableWithOneClickTargetPerRow() {
        var chosen = 0
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f)) {
                AppTheme { SourceBalanceSettingsItem(saved) { chosen = it } }
            }
        }
        compose.onNodeWithTag("trackingBalance").performClick()
        val radio = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)
        for (level in 1..5) {
            val row = compose.onNodeWithTag("trackingBalance-$level").performScrollTo()
            row.assertIsDisplayed().assert(radio).assertHasClickAction().assertHeightIsAtLeast(48.dp)
            val tag = hasTestTag("trackingBalance-$level")
            compose.onAllNodes(tag and hasClickAction(), useUnmergedTree = true).assertCountEquals(1)
            compose.onAllNodes(hasAnyAncestor(tag) and hasClickAction(), useUnmergedTree = true)
                .assertCountEquals(0)
            if (level == 1) {
                row.assertIsSelected()
            }
        }
        compose.onNodeWithTag("trackingBalance-5").performClick()
        chosen shouldBe 5
    }

    @Test
    fun disabledIntervalIsUnavailableAndIndependentDebtOrOffStateSuppressesPreview() {
        val floor = EffectiveSourceStatus(
            SourceKind.LOCATION, null, SourceCollectionFrequency.BALANCED, "BALANCED", "DISABLED",
            EffectiveSourceState.DEGRADED, setOf("DEMAND_FLOOR_UNSATISFIED"), null, null,
        )
        val legacy = saved.copy(
            locationProfileVersion = null, locationBalanceLevel = null,
            balanceProfileVersion = null, overallBalanceLevel = null, minTime = 121,
            sourceStatuses = mapOf(SourceKind.LOCATION to floor),
        )
        val debt = SourcePolicyRevisionReconciliationDebt(
            3L, listOf(SourcePolicyRevisionReconciliationFailure.SourcePolicyUnavailable),
        )
        val ui = mutableStateOf(legacy)
        compose.setContent { AppTheme { EffectiveTrackingStatusCard(ui.value) } }
        legacy.needsPreviewAttention shouldBe true
        compose.onNodeWithText("Location · Unavailable").assertIsDisplayed()
        compose.onNodeWithText("May be limited", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Advanced controls", substring = true).assertExists()
        listOf(
            legacy.copy(sourcePolicyReconciliationDebt = debt),
            legacy.copy(trackingTurnedOff = true),
            legacy.copy(resumeTrackingFailed = true),
            legacy.copy(turnOffTrackingFailed = true),
            legacy.copy(sourcePolicyAvailable = false, sourcePolicyRevision = null),
            legacy.copy(locationSettingsSaveFailed = true),
        ).forEach { invalid ->
            compose.runOnIdle { ui.value = invalid }
            invalid.needsPreviewAttention shouldBe false
            compose.onNodeWithText("Saved requests", substring = true).assertDoesNotExist()
        }
        compose.runOnIdle { ui.value = legacy }
        compose.onNodeWithText("Location · Unavailable").assertIsDisplayed()
        ui.value.minTime shouldBe 121
    }

    @Test
    fun allParticipationMasksPreserveSelectedLevelsAndGroupOnlyEquivalentRadioDefaults() {
        val factory = SemanticAcquisitionPlanFactory()
        val env = SourcePlanEnvironment(LocationBackend.FUSED, true, emptySet())
        val components = listOf(
            TrackingSourceComponent.LOCATION, TrackingSourceComponent.ACTIVITY, TrackingSourceComponent.STEPS,
            TrackingSourceComponent.PRESSURE, TrackingSourceComponent.WIFI, TrackingSourceComponent.CELL,
        )
        for (mask in 0..63) for (level in 1..5) {
            val state = saved.copy(
                locationEnabled = mask and 1 != 0, activityEnabled = mask and 2 != 0,
                stepsEnabled = mask and 4 != 0, barometerEnabled = mask and 8 != 0,
                wifiEnabled = mask and 16 != 0, cellEnabled = mask and 32 != 0,
                overallBalanceLevel = level, locationBalanceLevel = level,
            )
            val expected = components.filterIndexed { index, _ -> (mask and (1 shl index)) != 0 }
            state.inheritingSources.toSet() shouldBe expected.toSet()
            state.showRecordingDetail shouldBe expected.any { it != TrackingSourceComponent.STEPS }
            val radioOnly = mask != 0 && (mask and 15) == 0
            state.radioDefault shouldBe radioOnly
            detailChoices(state.radioDefault, level) shouldBe
                if (radioOnly) {
                    listOf(minOf(3, level), 4, 5)
                } else {
                    (1..5).toList()
                }
            val params = TrackingParamsState(
                sourcePolicyRevision = 3L, balanceProfileVersion = 1, overallBalanceLevel = level,
                locationProfileVersion = 1, locationBalanceLevel = level,
                locationEnabled = state.locationEnabled, activityEnabled = state.activityEnabled,
                stepsEnabled = state.stepsEnabled, barometerEnabled = state.barometerEnabled,
                wifiEnabled = state.wifiEnabled, cellEnabled = state.cellEnabled,
            )
            val plan = factory.create(params, 7L, 1L, env)
            val enabled = plan.plans.filterValues { it.enabled }.keys.map {
                TrackingSourceComponent.fromStableCode(it.stableCode)
            }
            enabled.toSet() shouldBe expected.toSet()
            if (state.stepsEnabled) {
                val steps = plan.plans.getValue(SourceKind.STEPS) as StepsPlan
                steps.maximumReportLatencyMs shouldBe 5_000L
                steps.projectionCheckpointIntervalMs shouldBe listOf(60_000L, 30_000L, 15_000L, 5_000L, 2_000L)[level - 1]
                steps.movementPolicyNeedsLowLatency shouldBe (level >= 4)
            }
        }
        detailChoices(true, null) shouldBe listOf(3, 4, 5)
        val mixed = stepsOnly.copy(wifiEnabled = true)
        mixed.radioDefault shouldBe false
        mixed.copy(sourceBalanceOverrides = SourceBalanceOverrides(steps = 1)).radioDefault shouldBe true
        mixed.copy(stepsEnabled = false, locationEnabled = true, balanceProfileVersion = null,
            overallBalanceLevel = null, locationBalanceLevel = 2).radioDefault shouldBe true
    }

    @Test
    fun firstChoiceDisclosesSpacingAndStepUpdatesBeforeAnyAdoption() {
        val state = saved.copy(
            balanceProfileVersion = null, locationProfileVersion = null,
            locationBalanceLevel = null, overallBalanceLevel = null,
        )
        compose.setContent { AppTheme { SourceBalanceSettingsItem(state) { error("Unexpected adoption") } } }
        compose.onNodeWithTag("trackingBalance").performClick()
        compose.onNodeWithText("route spacing", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("step updates more frequent", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("first three choices to Detailed", substring = true).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun wifiAndStepsExplainBothEffectsBeforeChangingTheCommonPreference() {
        val state = stepsOnly.copy(wifiEnabled = true, overallBalanceLevel = 4, locationBalanceLevel = 4)
        var choice = 0
        compose.setContent { AppTheme { SourceBalanceSettingsItem(state) { choice = it } } }
        compose.onNodeWithTag("trackingBalance").performClick()
        compose.onNodeWithText("preference for step updates", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("extra checks", substring = true).performScrollTo().assertIsDisplayed()
        (1..5).forEach { compose.onNodeWithTag("trackingBalance-$it").performScrollTo().assertHasClickAction() }
        compose.onNodeWithTag("trackingBalance-3").performScrollTo().performClick()
        choice shouldBe 3
        state.sourceBalanceOverrides.steps shouldBe null
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp-port")
    fun onboardingOriginalLabelsLastChoiceAndPinnedActionRemainReachable() {
        var choice = 0
        var continued = false
        compose.setContent {
            AppTheme {
                HowToTrackStep(autoTrackingMode = 0, onAutoTrackingModeChange = {},
                    onContinue = { continued = true }, onBalanceChange = { choice = it })
            }
        }
        compose.onNodeWithTag("setupBalance-5").performScrollTo().assertIsDisplayed()
            .assertHeightIsAtLeast(48.dp).performClick()
        compose.onNodeWithTag("setup_cta_how_to_track").assertIsDisplayed().performClick()
        choice shouldBe 5
        continued shouldBe true
    }
}
