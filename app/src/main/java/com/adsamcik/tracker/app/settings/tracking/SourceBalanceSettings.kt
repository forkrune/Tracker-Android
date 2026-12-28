package com.adsamcik.tracker.app.settings.tracking

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.adsamcik.tracker.R
import com.adsamcik.tracker.app.settings.TrackingSettingsUiState
import com.adsamcik.tracker.shared.preferences.tracking.LocationBackgroundMode
import com.adsamcik.tracker.shared.preferences.tracking.TrackingSourceComponent
import com.adsamcik.tracker.tracker.R as TrackerR

private const val BALANCED_DETAIL_LEVEL = 3
private const val DETAILED_LEVEL = 4
private const val PASSIVE_RADIO_LEVEL = 3
private const val REGULAR_RADIO_LEVEL = 4
private const val FREQUENT_RADIO_LEVEL = 5
private val detailLevels = 1..5

private val TrackingSourceComponent.isRadio: Boolean
    get() = this == TrackingSourceComponent.WIFI || this == TrackingSourceComponent.CELL

internal fun TrackingSettingsUiState.usesDetail(source: TrackingSourceComponent): Boolean = when (source) {
    TrackingSourceComponent.LOCATION -> locationEnabled ||
        (ambientLocationEnabled && locationBackgroundMode == LocationBackgroundMode.ADAPTIVE)
    TrackingSourceComponent.ACTIVITY -> activityEnabled
    TrackingSourceComponent.PRESSURE -> barometerEnabled
    TrackingSourceComponent.WIFI -> wifiEnabled
    TrackingSourceComponent.CELL -> cellEnabled
    TrackingSourceComponent.STEPS -> stepsEnabled
}

// Explicit overrides survive changes to the default, even when the corresponding source is off.
// A pre-existing standalone Location preference becomes an override on first profile adoption.
internal val TrackingSettingsUiState.inheritingSources: List<TrackingSourceComponent>
    get() = TrackingSourceComponent.entries.filter { source ->
        usesDetail(source) && sourceBalanceOverrides[source] == null &&
            !(source == TrackingSourceComponent.LOCATION && balanceProfileVersion == null &&
                locationBalanceLevel != null)
    }

// Step history alone already has its own preference. Mixed defaults must describe it too.
internal val TrackingSettingsUiState.showRecordingDetail: Boolean
    get() = inheritingSources.any { it != TrackingSourceComponent.STEPS }

internal val TrackingSettingsUiState.radioDefault: Boolean
    get() = showRecordingDetail && inheritingSources.all { it.isRadio }

/** Preserve all existing passive radio levels. Level three represents a newly chosen passive request. */
internal fun detailChoices(radio: Boolean, selected: Int?): List<Int> =
    if (radio) {
        val passive = selected?.takeIf { it in 1..PASSIVE_RADIO_LEVEL } ?: PASSIVE_RADIO_LEVEL
        listOf(passive, REGULAR_RADIO_LEVEL, FREQUENT_RADIO_LEVEL)
    } else {
        detailLevels.toList()
    }

@Composable
internal fun SourceBalanceSettingsItem(state: TrackingSettingsUiState, onSelected: (Int) -> Unit) {
    val inherited = state.inheritingSources
    if (!state.showRecordingDetail) {
        return
    }
    val radio = state.radioDefault
    DetailChooser(
        tag = "trackingBalance",
        title = stringResource(R.string.fidelity_title),
        selected = state.overallBalanceLevel,
        radio = radio,
        enabled = true,
        sharesSteps = TrackingSourceComponent.STEPS in inherited,
        includesRadio = inherited.any { it.isRadio },
        replacesSpacing = state.locationProfileVersion == null,
    ) { onSelected(requireNotNull(it)) }
}

@Composable
internal fun SourceDetailLabel(state: TrackingSettingsUiState, expanded: Boolean, action: String) {
    Column {
        Text(pairLabel(stringResource(R.string.fidelity_sources), action))
        if (!expanded) {
            // Steps can inherit even when the common chooser is absent.
            val hiddenDefault = state.overallBalanceLevel.takeUnless { state.showRecordingDetail }
            for (source in TrackingSourceComponent.entries) {
                val level = state.sourceBalanceOverrides[source] ?: hiddenDefault
                if (level != null && state.usesDetail(source)) {
                    Text(
                        pairLabel(source.sourceTitle(), detailLabel(level, source.isRadio)),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
    }
}

@Composable
internal fun SourceBalanceOverrideItem(
    source: TrackingSourceComponent,
    state: TrackingSettingsUiState,
    onSelected: (TrackingSourceComponent, Int?) -> Unit,
) {
    val overall = state.overallBalanceLevel ?: return
    val saved = state.sourceBalanceOverrides[source]
    val steps = source == TrackingSourceComponent.STEPS
    val active = state.usesDetail(source)
    val tag = if (steps) {
        "stepHistoryDetail"
    } else {
        "sourceBalance-${source.name}"
    }
    DetailChooser(
        tag = tag,
        title = source.sourceTitle(),
        selected = saved,
        radio = source.isRadio,
        enabled = active,
        steps = steps,
        overall = overall,
    ) { onSelected(source, it) }
}

@Composable
private fun DetailChooser(
    tag: String,
    title: String,
    selected: Int?,
    radio: Boolean,
    enabled: Boolean,
    overall: Int? = null,
    steps: Boolean = false,
    sharesSteps: Boolean = false,
    includesRadio: Boolean = radio,
    replacesSpacing: Boolean = false,
    onSelected: (Int?) -> Unit,
) {
    var open by remember(tag, selected, radio, overall, enabled, sharesSteps, includesRadio, replacesSpacing) {
        mutableStateOf(false)
    }
    val fallback = overall?.let { pairLabel(stringResource(R.string.fidelity_inherit), detailLabel(it, radio)) }
    val value = selected?.let { detailLabel(it, radio) } ?: fallback
        ?: stringResource(R.string.tracking_preset_custom_name)
    val name = if (enabled) {
        title
    } else {
        pairLabel(title, stringResource(R.string.fidelity_when_enabled))
    }
    DetailChooserButton(tag, name, value, overall == null) { open = true }
    if (!open) {
        return
    }
    fun pick(level: Int?) {
        open = false
        // Inheritance and a fixed override are different, even if their current requests match.
        if (selected != level) {
            onSelected(level)
        }
    }
    AlertDialog(
        onDismissRequest = { open = false },
        title = { Text(name) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                DetailChooserHints(
                    adopting = overall == null && selected == null,
                    replacesSpacing = replacesSpacing,
                    sharesSteps = sharesSteps,
                    steps = steps,
                    radio = radio,
                    includesRadio = includesRadio,
                )
                DetailChooserOptions(tag, fallback, selected, radio, ::pick)
            }
        },
        confirmButton = { TextButton(onClick = { open = false }) { Text(stringResource(android.R.string.cancel)) } },
    )
}

@Composable
private fun DetailChooserButton(tag: String, name: String, value: String, isOverall: Boolean, onClick: () -> Unit) {
    val style = if (isOverall) {
        MaterialTheme.typography.titleMedium
    } else {
        MaterialTheme.typography.bodyLarge
    }
    TextButton(onClick = onClick, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(tag)) {
        Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
            Text(name, style = style, color = MaterialTheme.colorScheme.onSurface)
            Text(value, style = MaterialTheme.typography.bodyMedium)
        }
        Icon(Icons.Default.KeyboardArrowDown, contentDescription = null)
    }
}

@Composable
private fun DetailChooserHints(
    adopting: Boolean,
    replacesSpacing: Boolean,
    sharesSteps: Boolean,
    steps: Boolean,
    radio: Boolean,
    includesRadio: Boolean,
) {
    if (adopting) {
        val disclosure = if (replacesSpacing) {
            R.string.fidelity_spacing
        } else {
            R.string.fidelity_adopt
        }
        Text(stringResource(disclosure))
    }
    if (adopting && sharesSteps) {
        Text(stringResource(R.string.fidelity_first_steps))
    } else if (steps || sharesSteps) {
        Text(stringResource(R.string.fidelity_steps))
    }
    if (!steps && !radio) {
        FidelityHint()
    }
    if (includesRadio) {
        Text(stringResource(R.string.fidelity_radio))
    }
}

@Composable
private fun DetailChooserOptions(
    tag: String,
    fallback: String?,
    selected: Int?,
    radio: Boolean,
    onSelected: (Int?) -> Unit,
) {
    Column(Modifier.selectableGroup()) {
        if (fallback != null) {
            LocationChoice(fallback, selected == null, "$tag-inherit") { onSelected(null) }
        }
        for (level in detailChoices(radio, selected)) {
            LocationChoice(detailLabel(level, radio), selected == level, "$tag-$level") { onSelected(level) }
        }
    }
}

@Composable
internal fun FidelityHint() {
    Text(stringResource(R.string.fidelity_hint, detailLabel(DETAILED_LEVEL)))
}

@Composable
internal fun TrackingSourceComponent.sourceTitle(): String = stringResource(when (this) {
    TrackingSourceComponent.LOCATION -> TrackerR.string.settings_location_enabled_title
    TrackingSourceComponent.ACTIVITY -> TrackerR.string.settings_activity_enabled_title
    TrackingSourceComponent.PRESSURE -> TrackerR.string.settings_barometer_enabled_title
    TrackingSourceComponent.STEPS -> TrackerR.string.settings_steps_enabled_title
    TrackingSourceComponent.WIFI -> TrackerR.string.settings_wifi_enabled_title
    TrackingSourceComponent.CELL -> TrackerR.string.settings_cell_enabled_title
})

@Composable
internal fun pairLabel(name: String, value: String): String =
    stringResource(R.string.fidelity_pair, name, value)

@Composable
internal fun detailLabel(level: Int, radio: Boolean = false): String = stringResource(
    if (radio) {
        when (level) {
            in 1..PASSIVE_RADIO_LEVEL -> R.string.fidelity_passive
            REGULAR_RADIO_LEVEL -> R.string.fidelity_regular
            else -> R.string.fidelity_frequent
        }
    } else {
        when (level) {
            1 -> R.string.fidelity_overview
            2 -> R.string.fidelity_main
            BALANCED_DETAIL_LEVEL -> R.string.tracking_preset_balanced_name
            DETAILED_LEVEL -> R.string.fidelity_detailed
            else -> R.string.fidelity_finest
        }
    },
)
