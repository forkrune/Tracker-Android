package com.adsamcik.tracker.map.layers.registry

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

class BoundedChunkCollectorTest {
    private suspend fun collect(total: Int, chunk: Int = 2_000, cap: Int = 60_000): BoundedPath<Int> {
        var next = 1
        var requested = 0
        val path = collectBoundedChunks<Int>(
            chunkSize = chunk,
            maxMaterializedRows = cap,
            seekTail = { last, remaining ->
                last shouldBe next - 1
                val skip = total - last > remaining
                if (skip) next = total - remaining + 1
                skip
            },
        ) { limit ->
            requested += limit
            List(minOf(limit, total - next + 1)) { next++ }
        }
        (requested <= cap) shouldBe true
        return path
    }

    @Test
    fun `dense histories retain both ends without a connecting line across omitted rows`() = runTest {
        for (total in listOf(60_001, 240_000, 1_000_000)) {
            val path = collect(total)
            path.rows.size shouldBe 60_000
            path.gapBefore shouldBe 30_000
            path.rows.take(30_000) shouldBe (1..30_000).toList()
            path.rows.takeLast(30_000) shouldBe (total - 29_999..total).toList()
        }
    }

    @Test
    fun `empty short and exactly full histories stay contiguous`() = runTest {
        for (total in listOf(0, 1, 29_999, 30_000, 30_001, 59_999, 60_000)) {
            val path = collect(total)
            path.gapBefore shouldBe null
            path.rows shouldBe (1..total).toList()
        }
    }

    @Test
    fun `midpoint can split a page and leave an odd slot for the newest section`() = runTest {
        collect(total = 10, chunk = 4, cap = 7) shouldBe BoundedPath(listOf(1, 2, 3, 7, 8, 9, 10), 3)
    }
}
