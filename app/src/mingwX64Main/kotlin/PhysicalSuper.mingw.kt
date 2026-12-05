@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.cinterop.wcstr
import platform.posix.SEEK_SET
import platform.posix._fseeki64
import platform.posix._wfopen
import platform.posix.fclose
import platform.posix.fread
import platform.windows.CryptHashCertificate2
import platform.windows.GetFileAttributesExW
import platform.windows._GET_FILEEX_INFO_LEVELS
import platform.windows.WIN32_FILE_ATTRIBUTE_DATA

internal fun isPhysicalSuper(partition: String) = partition.equals("super", true) || partition.equals("super_ext", true)

internal fun physicalFlashOrder(partition: String) = when (partition.lowercase()) {
    "super_ext" -> 1
    "super" -> 2
    else -> 0
}

internal fun fileSize64(path: String): Long? = memScoped {
    val data = alloc<WIN32_FILE_ATTRIBUTE_DATA>()
    if (GetFileAttributesExW(path, _GET_FILEEX_INFO_LEVELS.GetFileExInfoStandard, data.ptr) == 0) return@memScoped null
    (data.nFileSizeHigh.toLong() shl 32) or data.nFileSizeLow.toLong()
}

private fun ByteArray.u16(offset: Int): Int = (this[offset].toInt() and 255) or ((this[offset + 1].toInt() and 255) shl 8)
private fun ByteArray.u32(offset: Int): Long = u16(offset).toLong() or (u16(offset + 2).toLong() shl 16)

private fun sha256(bytes: ByteArray): ByteArray = memScoped {
    val digest = ByteArray(32)
    val size = alloc<UIntVar>().apply { value = digest.size.toUInt() }
    bytes.usePinned { input -> digest.usePinned { output ->
        check(CryptHashCertificate2("SHA256", 0u, null, input.addressOf(0).reinterpret(), bytes.size.toUInt(),
            output.addressOf(0).reinterpret(), size.ptr) != 0 && size.value == 32u) { "无法计算 super 元数据校验值" }
    } }
    digest
}

private fun verifyEmbeddedHash(bytes: ByteArray, offset: Int) {
    val expected = bytes.copyOfRange(offset, offset + 32)
    bytes.fill(0, offset, offset + 32)
    require(sha256(bytes).contentEquals(expected)) { "super 元数据校验失败" }
}

private const val SLOT_START = 12288
private const val MAX_METADATA_BYTES = 4 * 1024 * 1024

// Only the LP metadata prefix needs expanding. Walk all sparse chunks to verify the
// encoded file and expanded size before sending any firmware command to fastboot.
private fun sparseSuperDevices(fileSize: Long, readAt: (Long, Int) -> ByteArray): Map<String, Long> {
    val header = readAt(0, 28)
    val headerSize = header.u16(8)
    val chunkHeaderSize = header.u16(10)
    val blockSize = header.u32(12)
    val blocks = header.u32(16)
    val chunks = header.u32(20)
    require(header.u16(4) == 1 && headerSize >= 28 && chunkHeaderSize >= 12 && blockSize > 0 && blockSize % 4 == 0L &&
        blocks in 1..Long.MAX_VALUE / blockSize && chunks in 1..(fileSize - headerSize) / chunkHeaderSize) { "super 稀疏镜像头无效" }
    val imageSize = blocks * blockSize
    val prefix = ByteArray(minOf(imageSize, (SLOT_START + MAX_METADATA_BYTES).toLong()).toInt())
    var input = headerSize.toLong()
    var outputBlocks = 0L
    for (i in 0L until chunks) {
        val chunk = readAt(input, 12)
        val chunkBlocks = chunk.u32(4)
        val recordSize = chunk.u32(8)
        require(recordSize >= chunkHeaderSize && recordSize <= fileSize - input && chunkBlocks <= blocks - outputBlocks) { "super 稀疏镜像数据块不完整" }
        val output = outputBlocks * blockSize
        val expanded = chunkBlocks * blockSize
        val copySize = minOf(expanded, (prefix.size - output).coerceAtLeast(0L)).toInt()
        val payload = input + chunkHeaderSize
        val encoded = recordSize - chunkHeaderSize
        when (chunk.u16(0)) {
            0xCAC1 -> {
                require(encoded == expanded) { "super 稀疏镜像原始块长度无效" }
                if (copySize > 0) readAt(payload, copySize).copyInto(prefix, output.toInt())
            }
            0xCAC2 -> {
                require(encoded == 4L) { "super 稀疏镜像填充块长度无效" }
                if (copySize > 0) {
                    val pattern = readAt(payload, 4)
                    for (j in 0 until copySize) prefix[output.toInt() + j] = pattern[j % 4]
                }
            }
            0xCAC3 -> require(encoded == 0L) { "super 稀疏镜像空块长度无效" }
            0xCAC4 -> require(encoded == 4L && chunkBlocks == 0L) { "super 稀疏镜像校验块长度无效" }
            else -> error("super 稀疏镜像包含未知数据块")
        }
        input += recordSize
        outputBlocks += chunkBlocks
    }
    require(input == fileSize && outputBlocks == blocks) { "super 稀疏镜像长度不符" }
    return parseSuperDevices(imageSize) { offset, size ->
        require(offset + size <= prefix.size) { "super 稀疏镜像缺少元数据" }
        prefix.copyOfRange(offset.toInt(), offset.toInt() + size)
    }
}

internal fun parseSuperDevices(imageSize: Long, readAt: (Long, Int) -> ByteArray): Map<String, Long> {
    val geometry = readAt(4096, 52)
    require(geometry.u32(0) == 0x616c4467L && geometry.u32(4) == 52L) { "super 几何信息无效" }
    verifyEmbeddedHash(geometry, 8)
    val slot = SLOT_START.toLong()
    val base = readAt(slot, 128)
    require(base.u32(0) == 0x414c5030L && base.u16(4) == 10) { "super 元数据头无效" }
    val headerSize = base.u32(8)
    val tablesSize = base.u32(44)
    val offset = base.u32(116)
    val count = base.u32(120)
    require(headerSize in 128L..MAX_METADATA_BYTES && headerSize + tablesSize <= minOf(geometry.u32(40), MAX_METADATA_BYTES.toLong()) &&
        count in 1L..64 && base.u32(124) == 64L && offset + count * 64 <= tablesSize) { "super 块设备表无效" }
    val header = readAt(slot, headerSize.toInt())
    verifyEmbeddedHash(header, 12)
    val tables = readAt(slot + headerSize, tablesSize.toInt())
    require(sha256(tables).contentEquals(header.copyOfRange(48, 80))) { "super 元数据表校验失败" }
    val devices = buildMap {
        repeat(count.toInt()) { index ->
            val start = offset.toInt() + index * 64
            val name = tables.decodeToString(start + 24, start + 60).substringBefore('\u0000')
            val size = tables.u32(start + 16) or (tables.u32(start + 20) shl 32)
            require(name.isNotBlank() && size > 0 && put(name, size) == null) { "super 块设备名称或容量无效" }
        }
    }
    require(devices["super"] == imageSize) { "super.img 长度与元数据声明的物理容量不符" }
    return devices
}

private fun readSuperDevices(path: String): Map<String, Long> {
    val fileSize = fileSize64(path) ?: error("无法读取 super.img 长度")
    val file = _wfopen(path.wcstr, "rb".wcstr) ?: error("无法读取 super.img")
    fun readAt(offset: Long, size: Int): ByteArray {
        require(offset + size <= fileSize && _fseeki64(file, offset, SEEK_SET) == 0) { "super.img 数据不完整" }
        val bytes = ByteArray(size)
        val count = bytes.usePinned { fread(it.addressOf(0), 1.convert(), size.convert(), file) }
        require(count.toLong() == size.toLong()) { "super.img 数据不完整" }
        return bytes
    }
    try {
        return if (readAt(0, 4).u32(0) == 0xed26ff3aL) sparseSuperDevices(fileSize, ::readAt) else parseSuperDevices(fileSize, ::readAt)
    } finally {
        fclose(file)
    }
}

internal fun fastbootValue(lines: List<String>, key: String): String? = lines.map { line ->
    line.trim().removePrefix("(bootloader)").trim()
}.firstOrNull { it.startsWith("$key:") }?.substringAfter("$key:")?.trim()

internal fun partitionSize(value: String?): Long? {
    if (value == null) return null
    val size = if (value.startsWith("0x", true)) value.substring(2).toLongOrNull(16) else value.toLongOrNull()
    return size?.takeIf { it > 0 }
}

internal fun verifyPhysicalSuper(
    images: Map<String, String>,
    archives: Set<String>,
    getVar: (String) -> String?,
) {
    if (images.isEmpty() && archives.isEmpty()) return
    val main = images["super"] ?: error("缺少有效的 super.img")
    val devices = readSuperDevices(main)
    require(images.keys == devices.keys && (archives.isEmpty() || archives == devices.keys)) { "物理镜像与 super 设备表不匹配，请重新完整解压同一刷机包" }
    val dual = "super_ext" in devices
    if (dual) {
        require(fileSize64(images.getValue("super_ext")) == devices.getValue("super_ext")) {
            "super_ext.img 长度与元数据声明的物理容量不符"
        }
    }
    for ((name, expectedSize) in devices) {
        val actualSize = partitionSize(getVar("partition-size:$name"))
        require(actualSize != null && (if (dual) actualSize == expectedSize else actualSize >= expectedSize)) { "设备 $name 分区容量 ${actualSize ?: "未知"}，刷机包需要 $expectedSize 字节" }
    }
}
