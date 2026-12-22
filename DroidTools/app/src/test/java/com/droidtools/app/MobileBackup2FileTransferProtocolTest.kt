package com.droidtools.app

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class MobileBackup2FileTransferProtocolTest {
    @Test
    fun encodesUtf8PathWithBigEndianLengthPrefix() {
        val path = "Library/PosterBoard/обои.bin"
        val encoded = MobileBackup2FileTransferProtocol.encodePath(path)
        val bytes = path.toByteArray(Charsets.UTF_8)
        assertEquals(bytes.size, ByteBuffer.wrap(encoded, 0, 4)
            .order(ByteOrder.BIG_ENDIAN).int)
        assertArrayEquals(bytes, encoded.copyOfRange(4, encoded.size))
    }

    @Test
    fun encodesFileDataRecordWithLengthAndCode() {
        val encoded = MobileBackup2FileTransferProtocol.encodeFileDataChunk(
            byteArrayOf(9, 1, 2, 8), offset = 1, length = 2
        )
        assertEquals(3, ByteBuffer.wrap(encoded, 0, 4)
            .order(ByteOrder.BIG_ENDIAN).int)
        assertEquals(0x0c, encoded[4].toInt() and 0xff)
        assertArrayEquals(byteArrayOf(1, 2), encoded.copyOfRange(5, encoded.size))
    }

    @Test
    fun encodesSuccessMarker() {
        val encoded = MobileBackup2FileTransferProtocol.encodeSuccessMarker()
        assertEquals(1, ByteBuffer.wrap(encoded, 0, 4)
            .order(ByteOrder.BIG_ENDIAN).int)
        assertEquals(0, encoded[4].toInt() and 0xff)
    }

    @Test
    fun rejectsUnsafeOrOversizedPaths() {
        assertThrows(IllegalArgumentException::class.java) {
            MobileBackup2FileTransferProtocol.encodePath("")
        }
        assertThrows(IllegalArgumentException::class.java) {
            MobileBackup2FileTransferProtocol.encodePath("../outside")
        }
        assertThrows(IllegalArgumentException::class.java) {
            MobileBackup2FileTransferProtocol.encodePath("/absolute/path")
        }
        assertThrows(IllegalArgumentException::class.java) {
            MobileBackup2FileTransferProtocol.encodePath("folder\\file")
        }
        assertThrows(IllegalArgumentException::class.java) {
            MobileBackup2FileTransferProtocol.encodePath("a".repeat(4097))
        }
    }

    @Test
    fun rejectsInvalidOrOversizedFileChunks() {
        assertThrows(IllegalArgumentException::class.java) {
            MobileBackup2FileTransferProtocol.encodeFileDataChunk(byteArrayOf(1), offset = 1, length = 1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            MobileBackup2FileTransferProtocol.encodeFileDataChunk(byteArrayOf(1), length = 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            MobileBackup2FileTransferProtocol.encodeFileDataChunk(
                ByteArray(MobileBackup2FileTransferProtocol.MAX_FILE_CHUNK_BYTES + 1)
            )
        }
    }
}
