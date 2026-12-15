package com.example.myapplication12

import com.example.myapplication12.core.LibraryRecovery
import com.example.myapplication12.core.Playlist
import com.example.myapplication12.core.Song
import org.junit.Assert.*
import org.junit.Test

class LibraryRecoveryTest {
    private val first = Song(0, "One", "/music/01.mp3", compactTags = true)
    private val second = Song(1, "Two", "/music/02.mp3", compactTags = true)
    private val list = Playlist("music", listOf(first, second))
    private val shared = Playlist("yhDemo_public", listOf(first.copy(src = "/yhDemo_public/01.mp3")),
        "Shared", kind = "user", owner = "Demo")

    @Test fun offlineKeepsUnplayedSongsAndOrder() {
        val recent = list.copy(songs = listOf(second.copy(index = 0)))
        assertEquals(listOf(list, shared), LibraryRecovery.offline(listOf(list, shared), listOf(recent)))
        assertEquals(listOf(recent), LibraryRecovery.offline(emptyList(), listOf(recent)))
    }

    @Test fun legacyProbeNeverDropsAnUnreachableUserDirectory() {
        assertEquals(listOf(list, shared), LibraryRecovery.merge(listOf(list), listOf(shared), false))
        assertEquals(listOf(list), LibraryRecovery.merge(listOf(list), listOf(shared), true))
    }

    @Test fun anIndexIsNotAnEmptySongList() {
        val index = list.copy(songs = emptyList(), name = "New", songCount = 0)
        assertEquals(index.copy(songs = list.songs), LibraryRecovery.merge(listOf(index), listOf(list), true).single())
        val private = shared.copy(isPublic = false, urlQuery = "?u=Demo", songs = emptyList())
        assertTrue(LibraryRecovery.merge(listOf(private), listOf(shared), true).single().songs.isEmpty())
        assertTrue(LibraryRecovery.offline(listOf(private), listOf(shared)).single().songs.isEmpty())
    }
}
