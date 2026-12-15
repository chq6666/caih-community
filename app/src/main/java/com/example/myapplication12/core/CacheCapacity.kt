package com.example.myapplication12.core

/** Cache limits are saved in whole MB. Keep byte arithmetic in Long, including the 2 GB default. */
internal object CacheCapacity {
    const val MB = 1024L * 1024
    const val DEFAULT_MB = 2048

    fun parseMb(input: String): Int? =
        input.trim().takeIf { it.all { ch -> ch in '0'..'9' } }?.toIntOrNull()?.takeIf { it > 0 }

    fun label(mb: Int) = if (mb % 1024 == 0) "${mb / 1024} GB" else "$mb MB"
}
