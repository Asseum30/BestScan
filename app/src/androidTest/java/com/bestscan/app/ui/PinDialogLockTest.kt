package com.bestscan.app.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.bestscan.app.i18n.AppLanguage
import com.bestscan.app.i18n.AppThemeMode
import com.bestscan.app.i18n.stringsFor
import com.bestscan.app.ui.screens.PinDialog
import com.bestscan.app.ui.theme.BestScanTheme
import com.bestscan.app.util.PinManager
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PinDialogLockTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun lockedDocumentManageDialog_hidesUnlockUntilCurrentPinIsVerified() {
        val strings = stringsFor(AppLanguage.EN)
        val storedHash = PinManager.hashPin("2468", iterations = 2_000)
        var callbackInvoked = false
        var receivedPin: String? = "NOT_CALLED"

        composeRule.setContent {
            BestScanTheme(language = AppLanguage.EN, themeMode = AppThemeMode.LIGHT) {
                PinDialog(
                    docId = "ui_test_locked_doc",
                    isSettingNewPin = true,
                    storedPinHash = storedHash,
                    documentName = "Confidential.pdf",
                    onDismiss = {},
                    onSuccess = {
                        callbackInvoked = true
                        receivedPin = it
                    }
                )
            }
        }

        // Step 1: Must ask for current PIN first; Unlock button must NOT exist yet
        composeRule.onNodeWithText(strings.pinVerifyCurrentTitle).assertIsDisplayed()
        composeRule.onNodeWithText(strings.unlockDoc).assertDoesNotExist()

        // Step 2: Wrong PIN must keep Unlock hidden and display error
        composeRule.onNodeWithText(strings.pinHint).performTextInput("0000")
        composeRule.onNodeWithText(strings.ok).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            runCatching {
                composeRule.onNodeWithText(strings.pinWrong).assertIsDisplayed()
                true
            }.getOrDefault(false)
        }
        composeRule.onNodeWithText(strings.unlockDoc).assertDoesNotExist()

        // Step 3: Correct current PIN unlocks management step and reveals Unlock button
        composeRule.onNodeWithText(strings.pinHint).performTextInput("2468")
        composeRule.onNodeWithText(strings.ok).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            runCatching {
                composeRule.onNodeWithText(strings.unlockDoc).assertIsDisplayed()
                true
            }.getOrDefault(false)
        }

        // Step 4: Clicking Unlock now invokes onSuccess(null)
        composeRule.onNodeWithText(strings.unlockDoc).performClick()
        assertTrue(callbackInvoked)
        assertNull(receivedPin)
    }
}
