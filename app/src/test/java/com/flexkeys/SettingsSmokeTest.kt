package com.flexkeys

import com.flexkeys.settings.SettingsActivity
import com.flexkeys.theme.Prefs
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Opens the real Settings screen and every page in it, with every card opened, in both the Sakuri family style and the
 * classic style. A crash on opening (like building the home list before the preview keyboard existed) fails the build
 * here instead of reaching the phone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsSmokeTest {

    private fun openEverything(minPages: Int) {
        val controller = Robolectric.buildActivity(SettingsActivity::class.java).create().start().resume().visible()
        val activity = controller.get()
        val pages = activity.topicIds()
        assertTrue("expected at least $minPages settings pages, got ${pages.size}", pages.size >= minPages)
        for (id in pages) {
            activity.openTopicForTest(id)
            activity.openAllCardsForTest()
            activity.openHomeForTest()
        }
        controller.pause().stop().destroy()
    }

    @Test fun everyFamilyPageOpens() {
        Prefs.get(RuntimeEnvironment.getApplication()).settingsFamily = true
        openEverything(5)
    }

    @Test fun everyClassicPageOpens() {
        Prefs.get(RuntimeEnvironment.getApplication()).settingsFamily = false
        openEverything(8)
    }
}
