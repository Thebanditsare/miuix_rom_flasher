import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull

class PhysicalSuperTest {
    @Test
    fun rejectTruncatedOrDamagedSingleSuperBeforeWritingFirmware() {
        val bytes = superFixture()
        fun parse(size: Long) = parseSuperDevices(size) { start, count ->
            bytes.copyOfRange(start.toInt(), start.toInt() + count)
        }
        assertEquals(mapOf("super" to 65536L), parse(65536))
        assertFailsWith<IllegalArgumentException> { parse(65535) }
        for (offset in listOf(4096, 4104, 12288 + 12, 12416 + 63)) {
            val original = bytes[offset]
            bytes[offset] = original.inc()
            assertFailsWith<IllegalArgumentException> { parse(65536) }
            bytes[offset] = original
        }
    }

    @Test
    fun parseExactFastbootVariables() {
        val output = listOf("(bootloader) partition-size:super_ext: 0x80000000", "partition-size:super: 8321499136", "Finished.")
        assertEquals(8321499136L, partitionSize(fastbootValue(output, "partition-size:super")))
        assertEquals(2147483648L, partitionSize(fastbootValue(output, "partition-size:super_ext")))
        assertNull(fastbootValue(output, "partition-size:missing"))
        for (invalid in listOf(null, "", "0x0", "-1", "FAILED", "0x12345678901234567890")) {
            assertNull(partitionSize(invalid))
        }
    }

    @Test
    fun writeExtensionBeforeMetadataAndSkipBothInRootDebug() {
        val partitions = listOf("super", "SUPER_EXT", "boot")
        assertEquals(listOf("SUPER_EXT", "boot", "super"), partitions.sortedBy(::physicalFlashOrder))
        assertEquals(listOf("boot"), partitions.filterNot(::isPhysicalSuper))
        assertFalse(isPhysicalSuper("system_ext"))
    }
}

internal fun superFixture(dual: Boolean = false): ByteArray {
    // LP geometry, v10 header and one block-device record with their on-disk SHA-256 values.
    val bytes = ByteArray(65536)
    fun putHex(offset: Int, hex: String) {
        hex.chunked(2).forEachIndexed { i, pair -> bytes[offset + i] = pair.toInt(16).toByte() }
    }
    putHex(4096, "67446c613400000012ff55f0aba7b506f25cb5da5dca09344234e8df1d9c93ae82a499d98019467e000001000300000000100000")
    putHex(12288, "30504c410a000000800000005c5a52d26d7779459429901b3495a1cd2238c072081e7cb8a6a0b901114fb2da40000000f03890ab6e91609195cbc3492ff1f5f7e65ccd5b6a5030e9fca64006d43bc2b0")
    putHex(12288 + 120, "0100000040000000")
    putHex(12416 + 16, "00000100000000007375706572")
    if (dual) {
        putHex(12288 + 12, "69a60fcaf2c143bd8d8a43900e81e28e939cec5b532e8cc9f8e76e773ecdf44e")
        putHex(12288 + 44, "800000006bb037f6776f8be786a5f82a7d7bdea147ffb7418247c6f80d6e297b7481d24d")
        putHex(12288 + 120, "02000000")
        putHex(12416 + 64 + 16, "002000000000000073757065725f657874")
    }
    return bytes
}
