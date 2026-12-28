package com.adsamcik.tracker.app.activity

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.adsamcik.tracker.R
import com.adsamcik.tracker.shared.base.database.legacy.LegacyDatabaseInfo
import com.adsamcik.tracker.shared.base.database.legacy.LegacyDatabaseState
import com.adsamcik.tracker.shared.base.database.legacy.LegacyImportStatus
import com.adsamcik.tracker.shared.utils.style.compose.AppTheme
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.onStart
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LegacyDatabaseRecoveryScreenTest {
    @get:Rule val compose = createComposeRule()

    private fun assertSubscriptions(source: MutableSharedFlow<LegacyDatabaseState>, expected: Int) {
        // runOnIdle waits for recomposition and its lifecycle effects before reading the collector count.
        compose.runOnIdle { assertEquals(expected, source.subscriptionCount.value) }
    }

    @Test fun `ordinary destinations never subscribe and each recovery visit requires fresh facts`() {
        val starts = AtomicInteger()
        val source = MutableSharedFlow<LegacyDatabaseState>(extraBufferCapacity = 1)
        val states = source.onStart { starts.incrementAndGet() }
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry(this)
        }
        val destination = mutableStateOf(StartupDestination.Pending)
        var shown: LegacyDatabaseState? = null
        compose.runOnUiThread { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                val current = legacyRecoveryState(destination.value, states, Dispatchers.Unconfined)
                SideEffect { shown = current }
            }
        }
        StartupDestination.entries.filterNot { it == StartupDestination.LegacyRecovery }.forEach { route ->
            compose.runOnIdle { destination.value = route }
            compose.runOnIdle { assertEquals(0, starts.get()) }
        }
        compose.runOnIdle { destination.value = StartupDestination.Main }
        repeat(30) {
            compose.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.CREATED }
            compose.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
        }
        compose.runOnIdle { assertEquals(0, starts.get()) }
        compose.runOnIdle { destination.value = StartupDestination.LegacyRecovery }
        assertSubscriptions(source, 1)
        val first = LegacyDatabaseState(
            LegacyDatabaseInfo(File("legacy"), 26, 8192L), LegacyImportStatus.FAILED,
            null, "Damaged", true,
        )
        compose.runOnIdle {
            assertEquals(null, shown)
            check(source.tryEmit(first))
        }
        compose.runOnIdle { assertEquals(first, shown) }
        compose.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.CREATED }
        assertSubscriptions(source, 0)
        compose.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
        assertSubscriptions(source, 1)
        val next = first.copy(lastError = "Replaced", externallyExported = false)
        compose.runOnIdle {
            assertEquals(null, shown)
            check(source.tryEmit(next))
        }
        compose.runOnIdle {
            assertEquals(next, shown)
            assertEquals(2, starts.get())
            destination.value = StartupDestination.Main
        }
        assertSubscriptions(source, 0)
        compose.runOnIdle { assertEquals(null, shown) }
    }

    @Test fun `retry is immediately available before the first legacy read and cancels the visit`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val source = MutableSharedFlow<LegacyDatabaseState>()
        val destination = mutableStateOf(StartupDestination.LegacyRecovery)
        var retries = 0
        compose.setContent {
            AppTheme(useDynamicColor = false) {
                val state = legacyRecoveryState(destination.value, source, Dispatchers.Unconfined)
                if (destination.value == StartupDestination.LegacyRecovery) {
                    LegacyRecoveryContent(
                        state = state,
                        onRetry = {
                            retries++
                            destination.value = StartupDestination.Pending
                        },
                        onDelete = { error("No facts, no authority") },
                    )
                }
            }
        }
        assertSubscriptions(source, 1)
        compose.onNodeWithText(context.getString(R.string.legacy_database_import_failed_title)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.legacy_database_import_failed_message)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.legacy_database_delete)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.legacy_database_retry)).assertIsDisplayed().performClick()
        assertSubscriptions(source, 0)
        compose.runOnIdle { assertEquals(1, retries) }
    }

    @Test fun `stopping recovery closes a confirmation even if the displayed facts are unchanged`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry(this)
        }
        compose.runOnUiThread { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                AppTheme(useDynamicColor = false) {
                    LegacyDatabaseRecoveryScreen(
                        message = "damaged", sizeBytes = 4096L, canDelete = true,
                        onRetry = {}, onDelete = { error("Stale confirmation") },
                    )
                }
            }
        }
        val title = context.getString(R.string.legacy_database_delete_confirm_title)
        val delete = context.getString(R.string.legacy_database_delete)
        compose.onNodeWithText(delete).performClick()
        compose.onNodeWithText(title).assertIsDisplayed()
        compose.runOnIdle {
            owner.lifecycle.currentState = Lifecycle.State.CREATED
            owner.lifecycle.currentState = Lifecycle.State.RESUMED
        }
        compose.onNodeWithText(title).assertDoesNotExist()
        compose.onNodeWithText(delete).assertIsDisplayed()
    }

    @Test fun `revoking eligibility closes the dialog and requires a fresh confirmation`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val eligible = mutableStateOf(true)
        var deletions = 0
        compose.setContent {
            AppTheme(useDynamicColor = false) {
                LegacyDatabaseRecoveryScreen(
                    message = "damaged", sizeBytes = 4096L, canDelete = eligible.value,
                    onRetry = {}, onDelete = { deletions++ },
                )
            }
        }
        val delete = context.getString(R.string.legacy_database_delete)
        val title = context.getString(R.string.legacy_database_delete_confirm_title)
        compose.onNodeWithText(delete).performClick()
        compose.onNodeWithText(title).assertIsDisplayed()
        compose.runOnIdle { eligible.value = false }
        compose.onNodeWithText(title).assertDoesNotExist()
        compose.onNodeWithText(delete).assertDoesNotExist()
        compose.runOnIdle { eligible.value = true }
        compose.onNodeWithText(title).assertDoesNotExist()
        compose.onNodeWithText(delete).assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, deletions) }
    }

    @Test fun `changed recovery facts cannot inherit a pending confirmation`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val size = mutableStateOf(4096L)
        compose.setContent {
            AppTheme(useDynamicColor = false) {
                LegacyDatabaseRecoveryScreen(
                    message = "damaged", sizeBytes = size.value, canDelete = true,
                    onRetry = {}, onDelete = { error("Stale confirmation") },
                )
            }
        }
        val title = context.getString(R.string.legacy_database_delete_confirm_title)
        compose.onNodeWithText(context.getString(R.string.legacy_database_delete)).performClick()
        compose.onNodeWithText(title).assertIsDisplayed()
        compose.runOnIdle { size.value = 8192L }
        compose.onNodeWithText(title).assertDoesNotExist()
        val formatted = android.text.format.Formatter.formatFileSize(context, 8192L)
        compose.onNodeWithText(context.getString(R.string.legacy_database_size, formatted)).assertIsDisplayed()
    }

    @Test fun `missing source and failed observation never claim an original or fabricate a size`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val missing = LegacyDatabaseState(null, LegacyImportStatus.NOT_STARTED, null, null, false)
        val absent = kotlinx.coroutines.flow.flowOf(missing)
        val failed = kotlinx.coroutines.flow.flow<LegacyDatabaseState> {
            throw java.io.IOException("fixture")
        }
        val source = mutableStateOf(absent)
        var retries = 0
        compose.setContent {
            AppTheme(useDynamicColor = false) {
                val state = legacyRecoveryState(StartupDestination.LegacyRecovery, source.value, Dispatchers.Unconfined)
                if (state != null) {
                    LegacyDatabaseRecoveryScreen(
                        message = state.lastError, sizeBytes = state.database?.sizeBytes, canDelete = state.canDelete,
                        onRetry = { retries++ }, onDelete = { error("No authority") },
                    )
                }
            }
        }
        val unavailable = context.getString(R.string.database_retryable_title)
        val claim = context.getString(R.string.legacy_database_import_failed_message)
        val zeroSize = context.getString(R.string.legacy_database_size, android.text.format.Formatter.formatFileSize(context, 0L))
        val retry = context.getString(R.string.legacy_database_retry)
        val delete = context.getString(R.string.legacy_database_delete)
        compose.onNodeWithText(retry).assertIsDisplayed()
        compose.onNodeWithText(unavailable).assertDoesNotExist()
        compose.onNodeWithText(claim).assertDoesNotExist()
        compose.onNodeWithText(zeroSize).assertDoesNotExist()
        compose.onNodeWithText(delete).assertDoesNotExist()
        compose.runOnIdle { source.value = failed }
        compose.onNodeWithText(unavailable).assertIsDisplayed()
        compose.onNodeWithText(claim).assertDoesNotExist()
        compose.onNodeWithText(zeroSize).assertDoesNotExist()
        compose.onNodeWithText(delete).assertDoesNotExist()
        compose.onNodeWithText(retry).performClick()
        compose.runOnIdle { assertEquals(1, retries) }
    }

    @Test fun `blocked recovery offers Retry but cannot export preserved files`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        var retries = 0
        compose.setContent {
            AppTheme(useDynamicColor = false) {
                LegacyDatabaseRecoveryScreen(
                    message = null, sizeBytes = 4096L, canDelete = false,
                    onRetry = { retries++ }, onDelete = {},
                )
            }
        }
        compose.onNodeWithText(context.getString(R.string.legacy_database_export)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.legacy_database_import_failed_message)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.legacy_database_delete)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.legacy_database_retry)).assertIsDisplayed().performClick()
        assertEquals(1, retries)
    }

    @Test fun `removing Export preserves confirmed eligible legacy deletion`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        var deleted = false
        compose.setContent {
            AppTheme(useDynamicColor = false) {
                LegacyDatabaseRecoveryScreen(
                    message = null, sizeBytes = 4096L, canDelete = true,
                    onRetry = {}, onDelete = { deleted = true },
                )
            }
        }
        compose.onNodeWithText(context.getString(R.string.legacy_database_export)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.legacy_database_delete)).performClick()
        assertEquals(false, deleted)
        compose.onNodeWithText(context.getString(R.string.legacy_database_delete_confirm_title)).assertIsDisplayed()
    }
    @Test fun `cancel preserves legacy data and confirming later deletes once`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        var deletions = 0
        compose.setContent {
            AppTheme(useDynamicColor = false) {
                LegacyDatabaseRecoveryScreen(
                    message = null, sizeBytes = 4096L, canDelete = true,
                    onRetry = {}, onDelete = { deletions++ },
                )
            }
        }
        val deleteLegacy = context.getString(R.string.legacy_database_delete)
        val confirmTitle = context.getString(R.string.legacy_database_delete_confirm_title)
        compose.onNodeWithText(deleteLegacy).performClick()
        compose.onNodeWithText(confirmTitle).assertIsDisplayed()
        compose.onNodeWithText(
            context.getString(com.adsamcik.tracker.shared.base.R.string.generic_cancel),
        ).performClick()
        assertEquals(0, deletions)
        compose.onNodeWithText(confirmTitle).assertDoesNotExist()

        compose.onNodeWithText(deleteLegacy).performClick()
        compose.onNodeWithText(
            context.getString(com.adsamcik.tracker.shared.base.R.string.generic_delete),
        ).performClick()
        assertEquals(1, deletions)
        compose.onNodeWithText(confirmTitle).assertDoesNotExist()
    }

}
