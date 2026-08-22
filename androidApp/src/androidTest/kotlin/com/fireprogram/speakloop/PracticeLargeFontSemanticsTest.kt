package com.fireprogram.speakloop

import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Density
import com.fireprogram.speakloop.ui.SpeakLoopTheme
import org.junit.Rule
import org.junit.Test

/** Device execution is optional in CI; compilation locks the Compose semantics test surface. */
class PracticeLargeFontSemanticsTest {
    @get:Rule val compose=createAndroidComposeRule<MainActivity>()

    @Test fun `two hundred percent font keeps core controls scrollable and actionable`() {
        compose.activityRule.scenario.onActivity { activity -> activity.setContent {
            val density=LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density,2f)) { SpeakLoopTheme { Gate3AccessibilityFixture() } }
        } }
        compose.onNodeWithTag("practice_scroll").assert(hasScrollAction())
        listOf("onboarding_continue","practice_start","practice_pause","practice_retry","practice_skip","history_delete","budget_refresh").forEach { tag ->
            compose.onNodeWithTag(tag).assertExists().assertIsEnabled().assertHasClickAction()
        }
    }
}
