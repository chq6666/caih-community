package com.example.myapplication12

import com.example.myapplication12.core.ShuffleOrder
import com.example.myapplication12.core.StreamWarmup
import com.example.myapplication12.net.Http
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Random
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class StreamWarmupTest {
    @Test fun duplicateHintsAreBoundedAndOriginalIsNeverWarmed() {
        val hints = StreamWarmup()
        assertFalse(hints.reserve("a", "original", 0))
        assertTrue(hints.reserve("a", "auto", 5))
        assertFalse(hints.reserve("b", "lite", 10_000))
        assertFalse(hints.reserve("a", "auto", 15_006))
        assertTrue(hints.reserve("b", "auto", 15_007))
        assertTrue(hints.reserve("a", "lite", 31_000))
        assertTrue(hints.reserve("a", "auto", 600_006))
        assertFalse(hints.nearEnd(0.0, 30.0, 1f))
        assertFalse(hints.nearEnd(100.0, 240.0, 1f))
        assertTrue(hints.nearEnd(130.0, 200.0, 2f))
        assertFalse(hints.nearEnd(199.0, 200.0, 1f))
    }

    @Test fun lookingAheadDoesNotAdvanceShuffleOrStartANewRound() {
        val order = ShuffleOrder(Random(3))
        order.rebuild(4, 0, true)
        var current = 0
        repeat(3) {
            val prediction = order.peekNext()
            assertEquals(prediction, order.peekNext())
            current = order.nextAfter(current)
            assertEquals(prediction, current)
        }
        assertNull(order.peekNext())
    }

    @Test fun preparationUsesOnlyHeadAndDoesNotFollowExternalRedirects() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5000
            val result = CompletableFuture.supplyAsync {
                server.accept().use {
                    val line = it.getInputStream().bufferedReader().readLine()
                    it.getOutputStream().write(("HTTP/1.1 302 Found\r\nLocation: /other\r\n" +
                        "Content-Length: 0\r\nConnection: close\r\n\r\n").toByteArray())
                    line
                }
            }
            assertFalse(Http.warmStream("http://127.0.0.1:" + server.localPort + "/song"))
            assertEquals("HEAD /song HTTP/1.1", result.get(6, TimeUnit.SECONDS))
        }
    }
}
