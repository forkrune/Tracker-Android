package com.adsamcik.tracker.statistics.ui.compose

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.LocalDate

class CalendarWindowTest {
    @Test
    fun `summary counts the requested calendar weeks through today`() {
        val today = LocalDate.of(2024, 3, 10) // Sunday
        val data = (0L until 182L).associate { today.minusDays(it) to 1f }
        assertEquals(126, computeHeatmapGrid(today, 18).activeDayCount(data))
        val monday = today.plusDays(1)
        val grid = computeHeatmapGrid(monday, 1)
        assertEquals(0, grid.activeDayCount(data + (monday.plusDays(1) to 1f)))
        assertEquals(1, grid.activeDayCount(data + (monday to 0.1f)))
    }

    @Test
    fun `month labels preserve majority and earlier ties for partial and complete weeks`() {
        val monday = LocalDate.of(2023, 1, 2)
        repeat(110) { offset ->
            val start = monday.plusWeeks(offset.toLong())
            for (days in 1..7) {
                val week = List(days) { start.plusDays(it.toLong()) }
                val previous = week.groupingBy { it.monthValue }.eachCount().maxBy { it.value }.key
                assertEquals(previous, dominantMonthOfWeek(week))
            }
        }
    }
}
