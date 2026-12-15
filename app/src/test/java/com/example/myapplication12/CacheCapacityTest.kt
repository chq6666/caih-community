package com.example.myapplication12

import com.example.myapplication12.core.CacheCapacity
import org.junit.Assert.*
import org.junit.Test

class CacheCapacityTest {
    @Test fun wholeMegabytesAndExactGigabytes() {
        assertEquals(2048, CacheCapacity.DEFAULT_MB)
        assertEquals("2 GB", CacheCapacity.label(CacheCapacity.DEFAULT_MB))
        assertEquals("512 MB", CacheCapacity.label(512))
        assertEquals("1536 MB", CacheCapacity.label(1536))
        assertEquals("8 GB", CacheCapacity.label(8192))
        assertEquals(8_589_934_592L, CacheCapacity.parseMb(" 8192 ")!! * CacheCapacity.MB)
        assertEquals(1, CacheCapacity.parseMb("1"))
    }

    @Test fun invalidTextCannotSetOrOverflowLimit() {
        listOf("", " ", "0", "-1", "+12", "1.2", "1 GB", "2147483648", "9".repeat(40)).forEach {
            assertNull(it, CacheCapacity.parseMb(it))
        }
    }
}
