package com.example.myapplication12.core

/** A hint has its own sid. A timeout returning original bytes must not pin the later playback. */
internal class StreamWarmup {
    private var nextAllowed = 0L
    private val recent = LinkedHashMap<String, Long>()

    fun reserve(url: String, mode: String, nowMs: Long): Boolean {
        if (mode !in setOf("auto", "lite") || nowMs < nextAllowed) return false
        val key = "$mode $url"
        if (nowMs < (recent[key] ?: 0L)) return false
        nextAllowed = nowMs + 15_000L
        recent[key] = nowMs + 600_000L
        if (recent.size > 24) recent.remove(recent.keys.first())
        return true
    }

    fun nearEnd(position: Double, duration: Double, rate: Float): Boolean =
        position >= 8.0 && (duration - position) / rate in 4.0..45.0
}
