package com.opentune.playback

import com.opentune.data.settings.AppSettings
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/**
 * The service comes up and goes down again. Its parts are made as it's built and call on each
 * other from then on, so one needed before it's there shows here rather than on a phone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class PlaybackServiceStartTest {
    private fun session(service: PlaybackService): Any? =
        PlaybackService::class.java.getDeclaredField("mediaSession").apply { isAccessible = true }.get(service)

    @Test fun startsAndStops() {
        AppSettings.init(org.robolectric.RuntimeEnvironment.getApplication())
        val controller = Robolectric.buildService(PlaybackService::class.java).create()
        assertNotNull(session(controller.get()))
        ShadowLooper.idleMainLooper()
        controller.destroy()
        ShadowLooper.idleMainLooper()
        assertNull(session(controller.get()))
    }
}
