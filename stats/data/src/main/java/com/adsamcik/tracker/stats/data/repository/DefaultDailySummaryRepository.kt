package com.adsamcik.tracker.stats.data.repository

import arrow.core.Either
import arrow.core.left
import arrow.core.right
import com.adsamcik.tracker.shared.base.database.dao.DailySummaryDao
import com.adsamcik.tracker.stats.api.error.StatsError
import com.adsamcik.tracker.stats.api.repository.DailyChartWindow
import com.adsamcik.tracker.stats.api.repository.DailySummary
import com.adsamcik.tracker.stats.api.repository.DailySummaryRepository
import com.adsamcik.tracker.stats.api.value.DistanceM
import com.adsamcik.tracker.stats.api.value.DurationMs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import com.adsamcik.tracker.stats.api.repository.ChartHistory
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import java.time.LocalDate
import java.time.ZoneId
import javax.inject.Inject

class DefaultDailySummaryRepository @Inject constructor(
	private val dailySummaryDao: DailySummaryDao,
	private val savedLocationMetrics: SavedLocationMetricsReader,
) : DailySummaryRepository {

	override suspend fun awaitHistory(epoch: Long, retainedFromMs: Long?): ChartHistory {
		suspend fun matching() = savedLocationMetrics.historyOrNull()?.takeIf {
			it.epoch == epoch && it.retainedFromMs == retainedFromMs
		}
		// The initial Room notice closes the race between the probe and registration.
		return matching() ?: savedLocationMetrics.authorityChanges().mapNotNull { matching() }.first()
	}

	override fun observeChartWindow(fromDay: Long, toDay: Long, zoneId: String): Flow<DailyChartWindow> =
		savedLocationMetrics.chartChanges().map {
			savedLocationMetrics.chartSnapshot {
				val history = savedLocationMetrics.chartHistory()
				val rows = dailySummaryDao.getBetween(fromDay, toDay)
				val saved = rows.associateBy { it.dateEpochDay }
				var available = true
				val measured = try {
					savedLocationMetrics.readDayMetrics(fromDay, toDay, ZoneId.of(zoneId), history) {
						available = false
					}
				} catch (cancelled: CancellationException) {
					throw cancelled
				} catch (_: Exception) {
					available = false
					null
				}
				val days = mergeDays(fromDay, toDay, saved, measured)
				// Keep damaged days even if measuredDay omits a gap-only row.
				val gaps = measured.orEmpty().filterValues { it.partial }.keys
				DailyChartWindow(history, days, available && (days.isNotEmpty() || measured.isNullOrEmpty()),
					gaps)
			}
		}

	override fun observeToday(): Flow<DailySummary?> {
		val today = LocalDate.now().toEpochDay()
		return combine(dailySummaryDao.getByDayFlow(today), savedLocationMetrics.observeChanges()) { entity, _ ->
			measuredDays(today, today, listOfNotNull(entity)).singleOrNull()
		}
	}

	override fun observeWeek(): Flow<List<DailySummary>> {
		val today = LocalDate.now().toEpochDay()
		val weekAgo = today - 7
		return combine(dailySummaryDao.getBetweenFlow(weekAgo, today), savedLocationMetrics.observeChanges()) { entities, _ ->
			measuredDays(weekAgo, today, entities)
		}
	}

	override fun observeBetween(fromDay: Long, toDay: Long): Flow<List<DailySummary>> {
		return combine(dailySummaryDao.getBetweenFlow(fromDay, toDay), savedLocationMetrics.observeChanges()) { entities, _ ->
			measuredDays(fromDay, toDay, entities)
		}
	}

	override suspend fun getBetween(fromDay: Long, toDay: Long): Either<StatsError, List<DailySummary>> {
		return try {
			val entities = dailySummaryDao.getBetween(fromDay, toDay)
			measuredDays(fromDay, toDay, entities).right()
		} catch (cancelled: CancellationException) {
			throw cancelled
		} catch (e: Exception) {
			StatsError.DatabaseError("Failed to load daily summaries: ${e.message}", e).left()
		}
	}

	private suspend fun measuredDays(fromDay: Long, toDay: Long,
		entities: List<com.adsamcik.tracker.shared.base.database.data.DailySummaryEntity>): List<DailySummary> {
		require(fromDay <= toDay)
		val zone = ZoneId.systemDefault()
		val saved = entities.associateBy { it.dateEpochDay }
		val measured = try { savedLocationMetrics.readDays(fromDay, toDay, zone) }
		catch (cancelled: CancellationException) { throw cancelled }
		catch (_: Exception) { null }
		return mergeDays(fromDay, toDay, saved, measured)
	}

	private fun mergeDays(
		fromDay: Long, toDay: Long,
		saved: Map<Long, com.adsamcik.tracker.shared.base.database.data.DailySummaryEntity>,
		measured: Map<Long, SavedLocationDayMetrics>?,
	): List<DailySummary> {
		return (saved.keys + measured.orEmpty().keys).filter { it in fromDay..toDay }.sorted().mapNotNull { day ->
			measuredDay(day, saved[day], measured?.get(day), measured == null)
		}
	}

	// One fixed nullable saved/measured row projection keeps defaults and partial flags visible together.
	@Suppress("CyclomaticComplexMethod")
	private fun measuredDay(
		day: Long,
		entity: com.adsamcik.tracker.shared.base.database.data.DailySummaryEntity?,
		location: SavedLocationDayMetrics?,
		measurementUnavailable: Boolean,
	): DailySummary? {
		return if (entity == null && (location?.pointCount ?: 0L) == 0L) {
			null
		} else {
			DailySummary(
				dayEpoch = day,
				totalDistance = DistanceM.coerced((location?.distanceMeters ?: 0.0).toFloat()),
				totalDuration = DurationMs((entity?.totalDurationMs ?: 0L).coerceAtLeast(0L)),
				tripCount = (entity?.tripCount ?: 0).coerceAtLeast(0),
				activeTrackingDuration = DurationMs((entity?.activeTrackingMs ?: 0L).coerceAtLeast(0L)),
				hasMeasuredDistance = location?.distanceMeters != null,
				distanceIsPartial = measurementUnavailable || location?.partial == true,
			)
		}
	}
}
