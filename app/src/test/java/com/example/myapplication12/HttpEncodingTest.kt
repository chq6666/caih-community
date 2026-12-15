package com.example.myapplication12

import com.example.myapplication12.net.Http
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Test

class HttpEncodingTest {
    @Test fun gzipPlaylistsAndJsonAreDecodedAndBoundedAfterInflation() {
        val text = "试听 🎧 / 歌曲列表".repeat(5000).toByteArray()
        val buffer = ByteArrayOutputStream()
        GZIPOutputStream(buffer).use { it.write(text) }
        val zip = buffer.toByteArray()
        assertArrayEquals(text, Http.decodedBody(zip.inputStream(), "GZIP", text.size + 500))
        assertArrayEquals(text.copyOf(4096), Http.decodedBody(zip.inputStream(), "gzip", 4096))
        assertArrayEquals(text, Http.decodedBody(text.inputStream(), "identity", text.size))
        assertArrayEquals(zip, Http.decodedBody(zip.inputStream(), null, zip.size))
        assertArrayEquals(ByteArray(0), Http.decodedBody(null, null, 2048))
    }
}
