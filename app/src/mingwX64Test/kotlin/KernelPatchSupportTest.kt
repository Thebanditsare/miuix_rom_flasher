import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class KernelPatchSupportTest {
    @Test
    fun emptySuperKeyMeansManagerAuthorization() {
        assertNull(kernelPatchSuperKeyError(""))
    }

    @Test
    fun superKeyFollowsApatchRules() {
        assertNull(kernelPatchSuperKeyError("Abc12345"))
        assertNull(kernelPatchSuperKeyError("hanfy_2026.key-OK"))
        assertNotNull(kernelPatchSuperKeyError("Abc1234"))
        assertNotNull(kernelPatchSuperKeyError("a1".repeat(32)))
        assertNotNull(kernelPatchSuperKeyError("abcdefgh"))
        assertNotNull(kernelPatchSuperKeyError("12345678"))
        assertNotNull(kernelPatchSuperKeyError("Abc 12345"))
        assertNotNull(kernelPatchSuperKeyError("Abc1234'5"))
        assertNotNull(kernelPatchSuperKeyError("Abc1234\$5"))
    }

    @Test
    fun readsPatchStateFromKptoolsListing() {
        assertEquals(false, isKernelPatched(listOf("[kernel]", "banner=Linux version 5.10", "patched=false")))
        assertEquals(true, isKernelPatched(listOf("[kernel]", "patched=true", "[kpimg]", "version=0xd09")))
        assertNull(isKernelPatched(listOf("[-] unknown kernel image")))
    }

    @Test
    fun readsKernelConfigFlags() {
        val config = listOf("", "CONFIG_IKCONFIG=y", "CONFIG_KALLSYMS=y", "# CONFIG_KALLSYMS_ALL is not set")
        assertTrue(hasKernelConfig(config, "CONFIG_KALLSYMS"))
        assertFalse(hasKernelConfig(config, "CONFIG_KALLSYMS_ALL"))
        assertFalse(hasKernelConfig(listOf("CONFIG_KALLSYMS_BASE_RELATIVE=y"), "CONFIG_KALLSYMS"))
    }

    @Test
    fun kernelPatchVariantsArePinned() {
        assertEquals(listOf("folkpatch", "apatch"), kernelPatchVariants.map { it.id })
        assertTrue(kernelPatchVariants.all { it.kpimg.matches(Regex("[0-9a-f]{64}")) })
        assertEquals(kernelPatchVariants.map { it.id }, rootManagerOptionsFor(RootMode.FolkPatch).map { it.id })
    }

    @Test
    fun fakeRelockPartitionIsNeverFlashed() {
        assertTrue(isSkippedFlashPartition("efisp"))
        assertTrue(isSkippedFlashPartition("EFISP"))
        assertFalse(isSkippedFlashPartition("abl"))
        assertFalse(isSkippedFlashPartition("boot"))
    }
}
