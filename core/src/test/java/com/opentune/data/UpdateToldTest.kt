package com.opentune.data

import android.app.Application
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.opentune.data.settings.AppSettings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Word of a release that comes from outside, in place of a check. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class UpdateToldTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private fun shown() = shadowOf(app.getSystemService(NotificationManager::class.java)).allNotifications.map { it.extras.getString("android.title") }

    @Before fun up() {
        AppSettings.init(app)
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        app.getSharedPreferences("updates", Context.MODE_PRIVATE).edit().clear().commit()
        UpdateCheck.init(app)
    }
    @After fun down() { AppSettings.updateUi { it.copy(checkForUpdates = true) }; app.getSharedPreferences("updates", Context.MODE_PRIVATE).edit().clear().commit(); UpdateCheck.init(app) }

    @Test fun aNewVersionIsOfferedAndSaidOnce() {
        UpdateCheck.told(app, "900.1.0", show = true)
        assertEquals("900.1.0", UpdateCheck.pending.value?.version)
        assertEquals("https://github.com/tejasss/NepTune/releases/download/v900.1.0/NepTune-v900.1.0-universal.apk", UpdateCheck.pending.value?.apk?.url)
        assertEquals(listOf("NepTune 900.1.0 is out"), shown())
        app.getSystemService(NotificationManager::class.java).cancelAll()
        UpdateCheck.told(app, "900.1.0", show = true)
        assertEquals(emptyList<String>(), shown())
        UpdateCheck.told(app, "900.2.0", show = true)
        assertEquals(listOf("NepTune 900.2.0 is out"), shown())
        // One that comes late says nothing and takes nothing back.
        UpdateCheck.told(app, "900.1.5", show = true)
        assertEquals("900.2.0", UpdateCheck.pending.value?.version)
    }

    @Test fun onScreenItsOfferedWithoutANotification() {
        UpdateCheck.told(app, "900.1.0", show = false)
        assertEquals("900.1.0", UpdateCheck.pending.value?.version)
        assertEquals(emptyList<String>(), shown())
        assertTrue("the page itself offers it", UpdateCheck.offerNow.value)
        UpdateCheck.offered()
        assertFalse(UpdateCheck.offerNow.value)
    }

    @Test fun tappingItsNotificationOffersIt() {
        UpdateCheck.told(app, "900.1.0", show = true)
        assertFalse(UpdateCheck.offerNow.value)
        val n = shadowOf(app.getSystemService(NotificationManager::class.java)).allNotifications.single()
        assertEquals(UpdateCheck.ACTION_UPDATE, shadowOf(n.contentIntent).savedIntent.action)
        UpdateCheck.offer()
        assertTrue(UpdateCheck.offerNow.value)
        UpdateCheck.offered()
    }

    @Test fun nothingIsOfferedWhenThereIsNothing() {
        UpdateCheck.offer()
        assertFalse(UpdateCheck.offerNow.value)
    }

    @Test fun notNowIsForAFewDays() = kotlinx.coroutines.runBlocking<Unit> {
        com.opentune.data.server.AppServer.cutOff()
        val prefs = app.getSharedPreferences("updates", Context.MODE_PRIVATE)
        UpdateCheck.told(app, "900.1.0", show = false); UpdateCheck.offered()
        prefs.edit().putLong("checkedAt", System.currentTimeMillis()).commit()
        assertEquals("900.1.0", UpdateCheck.checkIfDue(app)?.version)
        UpdateCheck.skip(app, "900.1.0")
        assertNull(UpdateCheck.checkIfDue(app))
        assertEquals("the dot stays", "900.1.0", UpdateCheck.pending.value?.version)
        prefs.edit().putLong("skippedAt", System.currentTimeMillis() - 4 * 86_400_000L).commit()
        assertEquals("900.1.0", UpdateCheck.checkIfDue(app)?.version)
    }

    @Test fun notANewerVersionOrNotWantedIsLeft() {
        for (v in listOf("0.0.1", "", "latest", "../../x", "900.1/../../evil")) UpdateCheck.told(app, v, show = true)
        AppSettings.updateUi { it.copy(checkForUpdates = false) }
        UpdateCheck.told(app, "900.1.0", show = true)
        assertNull(UpdateCheck.pending.value)
        assertEquals(emptyList<String>(), shown())
    }

    @Test fun oneSaidNotNowToStaysQuiet() {
        UpdateCheck.skip(app, "900.1.0")
        UpdateCheck.told(app, "900.1.0", show = true)
        assertEquals(emptyList<String>(), shown())
    }
}
