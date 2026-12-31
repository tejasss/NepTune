package com.opentune.ui.account

import androidx.compose.material3.Surface
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.ThemeMode
import com.opentune.data.settings.ThemeSettings
import com.opentune.ui.theme.OpenTuneTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The sheet of this phone's codes, drawn to build/screenshots/my-codes.png. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", application = android.app.Application::class)
class MyCodesTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    @Test fun picksBetweenCodesAndFlipsToTheCamera() {
        AppSettings.init(ApplicationProvider.getApplicationContext())
        AppSettings.updateUi { it.copy(reduceAnimation = true, reduceBlur = true) }
        var scans = 0
        val codes = listOf(
            ShownCode("room", "Your room", "https://tejasss.github.io/NepTune/together/#code=K7QXM2PA9DTE", "Scan to listen together in this room.", ""),
            ShownCode("taste", "Taste Match", "https://tejasss.github.io/NepTune/match/#" + "AZ_-".repeat(125), "Scan to see how close your tastes are and get a blend of both.", ""),
            ShownCode("ch", "Night & day", "https://tejasss.github.io/NepTune/together/#code=K7QXM2PA9DTF&channel=Night", "Scan to open this channel.", ""),
        )
        compose.setContent {
            OpenTuneTheme(ThemeSettings(mode = ThemeMode.DARK, dynamicColor = false)) { Surface { MyCodes(codes, {}, { scans++ }) } }
        }
        compose.mainClock.advanceTimeBy(1_000)
        compose.onNodeWithText("Scan to listen together in this room.").assertIsDisplayed()
        compose.onNodeWithText("Taste Match").performClick()
        compose.onNodeWithText("Scan to see how close your tastes are and get a blend of both.").assertIsDisplayed()
        val view = org.robolectric.shadows.ShadowDialog.getLatestDialog()?.window?.decorView ?: compose.activity.window.decorView
        val b = android.graphics.Bitmap.createBitmap(view.width, view.height, android.graphics.Bitmap.Config.ARGB_8888)
        compose.runOnIdle { view.draw(android.graphics.Canvas(b)) }
        java.io.File("build/screenshots/my-codes.png").apply { parentFile!!.mkdirs() }.outputStream().use { b.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        compose.onNodeWithText("Scan").performClick()
        assertEquals(1, scans)
    }
}
