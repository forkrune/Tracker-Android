package com.adsamcik.tracker.tracker

import android.os.Build
import android.os.Trace
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Payload-free timings in Android System Trace when a system capture is active. */
internal object TrackingPerformanceTrace {
	enum class Phase(val label: String) {
		STOP_HANDLING("Tracker stop handling"),
		STOP_SOURCE_RETIREMENT("Tracker stop source retirement"),
		LOCATION_SETTLEMENT("Tracker saved Location settlement"),
		LOCATION_PROVIDER_FLUSH("Tracker Location provider flush"),
		LOCATION_PROVIDER_RETIREMENT("Tracker Location provider retirement"),
		LOCATION_PROVIDER_REMOVE("Tracker Location provider remove"),
		LOCATION_CALLBACK_DRAIN("Tracker Location callback drain"),
		LOCATION_SHARED_PREFIX("Tracker Location shared prefix"),
		PASSIVE_RECEIVE("Tracker passive Location delivery"),
		PASSIVE_WRITER_ENTRY("Tracker passive Room writer entry"),
		PASSIVE_WAL_ADMISSION("Tracker passive WAL admission"),
		COLLECTION_WATCHDOG("Tracker collection watchdog"),
	}

	private val nextCookie = AtomicInteger()

	fun begin(phase: Phase): Span? {
		if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || !Trace.isEnabled()) {
			return null
		}
		val cookie = nextCookie.incrementAndGet()
		Trace.beginAsyncSection(phase.label, cookie)
		return Span(phase, cookie)
	}

	suspend inline fun <T> measure(phase: Phase, block: () -> T): T {
		val span = begin(phase)
		try {
			return block()
		} finally {
			span?.end()
		}
	}

	class Span internal constructor(private val phase: Phase, private val cookie: Int) {
		private val ended = AtomicBoolean()

		fun end() {
			if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && ended.compareAndSet(false, true)) {
				Trace.endAsyncSection(phase.label, cookie)
			}
		}
	}
}
