package com.opentune.data

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.core.content.edit
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** After an update goes in, a notification says so, only when the app itself installed it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class UpdatedReceiverTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private fun shown() = shadowOf(context.getSystemService(NotificationManager::class.java)).size()
    private fun replaced() = Updater.UpdatedReceiver().onReceive(context, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))

    @Test fun saysSoOnceForItsOwnInstall() {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        replaced()
        assertEquals("installed some other way", 0, shown())
        context.getSharedPreferences("updates", Context.MODE_PRIVATE).edit { putBoolean("installing", true) }
        replaced()
        assertEquals(1, shown())
        context.getSystemService(NotificationManager::class.java).cancelAll()
        replaced()
        assertEquals(0, shown())
    }
}
