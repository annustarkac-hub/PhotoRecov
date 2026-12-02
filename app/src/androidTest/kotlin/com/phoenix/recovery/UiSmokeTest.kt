package com.phoenix.recovery

import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The dashboard renders, every recovery mode opens its own screen, and the limits are reachable. */
@RunWith(AndroidJUnit4::class)
class UiSmokeTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Test fun dashboardAndModes() {
        rule.onNodeWithText("Quick Scan").assertExists()
        rule.onNodeWithText("Quick Scan").performClick()
        rule.onNodeWithText("Start Quick Scan").assertExists()
        rule.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        rule.onNodeWithText("SD Card Recovery").performScrollTo().performClick()
        rule.onNodeWithText("Choose image file").assertExists()
        rule.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        rule.onNodeWithText("Limits").performClick()
        rule.onNodeWithText("WHAT CANNOT").assertExists()  // section titles render uppercase
    }
}
