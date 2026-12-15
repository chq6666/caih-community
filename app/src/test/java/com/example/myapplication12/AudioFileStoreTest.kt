package com.example.myapplication12

import com.example.myapplication12.core.Song
import com.example.myapplication12.media.AudioFileStore
import com.example.myapplication12.media.AudioIdentity
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AudioFileStoreTest {
    @get:Rule val folder = TemporaryFolder()
    private val dir get() = File(folder.root, "playback")
    private val server = "https://music.example.org/app"
    private val song = Song(0, "山风 🎧", "/music/01%20track.mp3", compactTags = true)
    private val audio = ByteArray(1024) { (it % 251).toByte() }
    private val tags = "[00:01.00]第一句".toByteArray()

    private fun key(song: Song = this.song, mode: String = "auto") = AudioIdentity.of(server, song, mode)
    private fun file(id: AudioIdentity, ext: String) = File(dir, "${id.id}.$ext")
    private fun store() = AudioFileStore(dir).apply { initialize() }
    private fun store(limit: Long) = AudioFileStore(dir, limit).apply { initialize() }
    private fun save(store: AudioFileStore, id: AudioIdentity, etag: String? = "\"revision-1\""): AudioFileStore.Entry {
        val entry = AudioFileStore.Entry(id, song.name, audio.size.toLong(), etag)
        assertTrue(store.publish(store.temp().apply { writeBytes(audio) }, entry))
        return entry
    }

    @Test fun anInterruptedSeekRetainsOnlyTheContiguousPrefixAndNeverReplacesACompleteCopy() {
        val disk = AudioFileStore(dir).apply { initialize() }
        val data = ByteArray(96 * 1024) { (it % 197).toByte() }
        val prefix = 32 * 1024L
        val entry = AudioFileStore.Entry(key(), song.name, data.size.toLong(), null)
        val temp = disk.temp().apply { writeBytes(data) }
        assertTrue(disk.publishPrefix(temp, entry, prefix))
        val item = requireNotNull(disk.find(key()))
        assertTrue(item.partial)
        assertEquals(prefix, item.size)
        assertArrayEquals(data.copyOf(prefix.toInt()), disk.open(item)!!.use { it.readBytes() })
        assertFalse(disk.publishPrefix(temp, entry, prefix / 2))
        assertTrue(disk.publish(temp, entry))
        assertFalse(disk.publishPrefix(disk.temp().apply { writeBytes(data) }, entry, prefix))
        assertEquals(entry, store().find(key()))
    }

    @Test fun storageKeysIgnoreSessionAndDisplayOrderButSeparateServerOwnerPathAndQuality() {
        val renamed = song.copy(index = 8, name = "新显示名")
        assertNotEquals(song.streamUrl("auto", "session-A"), renamed.streamUrl("auto", "session-B"))
        assertEquals(key(), key(renamed))
        assertEquals(key().id, key(renamed).id)
        val privateSong = song.copy(src = "/yhuser_list/track.mp3", urlQuery = "?u=alice")
        val variants = listOf(
            key(), key(mode = "lite"), key(mode = "original"),
            AudioIdentity.of("https://other.example.org/app", song, "auto"),
            AudioIdentity.of("$server/other", song, "auto"),
            key(song.copy(src = "/music1/01%20track.mp3")),
            key(privateSong), key(privateSong.copy(urlQuery = "?u=bob")), key(privateSong.copy(urlQuery = "")),
        )
        assertEquals(variants.size, variants.map { it.id }.toSet().size)
        assertTrue(key().publicLibrary)
        assertFalse(key(privateSong).publicLibrary)
        val legacy = song.copy(compactTags = false)
        assertEquals(key(legacy, "original"), key(legacy, "lite"))
        assertNotEquals(key(legacy), key(mode = "original"))
    }

    @Test fun reopeningRecoversCommittedBytesTagsAndValidationState() {
        val first = store()
        val item = save(first, key())
        first.writeTags(item.key, tags)
        val noTag = save(first, key(mode = "lite"), etag = null)
        val restored = store()
        val snapshot = restored.snapshot()
        assertEquals(setOf(item, noTag), snapshot.entries.values.toSet())
        assertEquals(dir.listFiles()!!.sumOf { it.length() }, snapshot.bytes)
        assertTrue(snapshot.bytes > 2 * item.size + tags.size)
        assertArrayEquals(tags, restored.readTags(item.key))
        assertNull(restored.readTags(noTag.key))
        val found = requireNotNull(restored.find(item.key))
        assertArrayEquals(audio, restored.open(found)!!.use { it.readBytes() })
        val old = 1_600_000_000_000L
        assertTrue(file(item.key, "info").setLastModified(old))
        restored.markValidated(item.key)
        assertTrue(restored.validatedAt(item.key) > old)
    }

    @Test fun interruptedTransfersAndCorruptMetadataAreDiscardedAtStartup() {
        val original = store()
        val valid = save(original, key())
        val interrupted = original.temp().apply { writeBytes(audio.copyOf(64)) }
        assertFalse(original.publish(interrupted, valid.copy(key = key(mode = "lite"))))
        assertTrue(original.snapshot().bytes >= valid.size + interrupted.length())
        val orphan = save(original, key(mode = "lite"))
        assertTrue(file(orphan.key, "info").delete())
        val corrupt = save(original, key(mode = "original"))
        original.writeTags(corrupt.key, tags)
        file(corrupt.key, "info").writeBytes(byteArrayOf(1, 2))
        val restored = store()
        assertEquals(mapOf(valid.key to valid), restored.snapshot().entries)
        assertEquals(setOf(file(valid.key, "audio"), file(valid.key, "info")), dir.listFiles()!!.toSet())
    }

    @Test fun changedLengthNeverPlaysAndMissingFilesAreRemovedFromUsage() {
        val disk = store()
        val short = save(disk, key())
        disk.writeTags(short.key, tags)
        file(short.key, "audio").writeBytes(audio.copyOf(4))
        assertNull(disk.open(short))
        assertNull(disk.find(short.key))
        assertNull(disk.readTags(short.key))
        val missing = save(disk, key())
        assertTrue(file(missing.key, "audio").delete())
        assertEquals(0L, disk.snapshot().bytes)
        val tooLong = save(disk, key())
        file(tooLong.key, "audio").appendBytes(byteArrayOf(0))
        assertEquals(0L, store().snapshot().bytes)
    }

    @Test fun replacingAnEntryInvalidatesOldHandlesAndArtwork() {
        val disk = store()
        val previous = save(disk, key())
        disk.writeTags(previous.key, tags)
        val latest = save(disk, key(), etag = "\"new\"")
        assertNull(disk.open(previous))
        assertNull(disk.readTags(latest.key))
        assertEquals(latest, disk.find(latest.key))
        assertArrayEquals(audio, disk.open(latest)!!.use { it.readBytes() })
    }

    @Test fun defaultLimitAllowsTwoGiBWithoutIntegerOverflow() {
        val disk = store()
        val twoGiB = 2_147_483_648L
        assertEquals(twoGiB, disk.limit)
        assertTrue(disk.reserve(twoGiB))
        assertFalse(disk.reserve(twoGiB + 1))
    }

    @Test fun growingTheLimitKeepsSongsAndTagsAndAllowsLargerReservations() {
        val disk = store(limit = 4096)
        val item = save(disk, key())
        disk.writeTags(item.key, tags)
        val before = disk.snapshot()
        disk.resize(4_294_967_296L)
        assertEquals(4_294_967_296L, disk.limit)
        assertTrue(disk.reserve(2_147_483_648L))
        assertEquals(before, disk.snapshot())
        assertArrayEquals(audio, disk.open(requireNotNull(disk.find(item.key)))!!.use { it.readBytes() })
        assertArrayEquals(tags, disk.readTags(item.key))
    }

    @Test fun nonPositiveLimitsAreRejectedWithoutDeletingMusic() {
        val disk = store(limit = 4096)
        save(disk, key())
        val before = disk.snapshot()
        for (invalid in listOf(0L, -1L)) {
            assertThrows(IllegalArgumentException::class.java) { AudioFileStore(dir, invalid) }
            assertThrows(IllegalArgumentException::class.java) { disk.resize(invalid) }
            assertEquals(4096L, disk.limit)
            assertEquals(before, disk.snapshot())
        }
    }

    @Test fun shrinkingByOneByteCountsTagsAndIndexAndImmediatelyEvictsLeastRecentlyPlayed() {
        val disk = store()
        val replayed = save(disk, key())
        val oldest = save(disk, key(mode = "lite"))
        val newer = save(disk, key(mode = "original"))
        disk.writeTags(replayed.key, tags)
        disk.writeTags(oldest.key, tags)
        assertTrue(file(replayed.key, "audio").setLastModified(1_600_000_000_000L))
        assertTrue(file(oldest.key, "audio").setLastModified(1_601_000_000_000L))
        assertTrue(file(newer.key, "audio").setLastModified(1_602_000_000_000L))
        disk.open(replayed)!!.close()

        // Omitting either the index or tags from the calculation would let all three fit.
        val used = dir.listFiles()!!.sumOf { it.length() }
        disk.resize(used)
        assertEquals(3, disk.snapshot().entries.size)
        disk.resize(used - 1)
        assertNull(disk.find(oldest.key))
        assertNull(disk.readTags(oldest.key))
        assertArrayEquals(tags, disk.readTags(replayed.key))
        val after = disk.snapshot()
        assertEquals(setOf(replayed.key, newer.key), after.entries.keys)
        assertEquals(used - 1, disk.limit)
        assertTrue(after.bytes <= disk.limit)
    }

    @Test fun startupAppliesSmallerLimitAndEvictedSongsStayGoneAfterReopening() {
        val disk = store()
        val keep = save(disk, key())
        disk.writeTags(keep.key, tags)
        val expected = disk.snapshot()
        val older = save(disk, key(mode = "lite"))
        assertTrue(file(older.key, "audio").setLastModified(1_600_000_000_000L))

        val reopened = store(limit = expected.bytes)
        assertEquals(expected, reopened.snapshot())
        assertArrayEquals(tags, reopened.readTags(keep.key))
        assertEquals(expected, store().snapshot())
    }

    @Test fun recentlyOpenedSongSurvivesEvictionAndOversizedReservationsDoNotPurge() {
        val disk = store(limit = 3000)
        val first = save(disk, key())
        val second = save(disk, key(mode = "lite"))
        assertTrue(file(first.key, "audio").setLastModified(1_600_000_000_000L))
        assertTrue(file(second.key, "audio").setLastModified(1_601_000_000_000L))
        assertFalse(disk.reserve(0))
        assertFalse(disk.reserve(disk.limit + 1))
        assertEquals(2, disk.snapshot().entries.size)
        disk.open(first)!!.close()
        val third = save(disk, key(mode = "original"))
        assertEquals(setOf(first.key, third.key), disk.snapshot().entries.keys)
        assertTrue(disk.snapshot().bytes <= disk.limit)
        assertTrue(disk.reserve(1600))
        assertEquals(1, disk.snapshot().entries.size)
        assertTrue(disk.snapshot().bytes + 1600 <= disk.limit)
    }

    @Test fun metadataAndArtworkShareTheLimitAndTagsNeverOutliveTheirSong() {
        val exact = store(limit = audio.size.toLong())
        val candidate = exact.temp().apply { writeBytes(audio) }
        assertFalse(exact.publish(candidate, AudioFileStore.Entry(key(), song.name, audio.size.toLong(), null)))
        val disk = store(limit = 2750)
        disk.writeTags(key(), tags)
        assertNull(disk.readTags(key()))
        val first = save(disk, key())
        save(disk, key(mode = "lite"))
        assertEquals(2, disk.snapshot().entries.size)
        val art = ByteArray(800) { 12 }
        disk.writeTags(first.key, art)
        assertEquals(setOf(first.key), disk.snapshot().entries.keys)
        assertArrayEquals(art, disk.readTags(first.key))
        assertTrue(disk.snapshot().bytes <= disk.limit)
        disk.remove(first.key)
        assertNull(disk.readTags(first.key))
        assertEquals(0L, disk.snapshot().bytes)
    }

    @Test fun clearRemovesAllCachedAndPartialDataWithoutTouchingSiblingFiles() {
        val unrelated = folder.newFile("other.part").apply { writeText("留存") }
        val neighbor = File(folder.newFolder("other"), "track.audio").apply { writeBytes(audio) }
        val disk = store()
        val entry = save(disk, key())
        disk.writeTags(entry.key, tags)
        save(disk, AudioIdentity.of("https://other.example.org", song, "original"))
        disk.temp().writeBytes(audio)
        assertTrue(disk.clear())
        assertTrue(disk.clear())
        assertTrue(disk.snapshot().entries.isEmpty())
        assertEquals(0L, disk.snapshot().bytes)
        assertNull(disk.open(entry))
        assertNull(disk.readTags(entry.key))
        assertEquals(0L, store().snapshot().bytes)
        assertEquals("留存", unrelated.readText())
        assertArrayEquals(audio, neighbor.readBytes())
    }
}
