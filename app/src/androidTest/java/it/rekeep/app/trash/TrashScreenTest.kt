package it.rekeep.app.trash

import androidx.activity.compose.setContent
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import it.rekeep.app.MainActivity
import it.rekeep.app.R
import it.rekeep.app.categories.Copies
import it.rekeep.app.categories.MissingMedia
import it.rekeep.app.index.IndexedMedia
import it.rekeep.app.index.MediaKind
import it.rekeep.app.review.Choice
import it.rekeep.app.review.Choices
import it.rekeep.app.review.Mark
import it.rekeep.app.review.MediaKey
import it.rekeep.app.review.key
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The page with invented files. TrashDeviceTest moves real synthetic ones. */
@RunWith(AndroidJUnit4::class)
class TrashScreenTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    /** 1 and 2 are identical and both marked, 3 cannot be read, 4 has no copy. */
    private val items = (1L..4L).map { IndexedMedia("card", it, MediaKind.IMAGE, 1_000, 5, 1, "") }
    private var choices = Choices(items.associate { it.key to Mark(it, Choice.BIN) })
    private var location = true
    private var bin = true
    private var asked = 0
    private var unmarked = emptyList<IndexedMedia>()
    private var damaged = false
    private var missing = MissingMedia()
    private val places = mutableMapOf<MediaKey, Place>()
    private var lost = false
    private var entries = emptyList<TrashEntry>()
    private lateinit var session: TrashSession

    private fun show() {
        session = TrashSession(CoroutineScope(Dispatchers.Main.immediate), object : TrashSource {
            override val supported get() = bin
            override fun readsLocation() = location
            override fun now() = 0L
            override suspend fun withCopyInBin(items: List<IndexedMedia>) = emptySet<MediaKey>()
            override suspend fun copyOf(binned: IndexedMedia): IndexedMedia? = null
            override suspend fun intact(items: List<IndexedMedia>) = items.toSet()
            override suspend fun copiesOf(items: List<IndexedMedia>, onProgress: suspend (Int, Int) -> Unit) =
                Copies(listOf(items.take(2)), emptySet(), setOf(items[2]), missing)
            override suspend fun places(items: List<IndexedMedia>) = items.associate { it.key to (places[it.key] ?: Place.SHOWN) }
            override suspend fun changedSince(items: List<IndexedMedia>) = emptySet<IndexedMedia>()
            override suspend fun opens(media: IndexedMedia) = !lost
        }, object : TrashLog {
            override suspend fun load() = entries.takeUnless { damaged }
            override suspend fun save(entries: List<TrashEntry>) { this@TrashScreenTest.entries = entries }
        }, object : Marked {
            override suspend fun choices() = choices
            override suspend fun moved(files: Set<MediaKey>, back: Set<MediaKey>) = Unit
        }) {}
        compose.activityRule.scenario.onActivity { activity ->
            session.open()
            activity.setContent {
                val state by session.state.collectAsState(context = Dispatchers.Main.immediate)
                // Large text on a narrow screen: everything must still be reachable.
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                    MaterialTheme {
                        Box(Modifier.width(320.dp)) {
                            val access = LocationAccess(location, !location, { asked++ }, {})
                            TrashScreen(state, choices.marked(), session, access, { unmarked = it }, { _, _ -> null }, wholeGroups = 2)
                        }
                    }
                }
            }
        }
    }

    private fun find(text: String) = hasText(text).let { matcher ->
        compose.onNodeWithTag(BIN_TAG).performScrollToNode(matcher)
        // The first part of the page can be taller than the screen.
        compose.onNode(matcher).performScrollTo().assertIsDisplayed()
    }

    private fun find(@StringRes id: Int) = find(compose.activity.getString(id))

    private fun tap(@StringRes id: Int) {
        find(id).assertHeightIsAtLeast(48.dp).performClick()
        compose.waitForIdle()
    }

    private fun plural(id: Int, count: Int) = compose.activity.resources.getQuantityString(id, count, count)

    @Test
    fun saysWhatStaysAndWhy() {
        show()
        find(plural(R.plurals.similar_groups_marked, 2))
        tap(R.string.bin_move)
        val live = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
        compose.onNode(live).assertExists()
        find(plural(R.plurals.stay_last_copy, 1))
        find(plural(R.plurals.stay_unreadable, 1))
        // File 3 has the size of the others, so it can be a copy of file 4.
        find(plural(R.plurals.bin_unsure, 1))
        tap(R.string.bin_unmark_staying)
        assertEquals(listOf(items[0], items[2]), unmarked)
        tap(R.string.bin_move)
        tap(R.string.bin_move_rest)
        assertEquals(listOf(2L, 4L), (session.state.value.step as TrashStep.Asking).items.map { it.id })
        // While the system asks, nothing else can be started here.
        compose.onNode(hasText(compose.activity.getString(R.string.bin_move))).assertDoesNotExist()
    }

    @Test
    fun warnsAboutALostCopyAndOffersToRestore() {
        choices = Choices(mapOf(items[1].key to Mark(items[1], Choice.BIN)))
        entries = listOf(TrashEntry(items[1], items[0], Asked.TRASH))
        places[items[1].key] = Place.BIN
        lost = true
        show()
        compose.runOnUiThread { session.resume() }
        find(plural(R.plurals.bin_moved, 1))
        find(plural(R.plurals.bin_unsafe, 1))
        tap(R.string.bin_unsafe_restore)
        assertEquals(TrashStep.Asking(listOf(items[1]), Asked.RESTORE), session.state.value.step)
    }

    @Test
    fun tellsWhatItCannotKnow() {
        entries = listOf(TrashEntry(items[3], null, Asked.TRASH))
        places[items[3].key] = Place.AWAY
        show()
        compose.runOnUiThread { session.answered() }
        find(plural(R.plurals.bin_unknown, 1))
        compose.onNode(hasText(compose.activity.getString(R.string.bin_refused))).assertDoesNotExist()
        find(plural(R.plurals.bin_away, 1))
        tap(R.string.bin_forget)
        assertEquals(emptyList<TrashEntry>(), entries)
        compose.onNode(hasText(compose.activity.getString(R.string.bin_forget))).assertDoesNotExist()
        damaged = true
        compose.runOnUiThread { session.resume() }
        find(R.string.bin_list_lost)
        missing = MissingMedia(detached = setOf("other"))
        tap(R.string.bin_move)
        find(R.string.bin_incomplete)
        // The way out for marks of another day.
        tap(R.string.bin_unmark)
        assertEquals(items, unmarked)
        assertEquals(TrashStep.Idle, session.state.value.step)
    }

    @Test
    fun explainsThePermissionBeforeAsking() {
        location = false
        show()
        find(R.string.location_reason)
        find(R.string.location_without)
        tap(R.string.location_ask)
        assertEquals(1, asked)
        find(R.string.access_settings)
    }

    @Test
    fun withoutASystemBinThereIsNoCommand() {
        bin = false
        show()
        find(R.string.bin_unsupported)
        for (id in listOf(R.string.bin_move, R.string.location_ask, R.string.bin_restore_all)) {
            compose.onNode(hasText(compose.activity.getString(id))).assertDoesNotExist()
        }
        assertTrue(session.close())
        assertFalse(session.state.value.open)
    }
}
