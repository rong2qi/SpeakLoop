package com.fireprogram.speakloop.onboarding

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AndroidOnboardingStoreTest {
    @Test fun wrongPreferenceTypeIsRemovedAndFailsClosed() {
        val context=ApplicationProvider.getApplicationContext<android.content.Context>()
        val prefs=context.getSharedPreferences("speakloop.onboarding.v1",android.content.Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        assertTrue(prefs.edit().putString("completed","corrupt").commit())
        assertFalse(AndroidOnboardingStore(context).isCompleted())
        assertFalse(prefs.contains("completed"))
    }
}
