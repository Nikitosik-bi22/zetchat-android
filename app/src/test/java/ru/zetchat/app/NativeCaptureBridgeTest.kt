package ru.zetchat.app

import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class NativeCaptureBridgeTest {
    @Test
    fun acceptsOnlyCanonicalSessionIds() {
        val id = "550e8400-e29b-41d4-a716-446655440000"
        assertTrue(NativeCaptureFiles.validId(id))
        for (invalid in listOf("", "../$id", "$id.mp4", "$id/../", "$id\n", id.uppercase(), "550e8400-0-0-0-0")) {
            assertFalse(invalid, NativeCaptureFiles.validId(invalid))
        }
    }

    @Test
    fun readsOnlySequentialBoundedChunks() {
        val chunk = 48 * 1024
        val total = 5 * 1024 * 1024
        assertEquals(chunk, NativeCaptureFiles.chunkSize(total, 0, 0))
        assertEquals(9, NativeCaptureFiles.chunkSize(chunk + 9, chunk, chunk))
        assertNull(NativeCaptureFiles.chunkSize(total, chunk, 0))
        assertNull(NativeCaptureFiles.chunkSize(total, 0, chunk))
        assertNull(NativeCaptureFiles.chunkSize(total, total, total))
        assertNull(NativeCaptureFiles.chunkSize(total, 0, -1))
        assertNull(NativeCaptureFiles.chunkSize(total + 1, 0, 0))
    }

    @Test
    fun refusesArbitrarySymlinks() {
        val directory = Files.createTempDirectory("zet-capture-test")
        try {
            val actual = Files.createFile(directory.resolve("audio.m4a"))
            val link = Files.createSymbolicLink(directory.resolve("record.m4a"), actual)
            assertTrue(NativeCaptureFiles.isPlainFile(actual.toFile()))
            assertFalse(NativeCaptureFiles.isPlainFile(link.toFile()))
        } finally { directory.toFile().deleteRecursively() }
    }
}
