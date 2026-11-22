package labs.rtensor.music

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import labs.rtensor.music.data.LibraryStore
import labs.rtensor.music.data.ListeningHistory
import labs.rtensor.music.data.PlayEvent
import labs.rtensor.music.data.Track
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** Each signed-in profile keeps its own listening history and last play on this device. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AccountHistoryScopeTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun yt(n: Int, title: String = "Song $n") = "%011d".format(n).let { id ->
        Track("yt:$id", title, "Artist $n", "https://www.youtube.com/watch?v=$id", "https://i.ytimg.com/vi/$id/hq.jpg", 200_000L + n)
    }

    @Before fun clearLocalHistory() {
        context.getSharedPreferences("music_library", Context.MODE_PRIVATE).edit().clear().commit()
        context.filesDir.listFiles()?.filter { it.name.startsWith("listening-history") }?.forEach { it.delete() }
    }

    @Test fun historyIsSeparatePerAccountWhileSavedStaysShared() {
        val first = LibraryStore(context).apply { accountScope = "account-a" }
        val second = LibraryStore(context).apply { accountScope = "account-b" }
        first.writeTracks("history", listOf(yt(1)))
        first.writeTracks("saved", listOf(yt(1)))
        second.writeTracks("history", listOf(yt(2)))

        assertEquals(listOf("yt:00000000001"), first.tracks("history").map(Track::id))
        assertEquals(listOf("yt:00000000002"), second.tracks("history").map(Track::id))
        assertEquals(listOf("yt:00000000001"), second.tracks("saved").map(Track::id))
    }

    @Test fun lastPlayIsSeparatePerAccount() {
        val first = LibraryStore(context).apply { accountScope = "account-a" }
        first.lastTrack = yt(1).json().toString()
        first.lastPositionMs = 42_000
        val second = LibraryStore(context).apply { accountScope = "account-b" }
        assertEquals("", second.lastTrack)
        assertEquals(0L, second.lastPositionMs)
        second.lastTrack = yt(2).json().toString()
        assertEquals(yt(1).json().toString(), first.lastTrack)
        assertEquals(42_000L, first.lastPositionMs)
    }

    @Test fun legacyHistoryMovesToTheFirstSignedInAccountOnly() {
        val legacy = LibraryStore(context)
        legacy.writeTracks("history", listOf(yt(3)))
        legacy.lastTrack = yt(3).json().toString()

        val first = LibraryStore(context).apply { accountScope = "account-a" }
        first.migrateHistory("account-a")
        assertEquals(listOf("yt:00000000003"), first.tracks("history").map(Track::id))
        assertEquals(yt(3).json().toString(), first.lastTrack)
        assertTrue("The shared history is gone once it was adopted", legacy.tracks("history").isEmpty())

        val second = LibraryStore(context).apply { accountScope = "account-b" }
        second.migrateHistory("account-b")
        assertTrue("A second account never inherits the first account's history", second.tracks("history").isEmpty())
        assertEquals("", second.lastTrack)
    }

    @Test fun listeningHistoryFilesAreSeparateAndTheLegacyOneMovesOnce() {
        ListeningHistory(context).add(PlayEvent(yt(1), 1_000, 60_000, false))
        assertTrue(File(context.filesDir, "listening-history.json").exists())

        val first = ListeningHistory.forScope(context, "account-a")
        assertEquals(1, first.events.size)
        assertFalse(File(context.filesDir, "listening-history.json").exists())

        val second = ListeningHistory.forScope(context, "account-b")
        assertTrue(second.events.isEmpty())
        second.add(PlayEvent(yt(2), 2_000, 60_000, false))
        assertEquals(1, ListeningHistory.forScope(context, "account-a").events.size)
        assertEquals(1, ListeningHistory.forScope(context, "account-b").events.size)
    }
}
