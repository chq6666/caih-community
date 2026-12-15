package com.example.myapplication12

import com.example.myapplication12.core.Playlist
import com.example.myapplication12.core.Song
import com.example.myapplication12.media.PlaylistSnapshotStore
import java.io.File
import java.io.IOException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PlaylistSnapshotStoreTest {
    @get:Rule val folder = TemporaryFolder()
    private val root get() = File(folder.root, "library")
    private val server = "https://music.example.org/player"
    private val user = "小北"
    private val query = "?u=%E5%B0%8F%E5%8C%97"
    private val library = Playlist("music", emptyList(), "新歌", songCount = 2)
    private val tracks = listOf(
        Song(7, "夜雨 🌙", "/music/%E5%A4%9C%E9%9B%A8%20%F0%9F%8C%99.MP3", compactTags = true),
        Song(3, "A + B", "/music/A%20%2B%20B.flac"),
    )
    private val mine = Playlist(
        "yh小北_星", emptyList(), "星", "user", user, isPublic = false, songCount = 1, urlQuery = query,
    )
    private val privateSong = Song(0, "月", "/yh%E5%B0%8F%E5%8C%97_%E6%98%9F/%E6%9C%88.m4a", query, true)
    private fun store() = PlaylistSnapshotStore(root)
    private fun files() = root.walkTopDown().filter { it.isFile }.toSet()

    @Test fun restartingRestoresOrderNamesIndicesQualityAndPrivateQuery() {
        val disk = store()
        disk.saveIndex(server, user, listOf(mine, library))
        disk.saveSongs(server, user, library, tracks)
        disk.saveSongs(server, user, mine, listOf(privateSong))
        assertEquals(
            listOf(mine.copy(songs = listOf(privateSong)), library.copy(songs = tracks)),
            store().read(server, user),
        )

        // A metadata refresh succeeded, but the next track request timed out.
        val renamed = library.copy(name = "本周精选", songCount = 0)
        disk.saveIndex(server, user, listOf(renamed, mine))
        assertEquals(
            listOf(renamed.copy(songs = tracks), mine.copy(songs = listOf(privateSong))),
            store().read(server, user),
        )
    }

    @Test fun successfulEmptyResultsReplaceOldDataWithoutRevivingDeletedSongs() {
        val disk = store()
        disk.saveIndex(server, user, listOf(library.copy(songs = tracks)))
        assertEquals(tracks, store().read(server, user).single().songs)
        disk.saveSongs(server, user, library, emptyList())
        assertEquals(listOf(library.copy(songCount = 0)), store().read(server, user))
        disk.saveSongs(server, user, library, tracks)
        disk.saveIndex(server, user, emptyList())
        disk.saveSongs(server, user, library, tracks) // delayed response to a removed playlist
        assertTrue(store().read(server, user).isEmpty())
        disk.saveIndex(server, user, listOf(library))
        assertEquals(listOf(library), store().read(server, user))
    }

    @Test fun serverPathAndUsernameEachIsolatePublicAndPrivateSnapshots() {
        val disk = store()
        val other = "$server/other"
        val userB = "guest"
        val privateList = mine.copy(songs = listOf(privateSong))
        disk.saveIndex(server, user, listOf(privateList, library.copy(songs = tracks)))
        assertTrue(disk.read(other, user).isEmpty())
        assertTrue(disk.read(server, userB).isEmpty())
        val here = library.copy(songs = tracks.take(1))
        val there = library.copy(songs = tracks.takeLast(1))
        disk.saveIndex(server, userB, listOf(here, privateList))
        disk.saveIndex(other, user, listOf(there))
        assertEquals(listOf(here), store().read(server, userB))
        assertEquals(listOf(there), store().read(other, user))
        assertEquals(listOf(privateList, library.copy(songs = tracks)), store().read(server, user))
        assertTrue(store().read(server, "").isEmpty())
    }

    @Test fun anotherOwnersPublicPlaylistDisappearsWhenMadePrivate() {
        val disk = store()
        val shared = Playlist("yhSam_pop", emptyList(), "Pop", "user", "Sam")
        val songs = listOf(Song(0, "S", "/yhSam_pop/S.mp3"))
        disk.saveIndex(server, user, listOf(shared, library))
        disk.saveSongs(server, user, shared, songs)
        assertEquals(songs, disk.read(server, user).first().songs)
        disk.saveIndex(server, user, listOf(shared.copy(isPublic = false), library))
        disk.saveSongs(server, user, shared, songs)
        assertEquals(listOf(library), store().read(server, user))
        disk.saveIndex(server, user, listOf(shared))
        assertEquals(listOf(shared), store().read(server, user))
    }

    @Test fun unsafeIdsSourcesAndQueriesDoNotBecomePlayable() {
        val disk = store()
        disk.saveIndex(server, user, listOf(
            library, mine, library.copy(id = "../music"), library.copy(id = "yhSam_pop"),
            mine.copy(id = "yhSam_bad", urlQuery = "?u=Sam"),
        ))
        val bad = listOf(
            "https://other.example.org/music/S.mp3", "//other.example.org/music/S.mp3",
            "/music1/S.mp3", "/music/../music1/S.mp3", "/music/%2e%2e%2fS.mp3",
            "/music/nested%2FS.mp3", "/music/sub%5CS.mp3", "/music/.hidden.mp3",
            "/music/S.mp3?u=Sam", "/music/S.mp3#ref", "/music/a%00.mp3", "/music/a%XX.mp3",
            "/music/S.exe", "/music/C%3Adrives.mp3",
        ).map { tracks[0].copy(src = it) }
        disk.saveSongs(server, user, library, bad + tracks[0].copy(urlQuery = "?u=Sam") + tracks[1])
        disk.saveSongs(server, user, mine, listOf(privateSong.copy(urlQuery = "?u=Sam")))
        assertEquals(listOf(library.copy(songs = tracks.takeLast(1)), mine), store().read(server, user))
    }

    @Test fun brokenTrackFileAffectsOnlyItsOwnPlaylistAndCanBeRefetched() {
        val disk = store()
        disk.saveIndex(server, user, listOf(library, mine))
        val before = files()
        disk.saveSongs(server, user, library, tracks)
        val damaged = (files() - before).single()
        disk.saveSongs(server, user, mine, listOf(privateSong))
        val bytes = damaged.readBytes()
        bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte()
        damaged.writeBytes(bytes)
        val expected = mine.copy(songs = listOf(privateSong))
        assertEquals(listOf(library, expected), store().read(server, user))
        disk.saveSongs(server, user, library, tracks)
        assertEquals(listOf(library.copy(songs = tracks), expected), store().read(server, user))
    }

    @Test fun brokenIndexNeverExposesOrphanedTracksOrPollutesAnotherUser() {
        val disk = store()
        disk.saveIndex(server, user, listOf(library))
        val index = files().single()
        disk.saveSongs(server, user, library, tracks)
        disk.saveIndex(server, "other", listOf(library))
        index.writeBytes(index.readBytes().copyOf(9))
        assertTrue(store().read(server, user).isEmpty())
        assertEquals(listOf(library), store().read(server, "other"))
        disk.saveIndex(server, user, listOf(library))
        assertEquals(listOf(library), store().read(server, user))
    }

    @Test fun failedWritesLeaveEarlierSuccessfulResponsesReadable() {
        val disk = store()
        disk.saveIndex(server, user, listOf(library.copy(songs = tracks)))
        val oversized = "x".repeat(70_000)
        assertThrows(IOException::class.java) {
            disk.saveIndex(server, user, listOf(library.copy(name = oversized)))
        }
        assertEquals(listOf(library.copy(songs = tracks)), store().read(server, user))
        val renamed = library.copy(name = "精选")
        disk.saveIndex(server, user, listOf(renamed))
        assertThrows(IOException::class.java) {
            disk.saveSongs(server, user, renamed, listOf(tracks.first().copy(name = oversized)))
        }
        assertEquals(listOf(renamed.copy(songs = tracks)), store().read(server, user))
    }

    @Test fun clearRemovesEveryScopeAndLeavesUnrelatedFilesAlone() {
        val disk = store()
        disk.clear()
        disk.saveIndex(server, user, listOf(mine.copy(songs = listOf(privateSong))))
        disk.saveIndex("$server/other", "guest", listOf(library.copy(songs = tracks)))
        val sibling = File(root, "other").apply { writeText("保留") }
        disk.clear()
        disk.clear()
        assertEquals(setOf(sibling), files())
        assertEquals("保留", sibling.readText())
        assertTrue(store().read(server, user).isEmpty())
        assertTrue(store().read("$server/other", "guest").isEmpty())
    }
}
