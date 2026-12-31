package com.opentune.ui.match

import android.app.Application
import android.graphics.Bitmap
import android.view.View
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertTouchHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.opentune.data.match.TasteBlocked
import com.opentune.data.match.TasteCard
import com.opentune.data.match.TasteCard.Taste
import com.opentune.data.match.TasteLinks
import com.opentune.data.server.AppServer
import com.opentune.data.match.TasteMatches
import com.opentune.data.match.TasteMatches.Circle
import com.opentune.data.match.TasteMatches.Person
import com.opentune.data.match.TasteMatches.Side
import com.opentune.data.match.TasteMatches.Status
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.ThemeMode
import com.opentune.data.settings.ThemeSettings
import com.opentune.data.together.Channel
import com.opentune.ui.theme.OpenTuneTheme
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

/** The Friends page's lists, what each says and offers, and what's asked before anyone is told (invented people). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", application = Application::class)
class FriendsPageTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    private fun id(n: Int) = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(8).also { Random(n.toLong()).nextBytes(it) })
    private val artists = listOf("Moss Lantern", "Tide Pool Choir", "Juniper Vale", "Neon Paddock", "The Quiet Orchards", "Glass Harbour")
    private fun key(n: Int) = "%064x".format(n)
    private fun card(n: Int, name: String, from: Int = 0) =
        TasteCard(n, 20_800, name, (artists.drop(from) + artists.take(from)).mapIndexed { i, a -> Taste(a, 255 - i * 30) }, listOf(Taste("Indie", 255)), (n..n + 9).map(::id), key(n))
    private val me = card(1, "Riya")
    private fun person(n: Int, name: String, side: Side, status: Status = Status.NONE, requested: Boolean = false, wants: Boolean = false, fresh: Boolean = false, shared: Boolean = false) =
        Person(key(n), name, side, if (side == Side.FOLLOWERS) null else card(n, name, n % 5), status, requested, wants, fresh, shared)

    private val circle = Circle(
        friends = listOf(person(2, "Asha", Side.FRIENDS, fresh = true), person(3, "Kabir", Side.FRIENDS, Status.DELIVERED, shared = true), person(4, "Meera", Side.FRIENDS, Status.SENT, shared = true), person(5, "Old Pal", Side.FRIENDS, Status.UNANSWERED, shared = true)),
        followers = listOf(person(6, "Ravi", Side.FOLLOWERS, fresh = true), person(7, "Tara", Side.FOLLOWERS), person(8, "Dev", Side.FOLLOWERS, Status.DELIVERED, requested = true), person(9, "Isha", Side.FOLLOWERS, Status.WAITING, requested = true)),
        following = listOf(person(10, "Nikhil", Side.FOLLOWING, Status.DELIVERED, wants = true), person(11, "Zoya", Side.FOLLOWING, Status.SENT), person(12, "Arjun", Side.FOLLOWING, Status.WAITING), person(13, "Leela", Side.FOLLOWING), person(14, "Omar", Side.FOLLOWING, Status.UNREACHABLE)),
        blocked = listOf(TasteBlocked(key(20), "Spam")),
    )

    @Before fun settings() {
        com.opentune.data.match.TasteMailbox.cutOff()
        AppServer.cutOff()
        AppSettings.init(ApplicationProvider.getApplicationContext())
        AppSettings.updateUi { it.copy(reduceAnimation = true, reduceBlur = true) }
        File(ApplicationProvider.getApplicationContext<Application>().filesDir, "taste_matches.json").delete()
        TasteMatches.init(ApplicationProvider.getApplicationContext())
    }

    @After fun reset() = AppSettings.updateUi { it.copy(reduceAnimation = false, reduceBlur = false) }

    private fun show(dark: Boolean = true, fontScale: Float = 1f, content: @Composable () -> Unit) {
        compose.setContent { Themed(dark, fontScale, content) }
        compose.waitForIdle()
    }

    @Composable private fun Themed(dark: Boolean = true, fontScale: Float = 1f, content: @Composable () -> Unit) =
        CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
            OpenTuneTheme(ThemeSettings(mode = if (dark) ThemeMode.DARK else ThemeMode.LIGHT, dynamicColor = false)) {
                Surface(color = MaterialTheme.colorScheme.background) { content() }
            }
        }

    private fun page(on: FriendsTab, dark: Boolean = true, fontScale: Float = 1f, of: Circle = circle, mine: TasteCard? = me, actions: FriendActions = FriendActions()) =
        show(dark, fontScale) { FriendsPage(of, mine, PaddingValues(), {}, actions = actions, startOn = on) }

    /** The whole screen, a dialog over it included. */
    private fun save(name: String) {
        val views = compose.runOnIdle {
            val global = Class.forName("android.view.WindowManagerGlobal").getMethod("getInstance").invoke(null)
            @Suppress("UNCHECKED_CAST") (global.javaClass.getDeclaredField("mViews").apply { isAccessible = true }.get(global) as List<View>).toList()
        }
        val base = views.first()
        val bitmap = Bitmap.createBitmap(base.width, base.height, Bitmap.Config.ARGB_8888)
        compose.runOnIdle { val c = android.graphics.Canvas(bitmap); views.forEach { it.draw(c) } }
        File("build/screenshots").apply { mkdirs() }.resolve("$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun shows(text: String) { compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(text, substring = true)); compose.onAllNodesWithText(text, substring = true)[0].assertIsDisplayed() }

    // ---- The tabs ----

    @Test fun friends() {
        page(FriendsTab.FRIENDS); save("friends-dark")
        compose.onNodeWithText("Nikhil wants to follow you back").assertIsDisplayed()
        listOf("Asha", "Delivered", "Sent", "Sent, no answer yet", "% match").forEach(::shows)
        compose.onNodeWithText("Resend").assertIsDisplayed()
    }

    @Test fun pending() {
        var asked: Person? = null
        page(FriendsTab.PENDING, actions = FriendActions(followBack = { asked = it })); save("pending-dark")
        // Each says who did the adding, and what became of what was sent.
        listOf("Ravi", "Just added you", "Added you · Requested", "Added you · Requested · waiting to send",
            "Zoya", "You added them · Sent", "You added them · Waiting to send", "Can't be told", "Share yours").forEach(::shows)
        // Whoever added this phone comes first, and there's no figure without a card of theirs.
        assertEquals(listOf("Ravi", "Tara", "Dev", "Isha", "Nikhil", "Zoya", "Arjun", "Leela", "Omar"), FriendsTab.PENDING.of(circle).map { it.name })
        shows("Just added you")
        compose.onAllNodesWithText("Just added you", substring = true).assertCountIs(1)
        compose.onAllNodesWithText("Follow back")[0].performClick()
        assertEquals("Ravi", asked?.name)
    }

    @Test fun aFollowerHasNoFigure() {
        page(FriendsTab.PENDING, of = Circle(followers = circle.followers))
        compose.onAllNodesWithText("% match", substring = true).assertCountIs(0)
    }

    @Test fun light() { page(FriendsTab.PENDING, dark = false); save("pending-light") }

    @Test @Config(qualifiers = "w320dp-h568dp-xhdpi")
    fun largeTextOnASmallScreen() {
        page(FriendsTab.PENDING, fontScale = 2f); save("pending-small-large-text")
        listOf("Scan a friend's code", "Show my code", "Send link", "Pending", "Zoya", "Share yours").forEach(::shows)
    }

    @Test fun tabsCountAndSwitch() {
        var looked: List<String>? = null
        page(FriendsTab.PENDING, actions = FriendActions(looked = { looked = it }))
        val tabs = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)
        assertEquals(listOf("4, Friends", "9, Pending"), compose.onAllNodes(tabs).fetchSemanticsNodes().map { n -> n.config[SemanticsProperties.Text].joinToString { it.text } })
        assertEquals("marked while they're being looked at", null, looked)
        compose.onNode(tabs and hasText("Friends")).performClick()
        compose.waitForIdle()
        assertEquals(listOf(key(6)), looked)
        shows("Asha")
    }

    @Test fun eachEmptyTabSaysWhatGoesThere() {
        page(FriendsTab.FRIENDS, of = Circle(), mine = me.copy(artists = emptyList())); save("friends-empty")
        shows("Scan a friend's code to start")
        val tabs = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)
        compose.onNode(tabs and hasText("Pending")).performClick(); shows("wait here until you're friends")
        compose.onNodeWithText("Find by name").assertDoesNotExist()
    }

    @Test fun searchingByNameComesWithACrowd() {
        fun many(n: Int) = Circle(followers = (0 until n).map { person(100 + it, if (it == 7) "Zubin" else "Person $it", Side.FOLLOWERS) })
        page(FriendsTab.PENDING, of = many(11))
        compose.onNodeWithText("Find by name").performTextInput("zub")
        compose.waitForIdle()
        shows("Zubin")
        compose.onNodeWithText("Person 1").assertDoesNotExist()
    }

    @Test fun noSearchForTen() {
        page(FriendsTab.PENDING, of = Circle(followers = (0 until 10).map { person(100 + it, "P$it", Side.FOLLOWERS) }))
        compose.onNodeWithText("Find by name").assertDoesNotExist()
    }

    @Test fun withoutEnoughListeningARequestSaysWhyItCantBeAnswered() {
        page(FriendsTab.FRIENDS, mine = me.copy(artists = emptyList()))
        compose.onNodeWithText("Your card is ready to share once", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Share").assertIsNotEnabled()
        compose.onNodeWithText("Not now").performClick()
    }

    @Test fun theRestOfWhatCanBeDoneIsBehindMore() {
        var did = ""
        page(FriendsTab.FRIENDS, actions = FriendActions(block = { did = it.name }))
        compose.onNodeWithContentDescription("More for Asha").assertTouchHeightIsEqualTo(48.dp).performClick()
        compose.waitForIdle(); save("friend-more")
        listOf("See your match", "Share yours", "Unfollow", "Remove follower", "Block").forEach { compose.onNodeWithText(it).assertExists() }
        compose.onNodeWithText("Block").performClick()
        compose.waitForIdle()
        assertEquals("Asha", did)
    }

    @Test fun channelsAndTheBlockedAreStillReached() {
        var unblock = ""
        show { FriendsPage(Circle(blocked = circle.blocked), me, PaddingValues(), {}, listOf(Channel("ABCD-EFGH-JKLM", "Late nights", at = 1)), FriendActions(unblock = { _, n -> unblock = n })) }
        shows("Your channels"); shows("Late nights")
        shows("Spam"); compose.onNodeWithText("Spam").performClick()
        assertEquals("Spam", unblock)
    }

    @Test fun theLibraryLineSaysWhatsNewFirst() {
        assertEquals("3 new", friendsLine(circle))
        assertEquals("1 new", friendsLine(Circle(followers = listOf(person(6, "Ravi", Side.FOLLOWERS, fresh = true)))))
        assertEquals("2 friends", friendsLine(Circle(friends = listOf(person(2, "A", Side.FRIENDS), person(3, "B", Side.FRIENDS)))))
        assertEquals("1 friend", friendsLine(Circle(friends = listOf(person(2, "A", Side.FRIENDS)))))
        assertEquals("Taste Match", friendsLine(Circle(following = listOf(person(2, "A", Side.FOLLOWING)))))
    }

    // ---- Before anyone is told ----

    private val asha = card(2, "Asha")

    @Test fun theFirstTimeTheNameIsShownAndCancelMeansNothingHappened() {
        TasteMatches.setName("Riya")
        val opened = mutableListOf<String>()
        show { TasteMatchScreen(PaddingValues(), asha.link, {}, { opened += it }) }
        compose.onNodeWithText("Asha will see that you added them, as “Riya”.").assertIsDisplayed()
        save("consent-dark")
        assertTrue("nothing is kept until it's agreed to", TasteMatches.friends.value.isEmpty())
        compose.onNode(hasText("Cancel") and hasClickAction()).performClick()
        compose.waitForIdle()
        assertTrue(TasteMatches.friends.value.isEmpty() && TasteMatches.outbox().isEmpty() && opened.isEmpty() && !TasteMatches.nameAgreed)
    }

    @Test fun continuingAddsThemAndTellsThem() {
        TasteMatches.setName("Riya")
        val opened = mutableListOf<String>()
        show(dark = false) { TasteMatchScreen(PaddingValues(), asha.link, {}, { opened += it }) }
        save("consent-light")
        compose.onNodeWithText("Continue").performClick()
        compose.waitForIdle()
        assertEquals(listOf(key(2)), opened)
        assertEquals(listOf("follow" to "Riya"), TasteMatches.outbox())
    }

    @Test fun changingTheNameChangesWhatsAgreedTo() {
        TasteMatches.setName("Riya")
        show { TasteMatchScreen(PaddingValues(), asha.link, {}, {}) }
        compose.onNodeWithText("Change name").performClick()
        compose.waitForIdle()
        compose.onNode(androidx.compose.ui.test.hasSetTextAction()).performTextInput("X")
        compose.onNodeWithText("Save").performClick()
        compose.waitForIdle()
        val name = TasteMatches.name.value!!
        assertTrue(name != "Riya")
        compose.onNodeWithText("Asha will see that you added them, as “$name”.").assertIsDisplayed()
    }

    @Test fun aLinkIsTakenOnceHoweverOftenThePageComesBack() {
        TasteMatches.setName("Riya"); TasteMatches.agreeToName()
        val opened = mutableListOf<String>()
        val back = StateRestorationTester(compose)
        back.setContent { Themed { TasteMatchScreen(PaddingValues(), asha.link, {}, { opened += it }) } }
        compose.waitForIdle()
        assertEquals(1, opened.size)
        TasteMatches.unfollow(key(2))
        back.emulateSavedInstanceStateRestore()
        compose.waitForIdle()
        assertEquals("not again", 1, opened.size)
        assertTrue(TasteMatches.friends.value.isEmpty())
    }

    @Test fun anOlderCodeSaysTheyCantBeToldAndOffersYours() {
        TasteMatches.agreeToName()
        show { TasteMatchScreen(PaddingValues(), asha.copy(mail = null).link, {}, {}) }
        compose.onNodeWithText("Asha won't know you added them").assertIsDisplayed()
        save("cant-tell")
        compose.onAllNodes(hasText("Show my code") and hasClickAction()).let { it[it.fetchSemanticsNodes().lastIndex] }.performClick()
        compose.waitForIdle()
        compose.onNodeWithText("My code").assertIsDisplayed()
    }

    private fun androidx.compose.ui.test.SemanticsNodeInteractionCollection.assertCountIs(n: Int) = assertEquals(n, fetchSemanticsNodes().size)

    // ---- Short links ----

    /** A server that keeps what it's given, as the real one does. */
    private val kept = mutableMapOf<String, String>()
    private val server: suspend (AppServer.Ask) -> AppServer.Reply? = { ask ->
        val path = ask.path; val body = ask.body
        if (body == null) kept[path.substringAfter('/')]?.let { AppServer.Reply(200, it) } ?: AppServer.Reply(404, "{}")
        else { kept["AAAAAAAAAA"] = body; AppServer.Reply(201, """{"id":"AAAAAAAAAA","expiresAt":"2099-01-01T00:00:00Z"}""") }
    }
    private fun toast() = org.robolectric.shadows.ShadowToast.getTextOfLatestToast()

    @Test fun aShortLinkOpensLikeAWholeOne() {
        TasteMatches.setName("Riya")
        AppServer.cutOff(server)
        val link = kotlinx.coroutines.runBlocking { TasteLinks.toSend(asha.link) }
        assertTrue(link.length < asha.link.length)
        show { TasteMatchScreen(PaddingValues(), link, {}, {}) }
        // The same question as for a scanned code: their name came out of the link.
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Asha will see that you added them", substring = true).fetchSemanticsNodes().isNotEmpty() }
        assertTrue("nothing is kept until they've said yes", TasteMatches.circle.value.following.isEmpty())
    }

    @Test fun aShortLinkThatDoesntOpenSaysWhy() {
        AppServer.cutOff(server)
        val link = kotlinx.coroutines.runBlocking { TasteLinks.toSend(asha.link) }
        kept.clear()
        show { TasteMatchScreen(PaddingValues(), link, {}, {}) }
        compose.waitUntil(5_000) { toast()?.contains("run out") == true }
    }

    @Test fun withoutAConnectionAShortLinkSaysSo() {
        AppServer.cutOff(server)
        val link = kotlinx.coroutines.runBlocking { TasteLinks.toSend(asha.link) }
        AppServer.cutOff()
        show { TasteMatchScreen(PaddingValues(), link, {}, {}) }
        compose.waitUntil(5_000) { toast()?.contains("Check your connection") == true }
    }

    private fun sent(): String? {
        val chooser = org.robolectric.Shadows.shadowOf(compose.activity).nextStartedActivity ?: return null
        @Suppress("DEPRECATION")
        return chooser.getParcelableExtra<android.content.Intent>(android.content.Intent.EXTRA_INTENT)!!.getStringExtra(android.content.Intent.EXTRA_TEXT)
    }

    @Test fun whatIsSentIsShortAndTheWholeCardWithoutTheServer() {
        AppServer.cutOff { kotlinx.coroutines.delay(50); server(it) }
        lateinit var send: SendLink
        show { send = rememberSendLink() }
        compose.runOnIdle { repeat(3) { send(asha.link, "Send") { "Look: $it" } } }
        var text: String? = null
        compose.waitUntil(5_000) { text = text ?: sent(); text != null }
        assertTrue(text!!, text!!.startsWith("Look: https://tejasss.github.io/NepTune/match/#AAAAAAAAAA") && text!!.length < 85)
        compose.waitForIdle()
        assertNull("tapped three times, sent once", sent())
        AppServer.cutOff()
        compose.runOnIdle { send(asha.link, "Send") { it } }
        text = null
        compose.waitUntil(5_000) { text = text ?: sent(); text != null }
        assertEquals(asha.link, text)
    }

    // ---- Notifications ----

    @Test fun notificationsAreOfferedOnceAndSwitchedBelow() {
        var turned: Boolean? = null; var refused = false
        show { FriendsPage(circle, me, PaddingValues(), {}, actions = FriendActions(notify = { turned = it }, noNotify = { refused = true }), offerTelling = true) }
        save("friends-notify-offer")
        shows("Google's push service carries only a signal")
        compose.onNodeWithText("Turn on").performClick(); assertEquals(true, turned)
        compose.onAllNodesWithText("Not now")[1].performClick(); assertTrue(refused)
    }

    @Test fun theSwitchTurnsThemOff() {
        var turned: Boolean? = null
        show { FriendsPage(Circle(), me, PaddingValues(), {}, actions = FriendActions(notify = { turned = it }), told = true) }
        compose.onAllNodesWithText("Know when a friend adds you?").assertCountIs(0)
        compose.onNodeWithText("Notify me about friends").performClick(); assertEquals(false, turned)
    }

    @Test fun aNotificationNamesThemAndOpensFriends() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        org.robolectric.Shadows.shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        com.opentune.push.FriendPush.notify(app, listOf(TasteMatches.Arrival(key(3), "Ravi", TasteMatches.Arrival.Kind.FOLLOW), TasteMatches.Arrival(key(4), "Zoya", TasteMatches.Arrival.Kind.MATCH, 84), TasteMatches.Arrival(key(3), "Ravi", TasteMatches.Arrival.Kind.REQUEST)))
        val all = org.robolectric.Shadows.shadowOf(app.getSystemService(android.app.NotificationManager::class.java)).allNotifications
        assertEquals("one a person, their latest", setOf("Ravi wants to follow you back", "Zoya matched with you: 84%"), all.map { it.extras.getString("android.title") }.toSet())
        com.opentune.ui.Links.receive(org.robolectric.Shadows.shadowOf(all[0].contentIntent).savedIntent)
        assertEquals(com.opentune.ui.LinkTarget.Friends, com.opentune.ui.Links.incoming.value)
        com.opentune.ui.Links.consumed()
    }

    @Test fun nothingOfFirebaseStartsUntilItsTurnedOn() {
        com.opentune.push.FriendPush.init(ApplicationProvider.getApplicationContext())
        assertTrue(com.google.firebase.FirebaseApp.getApps(ApplicationProvider.getApplicationContext()).isEmpty())
        assertTrue(!com.opentune.push.FriendPush.on.value && com.opentune.push.FriendPush.offer.value)
    }
}
