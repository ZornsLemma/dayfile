package app.zornslemma.dayfile.ui

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import app.zornslemma.dayfile.R
import app.zornslemma.dayfile.ui.components.ErrorDialog
import org.junit.Rule
import org.junit.Test

// Pins the one-shot error dialog's contract: the localized sentence is the primary text and
// the technical detail is shown beneath it, rather than being hidden or forced into logcat.
class ErrorDialogTest {

    @get:Rule val composeTestRule = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun showsLocalizedMessageAndTechnicalDetail() {
        val message = context.getString(R.string.message_an_unknown_error_occurred)
        val detail = "SQLiteException: database or disk is full"

        composeTestRule.setContent {
            ErrorDialog(
                titleResId = R.string.categories_title,
                messageResId = R.string.message_an_unknown_error_occurred,
                technicalDetail = detail,
                onDismiss = {},
            )
        }
        composeTestRule.waitForIdle()

        composeTestRule
            .onNodeWithText(context.getString(R.string.categories_title))
            .assertIsDisplayed()
        composeTestRule.onNodeWithText(message).assertIsDisplayed()
        composeTestRule.onNodeWithText(detail).assertIsDisplayed()
    }
}
