package com.opentune.ui.pace

import android.graphics.Bitmap
import android.view.View
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.ThemeMode
import com.opentune.data.settings.ThemeSettings
import com.opentune.playback.pace.PaceMode
import com.opentune.playback.pace.PaceMode.Fit
import com.opentune.playback.pace.PaceMode.Settings
import com.opentune.playback.pace.PaceMode.Source
import com.opentune.ui.theme.OpenTuneTheme
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Pace mode's page, as pictures in build/screenshots, and what its buttons ask for. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", application = android.app.Application::class)
class PaceScreenTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    private var settings = Settings()
    private val asked = mutableListOf<String>()

    @Before fun init() = AppSettings.init(ApplicationProvider.getApplicationContext())

    private fun show(
        name: String, s: Settings, on: Boolean = false, steps: Int? = null, target: Int? = null, now: PaceMode.Now? = null,
        counts: Boolean = true, untouched: Boolean = false, dark: Boolean = true,
    ) {
        settings = s
        compose.setContent {
            OpenTuneTheme(ThemeSettings(mode = if (dark) ThemeMode.DARK else ThemeMode.LIGHT, dynamicColor = false)) {
                Surface(color = MaterialTheme.colorScheme.background) {
                    PacePage(s, on, steps, target, now, counts, untouched, playing = true, PaddingValues(), {}, { settings = it(settings) }, { asked += "on=$it" }, { asked += "play" })
                }
            }
        }
        compose.waitForIdle()
        val view = compose.activity.findViewById<View>(android.R.id.content)
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        compose.runOnIdle { view.draw(android.graphics.Canvas(bitmap)) }
        File("build/screenshots").apply { mkdirs() }.resolve("$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun running() {
        show("pace-on", Settings(), on = true, steps = 171, target = 164, now = PaceMode.Now("a", Fit.IN_STEP, 158f, 164 / 158f))
        compose.onNodeWithContentDescription("164 steps a minute").assertIsDisplayed()
        compose.onNodeWithText("In step · 158 BPM, played +4%").assertIsDisplayed()
        compose.onNodeWithText("Your feet: 171").assertIsDisplayed()
        compose.onNodeWithText("Turn off").performClick()
        assertEquals(listOf("on=false"), asked)
    }

    @Test fun settingAPace() {
        show("pace-set", Settings(Source.SET, 160), dark = false)
        compose.onNodeWithContentDescription("Faster").performClick()
        assertEquals(161, settings.spm)
        compose.onNodeWithText("Use my queue").performClick()
        compose.onNodeWithText("Play songs").performClick()
        assertEquals(listOf("on=true", "play"), asked)
        compose.onNodeWithText("My steps").performClick()
        assertEquals(Source.STEPS, settings.source)
    }

    @Test fun aPhoneWithoutAStepCounter() {
        show("pace-no-steps", Settings(Source.SET, 120), counts = false, untouched = true)
        compose.onNodeWithText("My steps").assertDoesNotExist()
        compose.onNodeWithText("A brisk walk").assertIsDisplayed()
    }
}
