package com.adsamcik.tracker.impexp

import android.content.Intent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.adsamcik.tracker.impexp.exporter.JsonExporter
import com.adsamcik.tracker.impexp.exporter.activity.ImportExportComposeActivity
import com.adsamcik.tracker.shared.base.R as BaseR
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class JsonExportScopeScreenTest {
	private val context = InstrumentationRegistry.getInstrumentation().targetContext

	@get:Rule
	val composeRule = createEmptyComposeRule()

	@Test
	fun completeOverlappingSessionsAreDisclosedBeforeSaving() {
		val launchIntent = Intent(context, ImportExportComposeActivity::class.java).apply {
			putExtra(ImportExportComposeActivity.EXPORTER_KEY, JsonExporter::class.java)
		}

		ActivityScenario.launch<ImportExportComposeActivity>(launchIntent).use {
			val disclosure = composeRule.onNodeWithText(
				context.getString(R.string.export_json_whole_session_scope),
				useUnmergedTree = true,
			)
			disclosure.performScrollTo().assertIsDisplayed()

			composeRule.onNodeWithText(context.getString(R.string.export_button))
				.performScrollTo()
				.performClick()

			val confirmation = composeRule.onNodeWithText(
				context.getString(R.string.export_sensitivity_title),
			)
			confirmation.assertIsDisplayed()
			composeRule.onNodeWithText(context.getString(BaseR.string.generic_cancel)).performClick()
			confirmation.assertDoesNotExist()
			disclosure.performScrollTo().assertIsDisplayed()
		}
	}
}
