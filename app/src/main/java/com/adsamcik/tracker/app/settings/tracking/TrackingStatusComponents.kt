package com.adsamcik.tracker.app.settings.tracking

import android.icu.text.MeasureFormat
import android.icu.util.Measure
import android.icu.util.MeasureUnit
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.heightIn
import com.adsamcik.tracker.shared.preferences.tracking.TrackingSourceComponent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Icon
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.annotation.DrawableRes
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.dp
import com.adsamcik.tracker.R
import com.adsamcik.tracker.app.settings.TrackingSettingsUiState
import com.adsamcik.tracker.shared.preferences.tracking.SourceCollectionFrequency
import com.adsamcik.tracker.tracker.source.coordinator.EffectiveSourceState
import com.adsamcik.tracker.tracker.source.coordinator.EffectiveSourceStatus
import com.adsamcik.tracker.tracker.source.model.SourceKind
import com.adsamcik.tracker.tracker.source.model.SourceDegradedReason
import com.adsamcik.tracker.tracker.source.model.LocationMode
import com.adsamcik.tracker.tracker.api.AmbientTrackingSource
import com.adsamcik.tracker.tracker.source.model.SourcePlan
import com.adsamcik.tracker.tracker.source.model.ActivityMode
import com.adsamcik.tracker.tracker.source.model.ActivityPlan
import com.adsamcik.tracker.tracker.source.model.CellPlan
import com.adsamcik.tracker.tracker.source.model.LocationPlan
import com.adsamcik.tracker.tracker.source.model.PressurePlan
import com.adsamcik.tracker.tracker.source.model.StepsPlan
import com.adsamcik.tracker.tracker.source.model.WifiMode
import com.adsamcik.tracker.tracker.source.model.WifiPlan

internal val TrackingSettingsUiState.canDescribePreview: Boolean
    get() = isLoaded && sourcePolicyAvailable && (sourcePolicyRevision ?: 0L) > 0L &&
        !settingsEditPending && !settingsSaveFailed && !locationSettingsSaveFailed &&
        sourcePolicyReconciliationDebt == null && !turnOffTrackingInProgress && !trackingTurnedOff &&
        !turnOffTrackingFailed && !resumeTrackingInProgress && !resumeTrackingFailed

internal val TrackingSettingsUiState.needsPreviewAttention: Boolean
    get() = canDescribePreview && sourceStatuses.values.any { status ->
        val stepsReady = status.source == SourceKind.STEPS &&
            ambientSourceAvailability[AmbientTrackingSource.STEPS]?.isOperational == true
        !stepsReady && status.previewConstraint() != null
    }

private val EffectiveSourceStatus.disabledLocationFloor: Boolean
    get() = source == SourceKind.LOCATION && effectiveMode == LocationMode.DISABLED.name &&
        SourceDegradedReason.DEMAND_FLOOR_UNSATISFIED.name in reasonCodes

/** Preview constraints have no originating run. Ignore every revision-bearing result. */
internal fun EffectiveSourceStatus.previewConstraint(): Int? {
    if (desiredRevision != null || appliedRevision != null) return null
    if (disabledLocationFloor && state == EffectiveSourceState.DEGRADED) return R.string.fidelity_unavailable
    return when (state) {
        EffectiveSourceState.BLOCKED -> R.string.fidelity_unavailable
        EffectiveSourceState.DEGRADED -> R.string.fidelity_limited
        else -> null
    }
}

@Composable
internal fun EffectiveTrackingStatusCard(
	uiState: TrackingSettingsUiState,
	modifier: Modifier = Modifier,
) {
	Card(
		modifier = modifier
			.fillMaxWidth()
			.padding(horizontal = 16.dp, vertical = 8.dp)
			.testTag("effectiveTrackingStatus"),
		colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
		),
	) {
		Column(
			modifier = Modifier.padding(16.dp),
			verticalArrangement = Arrangement.spacedBy(8.dp),
		) {
            if (uiState.canDescribePreview) {
                Text(stringResource(R.string.fidelity_preview), style = MaterialTheme.typography.titleMedium)
                uiState.sourceStatuses.values.sortedBy { it.source.ordinal }.forEach { status ->
                    val message = status.previewConstraint() ?: return@forEach
                    val source = TrackingSourceComponent.fromStableCode(status.source.stableCode)
                    val title = if (status.source == SourceKind.STEPS) stringResource(R.string.fidelity_direct)
                        else source.sourceTitle()
                    Text(pairLabel(title, stringResource(message)), style = MaterialTheme.typography.bodyMedium)
                    if (status.disabledLocationFloor && uiState.locationProfileVersion == null) {
                        Text(pairLabel(stringResource(R.string.settings_advanced_source_controls_title),
                            stringResource(com.adsamcik.tracker.tracker.R.string.settings_tracking_min_time_title)),
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            // Process-wide counters retain their own scope, independent of trip or preview state.
			val metrics = uiState.runtimeTelemetry
			Text(
				text = stringResource(R.string.settings_runtime_telemetry_title),
				style = MaterialTheme.typography.labelLarge,
			)
			Text(
				text = stringResource(
					R.string.settings_runtime_telemetry_summary,
					metrics.projectedEventCount,
					metrics.planRevisionCount,
					metrics.trackingFrameCount,
					metrics.trackingFrameWakeLockNanos / 1_000_000L,
					metrics.sourceTimerWakeupCount,
					metrics.sourceTimerRequestCount,
				),
				style = MaterialTheme.typography.bodySmall,
				color = MaterialTheme.colorScheme.onSecondaryContainer,
			)
		}
	}
}

@Composable
internal fun SourceFrequencySettingsItem(
	title: String,
	description: String,
	@DrawableRes iconRes: Int,
	frequency: SourceCollectionFrequency,
	status: EffectiveSourceStatus?,
	plan: SourcePlan?,
	optionPlans: Map<SourceCollectionFrequency, SourcePlan>,
	onFrequencySelected: (SourceCollectionFrequency) -> Unit,
) {
	var dialogOpen by remember { mutableStateOf(false) }
	Row(
		modifier = Modifier
			.fillMaxWidth()
			.testTag("sourceFrequency-${status?.source?.name ?: title}")
			.clickable(role = Role.Button) { dialogOpen = true }
			.padding(horizontal = 16.dp, vertical = 14.dp),
		verticalAlignment = Alignment.Top,
	) {
		Surface(
			shape = RoundedCornerShape(12.dp),
			color = MaterialTheme.colorScheme.primaryContainer,
			contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
			modifier = Modifier
				.padding(top = 1.dp)
				.size(44.dp),
		) {
			Box(contentAlignment = Alignment.Center) {
				Icon(
					painter = painterResource(iconRes),
					contentDescription = null,
					modifier = Modifier.size(27.dp),
				)
			}
		}
		Spacer(Modifier.width(16.dp))
		Column(
			modifier = Modifier.weight(1f),
			verticalArrangement = Arrangement.spacedBy(5.dp),
		) {
			Row(
				modifier = Modifier.fillMaxWidth(),
				verticalAlignment = Alignment.CenterVertically,
			) {
				Text(
					text = title,
					style = MaterialTheme.typography.titleMedium,
					modifier = Modifier.weight(1f),
				)
				Spacer(Modifier.width(8.dp))
				FrequencyPill(frequency)
			}
			Text(
				text = description,
				style = MaterialTheme.typography.bodySmall,
				color = MaterialTheme.colorScheme.onSurfaceVariant,
			)
            if (plan != null) FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                plan.cadenceBadges().forEach { label -> CadenceBadge(label) }
			}
		}
	}
	if (dialogOpen) {
		AlertDialog(
			onDismissRequest = { dialogOpen = false },
			title = { Text(stringResource(R.string.settings_source_frequency_dialog, title)) },
			text = {
				Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()).selectableGroup(),
					verticalArrangement = Arrangement.spacedBy(6.dp),
				) {
					SourceCollectionFrequency.entries.forEach { option ->
						Surface(
							shape = RoundedCornerShape(12.dp),
							color = if (option == frequency) {
								MaterialTheme.colorScheme.primaryContainer
							} else {
								MaterialTheme.colorScheme.surface
							},
						) {
							Row(
								modifier = Modifier
									.fillMaxWidth()
									.selectable(
										selected = option == frequency,
										role = Role.RadioButton,
										onClick = {
                                        if (option != frequency) onFrequencySelected(option)
										dialogOpen = false
										},
									)
                                    .heightIn(min = 48.dp).padding(horizontal = 10.dp, vertical = 10.dp),
								verticalAlignment = Alignment.CenterVertically,
							) {
								RadioButton(selected = option == frequency, onClick = null)
								Column(modifier = Modifier.padding(start = 8.dp)) {
									Text(option.displayName(), style = MaterialTheme.typography.titleSmall)
									Text(
										text = optionPlans[option]?.cadenceDescription()
											?: stringResource(R.string.settings_source_cadence_unavailable),
										style = MaterialTheme.typography.bodySmall,
										color = MaterialTheme.colorScheme.onSurfaceVariant,
									)
								}
							}
						}
					}
				}
			},
			confirmButton = {
				TextButton(onClick = { dialogOpen = false }) {
					Text(stringResource(android.R.string.cancel))
				}
			},
		)
	}
}

@Composable
private fun FrequencyPill(frequency: SourceCollectionFrequency) {
	val (containerColor, contentColor) = when (frequency) {
		SourceCollectionFrequency.OFF -> MaterialTheme.colorScheme.surfaceVariant to
			MaterialTheme.colorScheme.onSurfaceVariant
		SourceCollectionFrequency.BATTERY_SAVER -> MaterialTheme.colorScheme.secondaryContainer to
			MaterialTheme.colorScheme.onSecondaryContainer
		SourceCollectionFrequency.BALANCED -> MaterialTheme.colorScheme.tertiaryContainer to
			MaterialTheme.colorScheme.onTertiaryContainer
		SourceCollectionFrequency.RESPONSIVE -> MaterialTheme.colorScheme.primaryContainer to
			MaterialTheme.colorScheme.onPrimaryContainer
	}
	Surface(
		shape = CircleShape,
		color = containerColor,
		contentColor = contentColor,
	) {
		Row(
			modifier = Modifier.padding(start = 10.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
			verticalAlignment = Alignment.CenterVertically,
			horizontalArrangement = Arrangement.spacedBy(6.dp),
		) {
			FrequencyLevelIndicator(level = frequency.stableCode, color = contentColor)
			Text(text = frequency.displayName(), style = MaterialTheme.typography.labelLarge)
			Icon(
				imageVector = Icons.Default.KeyboardArrowDown,
				contentDescription = null,
				modifier = Modifier.size(18.dp),
			)
		}
	}
}

@Composable
private fun FrequencyLevelIndicator(level: Int, color: androidx.compose.ui.graphics.Color) {
	Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
		repeat(3) { index ->
			Box(
				modifier = Modifier
					.size(5.dp)
					.clip(CircleShape)
					.background(if (index < level) color else color.copy(alpha = 0.25f)),
			)
		}
	}
}

@Composable
private fun CadenceBadge(label: String) {
	Surface(
		shape = CircleShape,
		color = MaterialTheme.colorScheme.surfaceContainerHighest,
		contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
	) {
		Text(
			text = label,
			style = MaterialTheme.typography.labelMedium,
			modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
		)
	}
}

@Composable
private fun SourcePlan.cadenceBadges(): List<String> = when (this) {
	is LocationPlan -> when {
		!enabled -> listOf(stringResource(R.string.settings_source_cadence_disabled))
		requestedIntervalMs <= 0L -> listOf(stringResource(R.string.settings_source_badge_as_available))
		else -> listOf(
			stringResource(R.string.settings_source_badge_updates, requestedIntervalMs.cadenceDuration()),
			stringResource(R.string.settings_source_badge_minimum, minimumDisplacementMeters.cadenceDistance()),
		)
	}
	is ActivityPlan -> when (mode) {
		ActivityMode.OFF -> listOf(stringResource(R.string.settings_source_cadence_disabled))
		ActivityMode.TRANSITIONS_ONLY -> listOf(stringResource(R.string.settings_source_badge_activity_changes))
		ActivityMode.CONTINUOUS_RECOGNITION -> listOf(
			stringResource(R.string.settings_source_badge_continuous),
			stringResource(R.string.settings_source_badge_checks, desiredDetectionLatencyMs.cadenceDuration()),
		)
	}
	is StepsPlan -> if (!enabled) {
		listOf(stringResource(R.string.settings_source_cadence_disabled))
	} else {
		listOf(stringResource(R.string.settings_source_badge_batching, maximumReportLatencyMs.cadenceDuration()))
	}
	is PressurePlan -> if (!enabled) {
		listOf(stringResource(R.string.settings_source_cadence_disabled))
	} else {
		listOf(
			stringResource(
				R.string.settings_source_badge_samples,
				(1_000_000 / hardwareSamplePeriodMicros.coerceAtLeast(1)).coerceAtLeast(1),
			),
			stringResource(R.string.settings_source_badge_summaries, aggregationWindowMs.cadenceDuration()),
		)
	}
	is WifiPlan -> when (mode) {
		WifiMode.OFF -> listOf(stringResource(R.string.settings_source_cadence_disabled))
		WifiMode.CACHED_ONLY -> listOf(
			stringResource(R.string.settings_source_badge_cached),
			stringResource(R.string.settings_source_badge_attempt_limit, minimumAttemptIntervalMs.cadenceDuration()),
		)
		WifiMode.BROADCAST_DRIVEN -> listOf(
			stringResource(R.string.settings_source_badge_android_events),
			stringResource(R.string.settings_source_badge_attempt_limit, minimumAttemptIntervalMs.cadenceDuration()),
		)
		WifiMode.ACTIVE_ATTEMPTS -> listOf(
			stringResource(R.string.settings_source_badge_active_scan),
			stringResource(R.string.settings_source_badge_attempt_limit, minimumAttemptIntervalMs.cadenceDuration()),
		)
	}
	is CellPlan -> if (!enabled) {
		listOf(stringResource(R.string.settings_source_cadence_disabled))
	} else {
		listOf(
			stringResource(R.string.settings_source_badge_network_changes),
			stringResource(R.string.settings_source_badge_refresh_limit,
                minimumRefreshAttemptIntervalMs.cadenceDuration()),
		)
	}
}

@Composable
private fun SourcePlan.cadenceDescription(): String = when (this) {
	is LocationPlan -> if (!enabled) {
		stringResource(R.string.settings_source_cadence_disabled)
	} else if (requestedIntervalMs <= 0L) {
		stringResource(R.string.settings_source_cadence_location_available)
	} else {
		stringResource(
			R.string.settings_source_cadence_location,
			requestedIntervalMs.cadenceDuration(),
			minimumDisplacementMeters.cadenceDistance(),
		)
	}
	is ActivityPlan -> when (mode) {
		ActivityMode.OFF -> stringResource(R.string.settings_source_cadence_disabled)
		ActivityMode.TRANSITIONS_ONLY -> stringResource(R.string.settings_source_cadence_activity_events)
		ActivityMode.CONTINUOUS_RECOGNITION -> stringResource(
			R.string.settings_source_cadence_activity_continuous,
			desiredDetectionLatencyMs.cadenceDuration(),
		)
	}
	is StepsPlan -> if (!enabled) {
		stringResource(R.string.settings_source_cadence_disabled)
	} else {
		stringResource(R.string.settings_source_cadence_steps, maximumReportLatencyMs.cadenceDuration())
	}
	is PressurePlan -> if (!enabled) {
		stringResource(R.string.settings_source_cadence_disabled)
	} else {
		stringResource(
			R.string.settings_source_cadence_pressure,
			(1_000_000 / hardwareSamplePeriodMicros.coerceAtLeast(1)).coerceAtLeast(1),
			aggregationWindowMs.cadenceDuration(),
		)
	}
	is WifiPlan -> when (mode) {
		WifiMode.OFF -> stringResource(R.string.settings_source_cadence_disabled)
		WifiMode.CACHED_ONLY -> stringResource(
			R.string.settings_source_cadence_wifi_cached,
			minimumAttemptIntervalMs.cadenceDuration(),
		)
		WifiMode.BROADCAST_DRIVEN -> stringResource(
			R.string.settings_source_cadence_wifi_events,
			minimumAttemptIntervalMs.cadenceDuration(),
		)
		WifiMode.ACTIVE_ATTEMPTS -> stringResource(
			R.string.settings_source_cadence_wifi_active,
			minimumAttemptIntervalMs.cadenceDuration(),
		)
	}
	is CellPlan -> if (!enabled) {
		stringResource(R.string.settings_source_cadence_disabled)
	} else {
		stringResource(
			R.string.settings_source_cadence_cell_events,
			minimumRefreshAttemptIntervalMs.cadenceDuration(),
		)
	}
}

@Composable
private fun cadenceMeasure(amount: Number, unit: MeasureUnit): String {
    val locale = LocalConfiguration.current.locales[0]
    val formatter = remember(locale) { MeasureFormat.getInstance(locale, MeasureFormat.FormatWidth.SHORT) }
    return formatter.format(Measure(amount, unit))
}

private const val MILLIS_PER_MINUTE = 60_000L
private const val MILLIS_PER_SECOND = 1_000.0

@Composable
private fun Long.cadenceDuration(): String = if (this >= MILLIS_PER_MINUTE && this % MILLIS_PER_MINUTE == 0L) {
    cadenceMeasure(this / MILLIS_PER_MINUTE, MeasureUnit.MINUTE)
} else {
    cadenceMeasure(this / MILLIS_PER_SECOND, MeasureUnit.SECOND)
}

@Composable
private fun Float.cadenceDistance(): String = cadenceMeasure(this, MeasureUnit.METER)

@Composable
private fun SourceCollectionFrequency.displayName(): String = stringResource(when (this) {
    SourceCollectionFrequency.OFF -> R.string.switch_state_off
    SourceCollectionFrequency.BATTERY_SAVER -> R.string.fidelity_efficient
    SourceCollectionFrequency.BALANCED -> R.string.tracking_preset_balanced_name
    SourceCollectionFrequency.RESPONSIVE -> R.string.fidelity_responsive
})
