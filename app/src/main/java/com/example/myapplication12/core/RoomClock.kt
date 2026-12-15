package com.example.myapplication12.core

/** Map monotonic client time onto server time. Ignore late outliers rather than moving the song. */
class RoomClock {
    private var offsetMs: Long? = null
    private var bestMs = Long.MAX_VALUE
    var rttMs: Long = 0L
        private set

    fun anchor(serverMs: Long, localMs: Long) {
        if (serverMs > 0 && offsetMs == null) offsetMs = serverMs - localMs
    }

    fun sample(sentMs: Long, receivedMs: Long, serverMs: Long) {
        val roundTrip = receivedMs - sentMs
        if (roundTrip !in 0L..8000L || serverMs <= 0L) return
        rttMs = roundTrip
        if (bestMs != Long.MAX_VALUE && roundTrip > bestMs * 2 + 80) {
            bestMs += 40
            return
        }
        val estimate = serverMs - receivedMs + roundTrip / 2
        val last = offsetMs
        offsetMs = if (last == null || bestMs == Long.MAX_VALUE) estimate else last + (estimate - last) / 4
        bestMs = minOf(bestMs, roundTrip)
    }

    fun now(localMs: Long, wallMs: Long) = offsetMs?.let { localMs + it } ?: wallMs

    fun target(state: RemoteState, localMs: Long, wallMs: Long): Double {
        val elapsed = (now(localMs, wallMs) - state.ts).coerceIn(0L, if (state.explicit) 120000L else 15000L)
        return (state.time + if (state.playing && !state.loading) elapsed / 1000.0 * state.rate else 0.0).coerceAtLeast(0.0)
    }
}
