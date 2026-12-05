import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class RootPatchSupportTest {
    @Test
    fun supportedRootModes() {
        assertEquals(
            listOf(RootMode.MagiskPatch, RootMode.KernelSuLkm, RootMode.FolkPatch, RootMode.KeepOriginal),
            RootMode.entries.toList(),
        )
    }

    @Test
    fun readsKmiFromKernelRelease() {
        fun kmi(release: String) = parseKernelSuKmiFromBytes("Linux version $release (builder@host)\u0000".encodeToByteArray())
        assertEquals("android12-5.10", kmi("5.10.226-android12-9-00064-gea4a6f067d3f"))
        assertEquals("android13-5.15", kmi("5.15.148-android13-8"))
        assertEquals("android14-6.1", kmi("6.1.138-android14-11-g965475777129-mi"))
        assertEquals("android15-6.6", kmi("6.6.30-android15-8"))
        assertEquals("android16-6.12", kmi("6.12.22-android16-1"))
        assertNull(kmi("5.4.210-android12-1"))
        assertNull(kmi("4.19.157-android12-1"))
        assertNull(kmi("6.1.138-custom"))
    }

    @Test
    fun automaticTargetFollowsTheKernelAndAvailableImages() {
        assertEquals("init_boot", selectTargetBootPartition(BootPatchTarget.Auto, true, true, "android14-6.1"))
        assertEquals("boot", selectTargetBootPartition(BootPatchTarget.Auto, true, true, "android12-5.10"))
        assertEquals("boot", selectTargetBootPartition(BootPatchTarget.Auto, false, true, "android13-5.15"))
        assertEquals("init_boot", selectTargetBootPartition(BootPatchTarget.Auto, true, false, null))
        assertFailsWith<IllegalArgumentException> { selectTargetBootPartition(BootPatchTarget.Auto, false, false, null) }
    }

    @OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
    @Test
    fun writesAndReadsBytesInUnicodeTempDirectory() {
        val directory = checkNotNull(createWorkDirectory("修补 测试"))
        val nested = "$directory\\中文目录"
        val file = "$nested\\配置.bin"
        try {
            kotlin.test.assertTrue(ensureDirectoryUnicodeSafe(nested))
            val expected = byteArrayOf(0, 10, 13, -1)
            kotlin.test.assertTrue(writeBytesUnicodeSafe(file, expected))
            kotlin.test.assertContentEquals(expected, readAllBytesUnicodeSafe(file))
        } finally {
            platform.windows.DeleteFileW(file)
            platform.windows.RemoveDirectoryW(nested)
            platform.windows.RemoveDirectoryW(directory)
        }
    }

    @Test
    fun explicitSelectionMustExist() {
        assertEquals("boot", selectTargetBootPartition(BootPatchTarget.Boot, true, true, "android14-6.1"))
        assertEquals("init_boot", selectTargetBootPartition(BootPatchTarget.InitBoot, true, true, "android14-6.1"))
        assertFailsWith<IllegalArgumentException> { selectTargetBootPartition(BootPatchTarget.InitBoot, false, true, null) }
        assertFailsWith<IllegalArgumentException> { selectTargetBootPartition(BootPatchTarget.Boot, true, false, null) }
    }
}
