import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AvbFooterTest {
    @Test fun requiresIntactFooterAndBoundedVbmeta() {
        val bytes = ByteArray(8192)
        val footer = bytes.size - 64
        val header = 4096
        fun field(offset: Int, width: Int, value: Int) {
            repeat(width) { index -> bytes[offset + width - index - 1] = (value.toLong() ushr (8 * index)).toByte() }
        }
        "AVBf".encodeToByteArray().copyInto(bytes, footer)
        field(footer + 4, 4, 1)
        field(footer + 12, 8, 4096)
        field(footer + 20, 8, header)
        field(footer + 28, 8, 256)
        "AVB0".encodeToByteArray().copyInto(bytes, header)
        field(header + 4, 4, 1)
        val dir = checkNotNull(createWorkDirectory("test_avb"))
        val stock = "$dir\\stock.img"
        val output = "$dir\\patched.img"
        try {
            assertTrue(writeBytesUnicodeSafe(stock, bytes))
            assertTrue(writeBytesUnicodeSafe(output, bytes))
            assertTrue(checkPatchedImageSize(stock, output))
            fun reject(candidate: ByteArray) {
                assertTrue(writeBytesUnicodeSafe(output, candidate))
                assertFailsWith<IllegalArgumentException> { checkPatchedImageSize(stock, output) }
            }
            reject(bytes.copyOf(bytes.size - 1))
            reject(bytes.copyOf(bytes.size + 1))
            for (offset in listOf(footer, footer + 7, footer + 11, footer + 12, footer + 20, footer + 28,
                    header, header + 7, header + 19, header + 27, header + 103)) {
                reject(bytes.copyOf().also { it[offset] = 0xff.toByte() })
            }
        } finally { removePath(dir) }
    }
}
