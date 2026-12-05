import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FlashWorkflowTest {
    private class Device(val vars: Map<String, String?>) {
        val writes = mutableListOf<List<String>>()
        val reads = mutableListOf<String>()
        fun execute(files: List<String>, patch: PreparedFlashImage? = null, product: String = "diting"): Boolean =
            flashPreparedFirmware(files, patch, emptySet(), product, FlashMode.CleanData, true, true, {}) { args ->
                if (args.first() == "getvar") {
                    assertTrue(writes.isEmpty(), "late preflight: $args")
                    val key = args[1]
                    reads += key
                    val value = vars[key]
                    CommandResult(if (value == null) 1 else 0, "", listOf("$key: $value"))
                } else {
                    writes += args
                    CommandResult(0, "", emptyList())
                }
            }
        fun rejects(files: List<String>, patch: PreparedFlashImage? = null, product: String = "diting") {
            assertFalse(execute(files, patch, product))
            assertEquals(emptyList(), writes)
        }
    }

    private val ab = mapOf("product" to "diting", "slot-count" to "2", "has-slot:boot" to "yes")

    @Test fun filteredTargetsCannotTriggerCleanup() {
        val files = listOf("EFISP.img", "abl_loadelisp.img", "efisp_a.img", "efisp_b.img", "efisp_ab.img", "ABL_LOADEFISP_AB.img")
        Device(ab).rejects(files)
        val device = Device(ab)
        assertTrue(device.execute(files + "abl.img"))
        assertEquals(listOf("abl"), device.writes.filter { "flash" in it }.map { it[it.indexOf("flash") + 1] })
        val preview = buildPreviewPartitionProgress(FlashMode.KeepData, false, false, FirmwareImageInfo(files + "abl.img"))
        assertEquals(listOf("abl"), preview.stages)
        for (base in listOf("efisp", "abl_loadelisp", "abl_loadefisp")) {
            for (suffix in listOf("", "_a", "_b", "_ab")) assertTrue(isSkippedFlashPartition((base + suffix).uppercase()))
        }
    }

    @Test fun invalidProductsStopEveryLayout() {
        for (files in listOf(listOf("abl.img"), listOf("super.img"), listOf("super.img", "super_ext.img"))) {
            for (bad in listOf("", "unknown", "aurora")) {
                val device = Device(ab + ("product" to bad))
                device.rejects(files)
                assertEquals(listOf("product"), device.reads)
                Device(ab).rejects(files, product = bad)
            }
        }
    }

    @Test fun singleSuperNeedsDeviceCapacity() {
        val dir = checkNotNull(createWorkDirectory("test_lp"))
        try {
            val path = "$dir\\super.img"
            assertTrue(writeBytesUnicodeSafe(path, superFixture()))
            for (size in listOf(null, "0", "65535")) {
                val device = Device(ab + ("partition-size:super" to size))
                device.rejects(listOf(path))
                assertTrue("partition-size:super" in device.reads)
            }
            for (size in listOf("65536", "0x20000")) assertTrue(Device(ab + ("partition-size:super" to size)).execute(listOf(path)))
        } finally { removePath(dir) }
    }

    @Test fun dualSuperRequiresTwoExactCapacitiesBeforeWriting() {
        val dir = checkNotNull(createWorkDirectory("test_dual"))
        try {
            val main = "$dir\\super.img"
            val ext = "$dir\\super_ext.img"
            assertTrue(writeBytesUnicodeSafe(main, superFixture(dual = true)))
            assertTrue(writeBytesUnicodeSafe(ext, ByteArray(8192)))
            val files = listOf(main, ext, "$dir\\abl.img")
            val vars = ab + mapOf("partition-size:super" to "65536", "partition-size:super_ext" to "8192")
            for (key in listOf("partition-size:super", "partition-size:super_ext")) {
                for (bad in listOf(null, "4096", "131072")) Device(vars + (key to bad)).rejects(files)
            }
            val device = Device(vars)
            assertTrue(device.execute(files))
            assertEquals(listOf(listOf("--slot=a", "flash", "abl", files.last()), listOf("flash", "super_ext", ext),
                listOf("flash", "super", main), listOf("set_active", "a")), device.writes.take(4))
        } finally { removePath(dir) }
    }

    @Test fun resolvedBootTargetControlsCapacityAndFlash() {
        val dir = checkNotNull(createWorkDirectory("test_boot"))
        try {
            val path = "$dir\\patched.img"
            assertTrue(writeBytesUnicodeSafe(path, ByteArray(4096)))
            for (partition in listOf("boot", "init_boot")) for (slotted in listOf(false, true)) {
                val patch = PreparedFlashImage(path, partition, "test")
                val target = if (slotted) "${partition}_a" else partition
                val vars = mapOf("product" to "diting", "slot-count" to if (slotted) "2" else "0",
                    "has-slot:$partition" to if (slotted) "yes" else "no")
                val files = listOf("$partition.img", "abl.img")
                for (size in listOf(null, "4095")) {
                    val device = Device(vars + ("partition-size:$target" to size))
                    device.rejects(files, patch)
                    assertTrue("partition-size:$target" in device.reads)
                }
                val device = Device(vars + ("partition-size:$target" to "4096"))
                assertTrue(device.execute(files, patch))
                val prefix = if (slotted) listOf("--slot=a") else emptyList()
                assertEquals(listOf(prefix + listOf("flash", partition, path)), device.writes.filter { partition in it })
                assertEquals(slotted, device.writes.any { "set_active" in it })
                if (slotted) assertEquals(listOf("set_active", "a"), device.writes.first())
                assertTrue("slot-count" in device.reads && "has-slot:$partition" in device.reads)
            }
        } finally { removePath(dir) }
    }

    @Test fun refusesUnknownContradictoryOrAliasedSlots() {
        Device(mapOf("product" to "diting")).rejects(listOf("abl.img"))
        Device(ab + ("has-slot:boot" to "no")).rejects(listOf("abl.img"))
        for (suffix in listOf("_a", "_B", "_ab")) {
            Device(ab).rejects(listOf("boot.img", "boot$suffix.img"), PreparedFlashImage("patched.img", "boot", "test"))
        }
        assertTrue(Device(ab - "slot-count").execute(listOf("abl.img")))
        assertTrue(Device(ab - "has-slot:boot").execute(listOf("abl.img")))
    }
}
