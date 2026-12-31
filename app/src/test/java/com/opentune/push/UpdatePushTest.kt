package com.opentune.push

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.google.firebase.FirebaseApp
import com.opentune.data.settings.AppSettings
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class UpdatePushTest {
    @Test fun goesWithFriendNotificationsUntilSaidOtherwise() {
        assertFalse(UpdatePush.wanted(null, friends = false, checks = true))
        assertTrue(UpdatePush.wanted(null, friends = true, checks = true))
        assertFalse(UpdatePush.wanted(false, friends = true, checks = true))
        assertTrue(UpdatePush.wanted(true, friends = false, checks = true))
        assertFalse("no checks, no alerts", UpdatePush.wanted(true, friends = true, checks = false))
    }

    @Test fun nothingOfFirebaseStartsForSomeoneWhoTurnedNothingOn() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        AppSettings.init(app); FriendPush.init(app); UpdatePush.init(app)
        assertFalse(UpdatePush.on.value)
        assertTrue(FirebaseApp.getApps(app).isEmpty())
    }
}
