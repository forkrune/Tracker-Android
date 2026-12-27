package com.adsamcik.tracker.activity.api.registration

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Room can resume a successful transaction before its worker child exits. Joining that child
 * can deliver caller cancellation on exit from withContext. Publish under the same guard, after
 * commit, while the arbiter still holds its mutex. A rejected or failed transaction publishes nothing.
 */
internal suspend inline fun <T : Any> commitActivityRegistration(
	crossinline publish: () -> Unit,
	crossinline transaction: suspend () -> T?,
): T? = withContext(NonCancellable) {
	transaction()?.also { publish() }
}
