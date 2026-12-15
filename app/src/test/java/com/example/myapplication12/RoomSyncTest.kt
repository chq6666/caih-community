package com.example.myapplication12

import com.example.myapplication12.core.*
import com.example.myapplication12.net.PlaylistApi
import com.example.myapplication12.net.ServerApi
import org.junit.Assert.*
import org.junit.Test

class RoomSyncTest {
    private val state = RemoteState("music", 2, 40.0, true, 1.25f, 500000L,
        explicit = true, pulse = true, revision = 10)

    @Test fun roundTripOffsetUsesMonotonicTimeAndRejectsJitter() {
        val clock = RoomClock()
        clock.anchor(500000L, 8100L)
        clock.sample(8000L, 8200L, 500000L)
        assertEquals(200L, clock.rttMs)
        assertEquals(41.25, clock.target(state, 9100L, 100000000L), 0.001)
        clock.sample(9100L, 11500L, 520000L)
        assertEquals(502000L, clock.now(10100L, -100000000L))
        assertEquals(40.0, clock.target(state.copy(playing = false), 12300L, 891L), 0.0)
        assertEquals(40.0, clock.target(state, 100L, 0L), 0.0)
    }

    @Test fun startupAndBufferWaitAreNotElapsedPlayback() {
        val clock = RoomClock()
        clock.anchor(500000L, 600L)
        val loading = state.copy(loading = true, pulse = false)
        assertEquals(40.0, clock.target(loading, 4000L, 0L), 0.0)
        assertEquals(40.5, clock.target(state.copy(ts = 503000L), 4000L, 0L), 0.001)
    }

    @Test fun explicitPauseAtZeroIsNotALegacyLoadingSample() {
        val pause = state.copy(playing = false, time = 0.0, pulse = false)
        val local = RemoteSyncPolicy.Local(index = 1, isPlaying = true, positionSec = 50.0)
        assertEquals(RemoteSyncPolicy.Decision.PAUSE, RemoteSyncPolicy.decide(pause, local))
        assertTrue(RemoteSyncPolicy.alignment(pause, 0.0, 52.0, true, false, 120, 300).seek)
        assertEquals(RemoteSyncPolicy.Decision.PLAY, RemoteSyncPolicy.decide(pause.copy(explicit = false), local))
    }

    @Test fun smallDriftIsSmoothedLargeDriftSeeksOnceAndBufferingIsLeftAlone() {
        fun adjust(gap: Double, buffering: Boolean = false, since: Long = 6500, latency: Long = 100) =
            RemoteSyncPolicy.alignment(state, 40.0 + gap, 40.0, true, buffering, since, latency)
        assertEquals(RemoteSyncPolicy.Alignment(), adjust(0.12))
        assertEquals(RemoteSyncPolicy.Alignment(), adjust(0.28, latency = 1100))
        assertEquals(1.025f, adjust(0.7).speedFactor, 0.0001f)
        assertEquals(0.975f, adjust(-0.7).speedFactor, 0.0001f)
        assertFalse(adjust(1.0).seek)
        assertTrue(adjust(2.0).seek)
        assertFalse(adjust(2.0, buffering = true).seek)
        assertFalse(adjust(-3.0, since = 3000L).seek)
    }

    @Test fun pendingEchoAndReplayBecomeOneMessageInRoomOrder() {
        val pending = ChatMessage(0L, "x", "我", "hi", 10L)
        val echo = pending.copy(id = 4L, sentAt = 101L)
        val peer = pending.copy(user = "朋友", id = 3L, sentAt = 99L)
        var chat = listOf(pending)
        listOf(echo, peer, echo).forEach { chat = ChatTimeline.merge(chat, it) }
        assertEquals(listOf(peer, echo), chat)
        repeat(120) { chat = ChatTimeline.merge(chat, echo.copy(id = 5L + it, clientId = "m$it")) }
        assertEquals(100, chat.size)
        assertEquals(124L, chat.last().id)
    }

    @Test fun privateStreamKeepsOwnerAndLegacyServerKeepsUnmodifiedAddress() {
        val modern = PlaylistApi.parseSongs("""<li data-src="/yhA_B/a.mp3" data-tags="1">a</li>""", "?u=A").single()
        assertTrue(modern.streamUrl("lite", "key").endsWith("/yhA_B/a.mp3?u=A&stream=lite&sid=key"))
        assertTrue(modern.tagUrl.endsWith("/tags/yhA_B/a.mp3?u=A"))
        val old = modern.copy(compactTags = false)
        assertEquals(old.url, old.tagUrl)
        assertEquals(old.url, old.streamUrl("auto", "key"))
    }

    @Test fun emptyDefaultAndNonConsecutivePlaylistsRemainAvailableForCloudImport() {
        val lists = listOf(
            ServerApi.IndexEntry("music", "server", "music", "server", true, 0),
            ServerApi.IndexEntry("music3", "server", "music3", "server", true, 3),
            ServerApi.IndexEntry("yhB_private", "user", "private", "B", false, 3),
        )
        assertEquals(listOf("music", "music3"), ServerApi.mergePlaylists(emptyList(), lists, "A").map { it.id })
    }
}
