package com.opentune.ui.match

import android.graphics.Bitmap
import android.view.View
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.opentune.data.library.SongRef
import com.opentune.data.match.TasteCard
import com.opentune.data.match.TasteCard.Taste
import com.opentune.data.match.TasteFriend
import com.opentune.data.match.TasteMatch
import com.opentune.data.match.TasteMatches
import com.opentune.data.model.Song
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.ThemeMode
import com.opentune.data.settings.ThemeSettings
import com.opentune.ui.LinkTarget
import com.opentune.ui.Links
import com.opentune.ui.browse.SongActions
import com.opentune.ui.theme.OpenTuneTheme
import com.opentune.ui.together.qrModules
import java.io.File
import java.util.Base64
import java.util.Random
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Taste Match's pages, as pictures in build/screenshots (invented people and songs), its link and its store. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", application = android.app.Application::class)
class TasteMatchScreenTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    private var played: List<Song>? = null
    private val actions = SongActions(null, false, { songs, _, _, _ -> played = songs }, {}, {})

    private fun id(n: Int) = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(8).also { Random(n.toLong()).nextBytes(it) })
    private val artists = listOf("Moss Lantern", "Tide Pool Choir", "Juniper Vale", "Neon Paddock", "The Quiet Orchards", "Glass Harbour", "Copper Rain", "Slow Comet", "Fern Radio", "Velvet Arcade", "Paper Kites Club", "Northbound", "Citrus Window", "Last Ferry", "Low Static")

    private fun card(who: Int, name: String, names: List<String>, genres: List<String>, songs: IntRange) = TasteCard(
        who, 20_800, name, names.mapIndexed { i, a -> Taste(a, 255 - i * 12) }, genres.mapIndexed { i, g -> Taste(g, 255 - i * 45) }, songs.map(::id),
    )

    private val me = card(1, "Riya", artists, listOf("Indie", "Alternative", "Pop", "Electronic", "Film & Soundtrack"), 1..24)
    private val asha = card(2, "Asha", listOf("Juniper Vale", "Moss Lantern", "Harbour Lights", "Glass Harbour", "Small Hours", "Marigold Static"), listOf("Indie", "Pop", "Jazz"), 21..44)
    private val names = (1..44).associate { id(it) to SongRef(id(it), "Song number $it", artists[it % artists.size], durationText = "3:${10 + it}") }

    @Before fun settings() {
        AppSettings.init(ApplicationProvider.getApplicationContext())
        AppSettings.updateUi { it.copy(reduceAnimation = true, reduceBlur = true) }
        com.opentune.data.match.TasteMailbox.cutOff()
        com.opentune.data.match.TasteLinks.cutOff()
        TasteMatches.init(ApplicationProvider.getApplicationContext())
    }

    @After fun reset() {
        AppSettings.updateUi { it.copy(reduceAnimation = false, reduceBlur = false) }
        TasteMatches.unfollow("id:2")
    }

    private fun show(dark: Boolean, content: @Composable () -> Unit) {
        compose.setContent {
            OpenTuneTheme(ThemeSettings(mode = if (dark) ThemeMode.DARK else ThemeMode.LIGHT, dynamicColor = false)) {
                Surface(color = MaterialTheme.colorScheme.background) { content() }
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

    @Test fun codeSheetDark() {
        show(true) { MyCode(me, {}, {}) }
        save("taste-code-dark")
        compose.onNodeWithContentDescription("Your Taste Match code").assertIsDisplayed()
        compose.onNodeWithText("Riya").assertIsDisplayed()
        // What adding someone sends is said beside the code.
        compose.onNodeWithText("they're sent your name so they can add you back", substring = true).assertIsDisplayed()
    }

    @Test fun codeSheetLight() { show(false) { MyCode(me, {}, {}) }; save("taste-code-light") }

    @Test fun codeSheetBeforeThereIsEnough() {
        val new = me.copy(artists = me.artists.take(1))
        show(true) { MyCode(new, {}, {}) }
        compose.onNodeWithText("Send link").assertDoesNotExist()
    }

    private fun friend(dark: Boolean, name: String, known: Map<String, SongRef> = names, looked: Boolean? = true, saved: (List<Song>) -> Unit = {}) {
        val match = TasteMatch(me, asha)
        show(dark) { TasteFriendPage("You and Asha", match, blendSongs(match, known) { false }, looked, PaddingValues(), actions, {}, {}, {}, saved, {}) }
        save(name)
    }

    @Test @Config(qualifiers = "w411dp-h1500dp-xxhdpi")
    fun matchDark() {
        var kept: List<Song>? = null
        friend(true, "taste-match-dark", saved = { kept = it })
        compose.onNodeWithText("Play").performClick()
        assertEquals(44, played?.size)
        compose.onNodeWithText("Save playlist").performClick()
        assertEquals(played, kept)
    }

    @Test @Config(qualifiers = "w411dp-h1500dp-xxhdpi")
    fun matchLight() = friend(false, "taste-match-light")

    @Test @Config(qualifiers = "w411dp-h1500dp-xxhdpi")
    fun matchOffline() = friend(true, "taste-match-offline", names.filterKeys { it in setOf(id(1), id(2)) }, looked = false)

    @Test fun theBlendHasOneVersionOfASongAndNothingHidden() {
        val match = TasteMatch(me, asha)
        val named = names + (id(30) to SongRef(id(30), "Song number 1 (Official Video)", artists[1]))
        val songs = blendSongs(match, named) { it.videoId == id(2) }.map { it.song.videoId }
        assertTrue(id(30) !in songs || id(1) !in songs)
        assertTrue(id(2) !in songs)
    }

    // ---- The code on the screen ----

    /** The fullest card a phone makes, in Latin letters: how dense the code gets. */
    @Test fun aFullCodeIsReadByABlurryTiltedCamera() {
        val full = me.copy(name = "A name long as it can go", artists = artists.map { Taste("$it Band", 200) }, mail = "a1".repeat(32))
        val qr = qrModules(full.link, ErrorCorrectionLevel.L)
        assertTrue("too dense: ${qr.size} squares across", qr.size <= 93)
        // As a 1280×960 camera frame sees it: the code half the frame's height or a little more, turned, off the pixel grid, soft and noisy.
        val w = 1280; val h = 960
        for (px in listOf(480f, 640f)) {
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            android.graphics.Canvas(bmp).apply {
                drawColor(0xFF333333.toInt())
                translate(w / 2f, h / 2f); rotate(7f)
                val paint = android.graphics.Paint().apply { isAntiAlias = true }
                val cell = px / qr.size; val quiet = cell * 5
                paint.color = 0xFFE6E6E6.toInt(); drawRect(-px / 2 - quiet, -px / 2 - quiet, px / 2 + quiet, px / 2 + quiet, paint)
                paint.color = 0xFF282828.toInt()
                for (y in 0 until qr.size) for (x in 0 until qr.size) if (qr[x, y]) drawRect(-px / 2 + x * cell, -px / 2 + y * cell, -px / 2 + (x + 1) * cell + 0.3f, -px / 2 + (y + 1) * cell + 0.3f, paint)
            }
            val sharp = IntArray(w * h).also { bmp.getPixels(it, 0, w, 0, 0, w, h) }
            val noise = Random(3)
            val seen = IntArray(w * h) { i ->
                var sum = 0; var n = 0
                for (dy in -1..1) for (dx in -1..1) { val x = i % w + dx; val y = i / w + dy; if (x in 0 until w && y in 0 until h) { sum += sharp[y * w + x] and 0xFF; n++ } }
                val v = (sum / n + noise.nextInt(25) - 12).coerceIn(0, 255)
                (0xFF shl 24) or (v shl 16) or (v shl 8) or v
            }
            val text = QRCodeReader().decode(BinaryBitmap(HybridBinarizer(RGBLuminanceSource(w, h, seen))), mapOf(com.google.zxing.DecodeHintType.TRY_HARDER to true)).text
            assertEquals(full, TasteCard.find(text))
        }
    }

    // ---- Links and the store ----

    @Test fun aSharedLinkOpensTasteMatch() {
        val target = Links.targetOf("How close is our taste in music?\n${asha.link}")
        assertEquals(asha, TasteCard.find((target as LinkTarget.TasteMatch).text))
        assertTrue(Links.targetOf("opentune://match/${asha.code}") is LinkTarget.TasteMatch)
        assertTrue(Links.targetOf("https://music.youtube.com/watch?v=dQw4w9WgXcQ") is LinkTarget.Song)
    }

    @Test fun aFriendIsKeptOnceAndTheirNewerCodeWins() {
        assertEquals(TasteMatches.Added.Friend("id:2"), TasteMatches.add(asha))
        val newer = asha.copy(day = asha.day + 3, name = "Asha K")
        TasteMatches.add(newer)
        TasteMatches.add(asha) // the old link again
        assertEquals(listOf("Asha K"), TasteMatches.friends.value.map { it.card?.name })
        val kept = TasteMatches.exportJson()
        TasteMatches.unfollow("id:2")
        assertNull(TasteMatches.friend("id:2"))
        TasteMatches.importJson(kept)
        assertEquals(newer, TasteMatches.friend("id:2")?.card)
    }

    @Test fun yourOwnCodeAndABrokenOneAreToldApart() {
        val mine = TasteMatches.myCard("Riya", List(6) { com.opentune.data.history.PlayRecord(id(it), "S$it", artists[it], playedAt = System.currentTimeMillis()) }, emptyList())
        assertTrue(mine.enough)
        assertEquals(TasteMatches.Added.Own, TasteMatches.add(mine))
        assertEquals(TasteMatches.Added.Unreadable, TasteMatches.add(null))
        assertEquals(mine.id, TasteMatches.myCard("Riya", emptyList(), emptyList()).id)
    }
}
