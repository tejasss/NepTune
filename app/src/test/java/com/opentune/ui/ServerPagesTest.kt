package com.opentune.ui

import android.graphics.Bitmap
import android.view.View
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.opentune.data.OnlineBackup
import com.opentune.data.library.SentPlaylist
import com.opentune.data.library.SentPlaylists
import com.opentune.data.library.SentPlaylists.Opened
import com.opentune.data.library.SongRef
import com.opentune.data.model.Song
import com.opentune.data.server.AppServer
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.ThemeMode
import com.opentune.data.settings.ThemeSettings
import com.opentune.ui.browse.SongActions
import com.opentune.ui.settings.OnlineBackupContent
import com.opentune.ui.share.ListShare
import com.opentune.ui.share.SentPlaylistPage
import com.opentune.ui.theme.OpenTuneTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** The pages that use NepTune's server: a playlist someone sent, and the online backup. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = android.app.Application::class, qualifiers = "w393dp-h852dp-420dpi")
class ServerPagesTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    @Before fun up() {
        AppSettings.init(ApplicationProvider.getApplicationContext())
        AppSettings.updateUi { it.copy(reduceAnimation = true, reduceBlur = true) }
        AppServer.cutOff()
    }
    @After fun down() { AppSettings.updateUi { it.copy(reduceAnimation = false, reduceBlur = false) }; AppServer.cutOff() }

    private fun show(dark: Boolean = true, fontScale: Float = 1f, content: @Composable () -> Unit) {
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                OpenTuneTheme(ThemeSettings(mode = if (dark) ThemeMode.DARK else ThemeMode.LIGHT, dynamicColor = false)) { Surface(color = MaterialTheme.colorScheme.background) { content() } }
            }
        }
        compose.waitForIdle()
    }
    private fun save(name: String) {
        val view = compose.activity.findViewById<View>(android.R.id.content)
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        compose.runOnIdle { view.draw(android.graphics.Canvas(bitmap)) }
        File("build/screenshots").apply { mkdirs() }.resolve("$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private val list = SentPlaylist("Late night drives", List(9) { SongRef("abcdefghi0$it", listOf("Slow Comet", "Paper Lanterns", "Harbour Lights")[it % 3] + " ${it + 1}", "Juniper Vale", durationText = "3:1$it") })
    private var played: List<Song>? = null
    private val actions = SongActions(null, false, { songs, _, _, _ -> played = songs }, {}, {})

    @Test fun aSentPlaylistPlaysAndIsKept() {
        var kept: SentPlaylist? = null
        show { SentPlaylistPage(Opened.Found(list), PaddingValues(), actions, {}, {}, saved = false) { kept = it } }
        save("sent-playlist")
        compose.onNodeWithText("Late night drives").assertIsDisplayed()
        compose.onNodeWithText("Play").performClick(); assertEquals(9, played?.size)
        compose.onNodeWithText("Save playlist").performClick(); assertEquals(list, kept)
    }

    @Test fun aLinkThatDoesntOpenSaysWhy() {
        var again = 0
        val state = androidx.compose.runtime.mutableStateOf<Opened>(Opened.NoAnswer)
        show { SentPlaylistPage(state.value, PaddingValues(), actions, {}, { again++ }, saved = false) {} }
        compose.onNodeWithText("Try again").performClick(); assertEquals(1, again)
        state.value = Opened.Gone; compose.waitForIdle()
        compose.onNodeWithText("This link has run out. Ask your friend to send a new one.").assertIsDisplayed()
        state.value = Opened.Broken; compose.waitForIdle()
        compose.onNodeWithText("That link is incomplete. Ask your friend to send it again.").assertIsDisplayed()
    }

    private fun shared(): String {
        var text: String? = null
        compose.waitUntil(5_000) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            val chooser = shadowOf(ApplicationProvider.getApplicationContext<android.app.Application>()).nextStartedActivity
            @Suppress("DEPRECATION")
            text = chooser?.getParcelableExtra<android.content.Intent>(android.content.Intent.EXTRA_INTENT)?.getStringExtra(android.content.Intent.EXTRA_TEXT)
            text != null
        }
        return text!!
    }

    @Test fun aPlaylistIsSharedAsALinkAndAsItsSongsWithoutTheServer() {
        val songs = list.songs.map { it.toSong() }
        AppServer.cutOff { AppServer.Reply(201, """{"id":"AAAAAAAAAA","expiresAt":"2099-01-01T00:00:00Z"}""") }
        ListShare.shareLocal(compose.activity, "Late night drives", songs)
        val short = shared()
        assertTrue(short, SentPlaylists.isIn(short) && short.startsWith("Late night drives · ") && short.length < 120)
        assertEquals(LinkTarget.SentPlaylist(short), Links.targetOf(short))
        AppServer.cutOff()
        ListShare.shareLocal(compose.activity, "Another", songs)
        assertTrue(shared().contains("https://music.youtube.com/watch?v=abcdefghi00"))
    }

    // ---- Online backup ----

    private val on = OnlineBackup.State("ABCDEFGH23456789JKLM", savedAt = System.currentTimeMillis() - 5 * 60_000, revision = 3)

    @Test fun backupOff() {
        var asked = false
        show { androidx.compose.foundation.layout.Box(Modifier.padding(16.dp)) { OnlineBackupContent(OnlineBackup.State(), false, onTurnOn = { asked = true }) } }
        save("backup-off")
        compose.onNodeWithText("Turn on").performClick(); assertTrue(asked)
    }

    @Test fun backupOnShowsItsCode() {
        show(dark = false) { androidx.compose.foundation.layout.Box(Modifier.padding(16.dp)) { OnlineBackupContent(on, false) } }
        save("backup-on")
        compose.onNodeWithText("ABCD-EFGH-2345-6789-JKLM").assertIsDisplayed()
        compose.onNodeWithText("Turn off and delete").assertIsDisplayed()
    }

    @Test fun backupOnWithLargeText() {
        show(fontScale = 2f) { androidx.compose.foundation.layout.Box(Modifier.padding(16.dp)) { OnlineBackupContent(on, false) } }
        save("backup-on-large-text")
        compose.onNodeWithText("Copy code").assertIsDisplayed()
    }

    @Test fun backupElsewhereAsksWhichToKeep() {
        var over = false
        show { androidx.compose.foundation.layout.Box(Modifier.padding(16.dp)) { OnlineBackupContent(on.copy(elsewhere = true), false, onSaveOver = { over = true }) } }
        save("backup-elsewhere")
        compose.onNodeWithText("Use this phone's data").performClick(); assertTrue(over)
        compose.onNodeWithText("Turn off on this phone").assertIsDisplayed()
    }
}
