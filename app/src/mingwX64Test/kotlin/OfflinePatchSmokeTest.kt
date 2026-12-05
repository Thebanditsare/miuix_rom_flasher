import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// The dedicated Gradle task runs this suite in its own directory with copies of the stock images.
class OfflinePatchSmokeTest {
    private val boot = resolveRuntimePath("firmware-update\\boot.img")
    private val key = "SmokeKey9#Odd%"
    private val digest = "13d4cc79adaafc6700f30a7f9d7f2962fad4e9c57504ec29dddf44bc514ae3a1"

    private fun stock(bare: Boolean = false) {
        val name = if (bare) "bare.img" else "boot.img"
        assertTrue(copyFile(resolveRuntimePath("fixtures\\$name"), boot), "Missing stock boot fixture")
    }

    private fun assertSafe(log: List<String>) {
        assertFalse(log.any { it.contains(key) }, "Superkey leaked into application log")
        assertFalse(log.any { it.contains(digest, ignoreCase = true) }, "Superkey digest leaked into application log")
        assertFalse(log.any { it.contains("root superkey hash", ignoreCase = true) })
    }

    private fun patch(partition: String, avb: Boolean = true, inspect: (PreparedFlashImage) -> Unit = {},
                      run: ((String) -> Unit) -> PreparedFlashImage?) {
        val log = mutableListOf<String>()
        val image = run(log::add)
        try {
            assertSafe(log)
            assertNotNull(image, log.lastOrNull())
            assertEquals(partition, image.partition)
            assertTrue(log.any { "修补内容回读通过" in it })
            assertEquals(avb, log.any { "BL 解锁" in it })
            assertEquals(avb, checkPatchedImageSize(resolveRuntimePath("firmware-update\\$partition.img"), image.imagePath))
            inspect(image)
        } finally {
            if (image != null) assertTrue(removePath(image.imagePath.substringBeforeLast('\\')))
        }
    }

    private fun kernelPatch(variant: String, keyed: Boolean, bare: Boolean) {
        stock(bare)
        patch("boot", avb = !bare) { prepareOfflineKernelPatchImage(variant, if (keyed) key else "", it) }
    }
    @Test fun folkpatchManagerAuthAvb() = kernelPatch("folkpatch", false, false)
    @Test fun folkpatchKeyedBare() = kernelPatch("folkpatch", true, true)
    @Test fun apatchManagerAuthBare() = kernelPatch("apatch", false, true)
    @Test fun apatchKeyedAvb() = kernelPatch("apatch", true, false)

    @Test fun rejectsPreviouslyPatchedKernel() {
        stock(bare = true)
        patch("boot", avb = false, inspect = { patched ->
            assertTrue(copyFile(patched.imagePath, boot))
            val log = mutableListOf<String>()
            val second = prepareOfflineKernelPatchImage("apatch", key, log::add)
            assertSafe(log)
            assertNull(second)
            assertTrue(log.any { "原始未修补的 boot.img" in it })
        }) { prepareOfflineKernelPatchImage("folkpatch", key, it) }
    }
    @Test fun magiskBoot() {
        stock()
        patch("boot") { prepareOfflineMagiskImage(BootPatchTarget.Boot, "auto", it) {} }
    }
    @Test fun magiskInitBoot() {
        stock()
        patch("init_boot") { prepareOfflineMagiskImage(BootPatchTarget.InitBoot, "auto", it) {} }
    }
    private fun kernelSu(id: String) {
        stock()
        patch("boot") { prepareOfflineKernelSuImage(BootPatchTarget.Auto, id, it) {} }
    }
    @Test fun kernelSuOfficial() = kernelSu("kernelsu-official")
    @Test fun kernelSuNext() = kernelSu("kernelsu-next")
    @Test fun sukiSuUltra() = kernelSu("sukisu-ultra")
    @Test fun reSukiSu() = kernelSu("resukisu")
}
