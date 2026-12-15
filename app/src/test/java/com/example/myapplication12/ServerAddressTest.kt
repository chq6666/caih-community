package com.example.myapplication12

import com.example.myapplication12.core.Config
import com.example.myapplication12.core.ServerAddress
import com.example.myapplication12.net.PlaylistApi
import org.junit.Assert.*
import org.junit.Test

class ServerAddressTest {
    @Test fun normalizesOriginsAndSupportsReverseProxyPrefixes() {
        assertEquals("http://192.168.1.3:31415", ServerAddress.parse(" 192.168.1.3:31415/ "))
        assertEquals("https://music.example.org", ServerAddress.parse("HTTPS://Music.example.ORG:443/"))
        assertEquals("http://localhost", ServerAddress.parse("http://localhost:80/"))
        assertEquals("https://music.example.org/a-1/B_2", ServerAddress.parse("https://music.example.org/a-1/B_2/"))
        assertEquals("https://[::1]:4443", ServerAddress.parse("https://[::1]:4443"))
        assertEquals("wss://[::1]:4443/player/listen", ServerAddress.socket("https://[::1]:4443/player"))
        assertEquals("ws://localhost/listen", ServerAddress.socket("http://localhost"))
        assertEquals("", ServerAddress.socket(""))
    }

    @Test fun refusesInvalidOrAmbiguousAddresses() {
        listOf("", "  ", "http://", "https:/oops", "ftp://music", "https://host?a", "http://host/#top",
            "http://u:p@host", "host:", "192.168.1.2:99999", "http://host:0", "example.org:invalid",
            "https://example.org/../api", "https://example.org/a//b", "http://host/%2E", "http://bad host",
            "https://user@host", "//server.local", "https://host\\evil").forEach {
            assertNull(it, ServerAddress.parse(it))
        }
    }

    @Test fun oldRequestsNeverFollowNewServerOrUpdateTwoSwitchesLater() {
        val previous = Config.BASE_URL
        try {
            val first = "https://a.example.org/app"
            Config.select(first)
            val snapshot = Config.session
            Config.runFor(snapshot) {
                Config.select("https://b.example.org")
                assertEquals("$first/music-list/music", PlaylistApi.musicListUrl("music"))
                assertEquals("wss://a.example.org/app/listen", Config.WS_URL)
            }
            assertEquals("https://b.example.org", Config.BASE_URL)
            Config.select(first)
            assertNotSame(snapshot, Config.session)
            Config.runFor(snapshot) { fail("stale work ran on the new session") }
        } finally {
            Config.select(previous)
        }
    }
}
