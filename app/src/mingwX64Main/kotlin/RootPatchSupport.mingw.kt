@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.wcstr
import platform.posix._wfopen
import platform.posix._fseeki64
import platform.posix.SEEK_SET
import platform.windows.MoveFileW
import platform.posix.fclose
import platform.posix.fread
import platform.posix.fwrite

private val kmiReleasePattern = Regex("""^(\d+\.\d+)[\w.+-]*?[-.]?(android\d+)(?:[^0-9]|$)""")

internal fun parseKernelSuKmiFromBytes(bytes: ByteArray): String? = scanKmi(bytes, bytes.size)

private fun scanKmi(bytes: ByteArray, count: Int): String? {
    // A kernel Image contains NUL-terminated release strings, as well as arbitrary binary data.
    for (offset in 0 until count - 3) {
        val major = bytes[offset].toInt()
        if (major !in 53..57 || bytes[offset + 1] != '.'.code.toByte()) continue
        if (bytes[offset + 2].toInt() !in 48..57 || (major == 53 && bytes[offset + 3].toInt() !in 48..57)) continue
        if (offset > 0 && (bytes[offset - 1].toInt() in 48..57 || bytes[offset - 1] == '.'.code.toByte())) continue
        var end = offset + 3
        val limit = minOf(count, offset + 256)
        while (end < limit && bytes[end].toInt() in 33..126) end++
        if (end == limit || bytes[end].toInt() !in 0..32) continue
        val match = kmiReleasePattern.find(bytes.decodeToString(offset, end)) ?: continue
        return "${match.groupValues[2]}-${match.groupValues[1]}"
    }
    return null
}

internal fun readKernelSuKmiFromFile(kernelPath: String): String? {
    val file = _wfopen(kernelPath.wcstr, "rb".wcstr) ?: return null
    try {
        val blockSize = 4 * 1024 * 1024
        val overlap = 256
        val buffer = ByteArray(overlap + blockSize)
        var retained = 0
        while (true) {
            val loaded = buffer.usePinned { fread(it.addressOf(retained), 1.convert(), blockSize.convert(), file).toInt() }
            val count = retained + loaded
            scanKmi(buffer, count)?.let { return it }
            if (loaded < blockSize) return null
            retained = minOf(overlap, count)
            buffer.copyInto(buffer, 0, count - retained, count)
        }
    } finally {
        fclose(file)
    }
}

internal fun selectTargetBootPartition(
    target: BootPatchTarget,
    hasInitBoot: Boolean,
    hasBoot: Boolean,
    detectedKmi: String?,
): String = when (target) {
    BootPatchTarget.InitBoot -> { require(hasInitBoot) { "所选 ROM 中缺少 init_boot.img" }; "init_boot" }
    BootPatchTarget.Boot -> { require(hasBoot) { "所选 ROM 中缺少 boot.img" }; "boot" }
    BootPatchTarget.Auto -> when {
        hasInitBoot && (!hasBoot || detectedKmi?.startsWith("android12-") != true) -> "init_boot"
        hasBoot -> "boot"
        else -> throw IllegalArgumentException("未找到可供修补的 boot.img 或 init_boot.img")
    }
}

private fun readPrefix(path: String, size: Int): ByteArray {
    val file = _wfopen(path.wcstr, "rb".wcstr) ?: return byteArrayOf()
    try {
        val bytes = ByteArray(size)
        val count = bytes.usePinned { fread(it.addressOf(0), 1.convert(), size.convert(), file).toInt() }
        return if (count == size) bytes else bytes.copyOf(count)
    } finally {
        fclose(file)
    }
}

internal fun hasValidElfFile(path: String): Boolean = (fileSize64(path) ?: 0) >= 4096 &&
    readPrefix(path, 4).contentEquals(byteArrayOf(0x7f, 0x45, 0x4c, 0x46))

private fun isArmElf(path: String, is32: Boolean = false): Boolean {
    val bytes = readPrefix(path, 20)
    if (bytes.size != 20 || !bytes.copyOfRange(0, 4).contentEquals(byteArrayOf(0x7f, 0x45, 0x4c, 0x46))) return false
    val elfClass = if (is32) 1 else 2
    val machine = if (is32) 40 else 183
    return bytes[4].toInt() == elfClass && bytes[5].toInt() == 1 && bytes[6].toInt() == 1 &&
        (bytes[18].toInt() and 255) == machine && bytes[19].toInt() == 0
}

private fun writeRawBytes(path: String, bytes: ByteArray) {
    val file = checkNotNull(_wfopen(path.wcstr, "wb".wcstr)) { "无法写入 $path" }
    val written = try {
        bytes.isEmpty() || bytes.usePinned { fwrite(it.addressOf(0), 1.convert(), bytes.size.convert(), file).toInt() == bytes.size }
    } finally {
        check(fclose(file) == 0) { "保存失败：$path" }
    }
    check(written) { "文件写入不完整：$path" }
}

private val bootEnvironment = mapOf("KEEPVERITY" to "true", "KEEPFORCEENCRYPT" to "true", "PATCHVBMETAFLAG" to "false")

private class BootWorkspace(val dir: String, private val executable: String) {
    fun path(name: String) = "$dir\\${name.replace('/', '\\')}"
    fun run(vararg args: String): CommandResult = runCommand(
        executable, args.toList(), workDir = dir, preserveArgsVerbatim = true, environment = bootEnvironment,
    )
    fun checked(vararg args: String): CommandResult = run(*args).also { result ->
        check(result.exitCode == 0) { "magiskboot ${args.first()} 失败 (${result.exitCode}) ${result.outputLines.takeLast(3).joinToString(" ")}" }
    }
    fun copyIn(source: String, name: String) {
        check(copyFile(source, path(name)) && fileSize64(source) == fileSize64(path(name))) { "无法完整复制 $name" }
    }
    fun cpio(vararg commands: String) = checked("cpio", "ramdisk.cpio", *commands)
    private val entries = mutableMapOf<String, ByteArray>()
    fun inspectRamdisk() = validateBootCpio(path("ramdisk.cpio"), entries)
    fun entryBytes(name: String): ByteArray = checkNotNull(entries[name]) { "ramdisk 中缺少 $name" }
    fun entryExists(name: String): Boolean = name in entries
}

private fun packageImage(partition: String): String? = resolveFirstExistingPath(listOf(
    ".\\firmware-update\\$partition.img", ".\\$partition.img",
))

private fun detectBootKmi(tool: String, boot: String): String? {
    val dir = checkNotNull(createWorkDirectory("kmi")) { "无法创建内核识别目录" }
    try {
        val ws = BootWorkspace(dir, tool)
        ws.copyIn(boot, "boot.img")
        ws.checked("unpack", "boot.img")
        return readKernelSuKmiFromFile(ws.path("kernel"))
    } finally {
        removePath(dir)
    }
}

// magiskboot can accept a truncated CPIO as an empty or partial archive. Validate the
// full newc member, including its trailer, before letting a rewrite discard any data.
private fun validateBootCpio(path: String, entries: MutableMap<String, ByteArray>) {
    val bytes = readAllBytesUnicodeSafe(path)
    entries.clear()
    var offset = 0
    var hasInit = false
    while (offset <= bytes.size - 110) {
        val magic = bytes.decodeToString(offset, offset + 6)
        require(magic == "070701" || magic == "070702") { "ramdisk 含有无效的 CPIO 文件头" }
        fun field(index: Int): Long = bytes.decodeToString(offset + 6 + index * 8, offset + 14 + index * 8)
            .toLongOrNull(16) ?: error("ramdisk 的 CPIO 字段损坏")
        val mode = field(1).toInt()
        val dataSize = field(6)
        val nameSize = field(11)
        val nameStart = offset + 110
        val nameEnd = nameStart.toLong() + nameSize
        val dataStart = (nameEnd + 3L) and -4L
        val dataEnd = dataStart + dataSize
        val next = (dataEnd + 3L) and -4L
        require(nameSize > 0 && dataSize >= 0 && next <= bytes.size && bytes[nameEnd.toInt() - 1] == 0.toByte()) {
            "ramdisk 的 CPIO 文件长度无效或内容被截断"
        }
        val name = bytes.decodeToString(nameStart, nameEnd.toInt() - 1).removePrefix("./")
        if (magic == "070702") {
            var sum = 0L
            for (i in dataStart.toInt() until dataEnd.toInt()) sum += bytes[i].toInt() and 255
            require((sum and 0xffffffffL) == field(12)) { "ramdisk 条目 $name 的校验和不符" }
        }
        if (name == "TRAILER!!!") {
            require(dataSize == 0L && (next.toInt() until bytes.size).all { bytes[it] == 0.toByte() }) { "ramdisk 含有无法安全重打包的额外内容" }
            require(hasInit) { "ramdisk 缺少有效的 init，请选择正确的启动分区" }
            return
        }
        require(entries.put(name, bytes.copyOfRange(dataStart.toInt(), dataEnd.toInt())) == null) { "ramdisk 中存在重复条目：$name" }
        if (name == "init") {
            require(!hasInit && dataSize > 0 && (mode and 0xf000) == 0x8000 && (mode and 0x49) != 0) { "ramdisk 中的 init 不符合启动分区格式" }
            hasInit = true
        }
        offset = next.toInt()
    }
    error("ramdisk 缺少完整的 CPIO 结束标记")
}

// Keep magiskboot's raw (possibly compressed) kernel and DTB from unpack -n.
// Only the ramdisk is expanded. The repacker can then use the exact stock kernel bytes.
private fun BootWorkspace.unpackRaw(image: String): Boolean {
    require(readPrefix(path(image), 8).decodeToString() == "ANDROID!") { "$image 缺少 Android boot 镜像头" }
    checked("unpack", "-n", image)
    val raw = path("ramdisk.cpio")
    require((fileSize64(raw) ?: 0) > 0) { "$image 不含可修补的 ramdisk，请选择包含原厂 init 的分区" }
    val uncompressed = readPrefix(raw, 6).decodeToString() in setOf("070701", "070702")
    if (!uncompressed) {
        checked("decompress", "ramdisk.cpio", "uncompressed.cpio")
        copyIn(path("uncompressed.cpio"), "ramdisk.cpio")
    }
    inspectRamdisk()
    return fileExistsUnicodeSafe(path("kernel"))
}

private fun BootWorkspace.checksum(name: String): String = checked("sha1", name).outputLines
    .map { it.trim().lowercase() }.firstOrNull { it.matches(Regex("[0-9a-f]{40}")) }
    ?: error("无法校验 $name")

private data class PatchContents(val title: String, val expectedFiles: Map<String, String>)

private fun prepareRootImage(
    target: BootPatchTarget,
    needsKmi: Boolean,
    appendLog: (String) -> Unit,
    patch: (BootWorkspace, String?, Int) -> PatchContents,
): PreparedFlashImage? = try {
    val tool = verifiedMagiskboot()
    val boot = packageImage("boot")
    val initBoot = packageImage("init_boot")
    // Check the user's explicit selection before unpacking anything or resolving remote assets.
    selectTargetBootPartition(target, initBoot != null, boot != null, null)
    val inspectKmi = needsKmi || (target == BootPatchTarget.Auto && initBoot != null && boot != null)
    val kmi = if (inspectKmi && boot != null) detectBootKmi(tool, boot) else null
    if (needsKmi) requireNotNull(kmi) { "KernelSU-LKM 需要此 ROM 对应的 GKI boot.img 才能确认 KMI，无法选择内核模块" }
    val partition = selectTargetBootPartition(target, initBoot != null, boot != null, kmi)
    val source = requireNotNull(if (partition == "boot") boot else initBoot)
    val imageName = "$partition.img"
    appendLog("离线修补 $imageName${kmi?.let { "，内核 KMI 为 $it" }.orEmpty()}")
    val root = checkNotNull(createWorkDirectory("patched_$partition")) { "无法创建修补输出目录" }
    val working = "$root\\work"
    val checking = "$root\\verify"
    var complete = false
    try {
        check(ensureDirectoryUnicodeSafe(working) && ensureDirectoryUnicodeSafe(checking)) { "无法创建修补工作目录" }
        val ws = BootWorkspace(working, tool)
        ws.copyIn(source, imageName)
        val hasKernel = ws.unpackRaw(imageName)
        require(partition != "boot" || hasKernel) { "boot.img 中缺少内核" }
        require(partition != "init_boot" || !hasKernel) { "所选 init_boot.img 中含有内核，请检查分区文件" }
        val rawKernelHash = if (hasKernel) ws.checksum("kernel") else null
        val cpioStatus = ws.run("cpio", "ramdisk.cpio", "test").exitCode
        val contents = patch(ws, kmi, cpioStatus)
        val outputName = "patched_$imageName"
        ws.checked("repack", imageName, outputName)
        val hasAvb = checkPatchedImageSize(ws.path(imageName), ws.path(outputName))

        val verify = BootWorkspace(checking, tool)
        verify.copyIn(ws.path(outputName), outputName)
        val outputHasKernel = verify.unpackRaw(outputName)
        check(hasKernel == outputHasKernel && (!hasKernel || rawKernelHash == verify.checksum("kernel"))) { "修补镜像与原厂内核不一致" }
        // Read CPIO bytes directly. On Windows, extracting a mode 000 member creates an unreadable file.
        contents.expectedFiles.forEach { (entry, file) ->
            val actual = verify.entryBytes(entry)
            val expected = readAllBytesUnicodeSafe(ws.path(file))
            check(actual.isNotEmpty() && actual.contentEquals(expected)) { "修补镜像回读校验失败：$file" }
        }
        val output = "$root\\$outputName"
        check(MoveFileW(verify.path(outputName), output) != 0) { "无法保存已校验的修补镜像" }
        complete = true
        reportReadback(hasAvb, appendLog)
        appendLog("已生成 ${contents.title} 修补镜像 $output")
        PreparedFlashImage(output, partition, "${contents.title} 离线修补的 $imageName")
    } finally {
        if (complete) {
            removePath(working)
            removePath(checking)
        } else removePath(root)
    }
} catch (e: Exception) {
    appendLog("离线修补失败：${e.message}")
    null
}

private fun extractMagiskPayload(ws: BootWorkspace, apk: String): List<Pair<String, String>> {
    // Extract only named APK entries. The APK's shell script is data describing its payload layout.
    val entries = mapOf(
        "assets/boot_patch.sh" to "layout.sh",
        "lib/arm64-v8a/libmagiskinit.so" to "magiskinit",
        "lib/arm64-v8a/libmagisk.so" to "magisk",
        "lib/arm64-v8a/libmagisk64.so" to "magisk64",
        "lib/arm64-v8a/libmagisk32.so" to "magisk32",
        "lib/armeabi-v7a/libmagisk32.so" to "magisk32",
        "lib/arm64-v8a/libinit-ld.so" to "init-ld",
        "assets/stub.apk" to "stub.apk",
    )
    val literals = entries.entries.joinToString("\n") { "Copy-Entry '${it.key}' '${it.value}'" }
    val script = """
        ${'$'}ErrorActionPreference = 'Stop'
        Add-Type -AssemblyName System.IO.Compression.FileSystem
        ${'$'}dir = '${ws.dir.replace("'", "''")}'
        ${'$'}zip = [System.IO.Compression.ZipFile]::OpenRead('${apk.replace("'", "''")}')
        function Copy-Entry([string]${'$'}entryName, [string]${'$'}name) {
            ${'$'}entry = ${'$'}zip.GetEntry(${'$'}entryName)
            ${'$'}out = Join-Path ${'$'}dir ${'$'}name
            if (${'$'}null -ne ${'$'}entry -and !(Test-Path -LiteralPath ${'$'}out)) {
                [System.IO.Compression.ZipFileExtensions]::ExtractToFile(${'$'}entry, ${'$'}out)
            }
        }
        try {
            $literals
        } finally { ${'$'}zip.Dispose() }
    """.trimIndent()
    check(runPatchPowerShellScript(script) == 0) { "无法读取所选 Magisk APK" }
    val layout = readAllBytesUnicodeSafe(ws.path("layout.sh")).decodeToString()
    val writesInit = "add 0750 init magiskinit" in layout || "add 0750 \$INIT magiskinit" in layout
    require(writesInit && hasValidElfFile(ws.path("magiskinit")) && isArmElf(ws.path("magiskinit"))) {
        "APK 缺少兼容的 ARM64 magiskinit 或 boot_patch.sh"
    }
    val candidates = mapOf("magisk.xz" to "magisk", "magisk64.xz" to "magisk64", "magisk32.xz" to "magisk32",
        "init-ld.xz" to "init-ld", "stub.xz" to "stub.apk")
    val requested = Regex("""overlay\.d/sbin/([A-Za-z0-9._-]+\.xz)""").findAll(layout).map { it.groupValues[1] }.distinct().toList()
    require(requested.isNotEmpty() && requested.all { it in candidates }) { "无法识别此版本的 Magisk ramdisk 文件布局" }
    val selected = requested.mapNotNull { dest ->
        val file = candidates.getValue(dest)
        val payload = ws.path(file)
        if (file == "magisk32" && "SKIP32" in layout && !fileExistsUnicodeSafe(payload)) return@mapNotNull null
        if (file == "stub.apk") {
            require(readPrefix(payload, 4).contentEquals(byteArrayOf(0x50, 0x4b, 3, 4))) { "APK 缺少有效的 assets/stub.apk" }
        } else {
            require(isArmElf(payload, is32 = file == "magisk32")) { "Magisk APK 内的 $file 缺失或架构不兼容" }
        }
        dest to file
    }
    require(selected.any { it.second == "magisk" || it.second == "magisk64" }) { "Magisk APK 缺少 ARM64 主程序" }
    return selected
}

internal fun prepareOfflineMagiskImage(
    target: BootPatchTarget,
    managerId: String?,
    appendLog: (String) -> Unit,
    onDownloadProgressUpdate: (ManagerDownloadProgress) -> Unit,
): PreparedFlashImage? = prepareRootImage(target, false, appendLog) { ws, _, status ->
    require(!ws.entryExists("kernelsu.ko")) { "当前镜像已被 KernelSU 修补，请使用原始未修补镜像" }
    require(status in 0..1) { "当前 ramdisk 含有不支持的改动，请使用原始未修补镜像" }
    var preinit: String? = null
    val stockHash = if (status == 1) {
        require(ws.entryExists(".backup/.magisk") && (ws.entryExists(".backup/init") || ws.entryExists(".backup/init.xz"))) {
            "当前 Magisk 镜像缺少原始 init 备份，请使用原始镜像"
        }
        val previousConfig = ws.entryBytes(".backup/.magisk")
        ws.cpio("restore")
        ws.inspectRamdisk()
        check(ws.run("cpio", "ramdisk.cpio", "test").exitCode == 0) { "无法还原 Magisk 镜像中的原始 ramdisk" }
        val values = previousConfig.decodeToString().lineSequence().associate {
            it.substringBefore('=') to it.substringAfter('=', "").trim()
        }
        preinit = values["PREINITDEVICE"]?.takeIf { it.matches(Regex("[A-Za-z0-9_.-]+")) }
        requireNotNull(values["SHA1"]?.takeIf { it.matches(Regex("[A-Fa-f0-9]{40}")) }) { "缺少原始 Magisk 镜像校验值，请使用原始镜像" }
    } else {
        require(!ws.entryExists(".backup/.magisk")) { "Magisk ramdisk 标记不完整，请使用原始镜像" }
        ws.checksum(if (fileExistsUnicodeSafe(ws.path("boot.img"))) "boot.img" else "init_boot.img")
    }
    val apk = checkNotNull(resolveMagiskApk(managerId, appendLog, onDownloadProgressUpdate)) { "无法获取所选 Magisk APK" }
    val payload = extractMagiskPayload(ws, apk)
    ws.copyIn(ws.path("ramdisk.cpio"), "ramdisk.cpio.orig")
    val config = buildString {
        append("KEEPVERITY=true\nKEEPFORCEENCRYPT=true\nRECOVERYMODE=false\nVENDORBOOT=false\n")
        preinit?.let { append("PREINITDEVICE=$it\n") }
        append("SHA1=$stockHash\n")
    }
    writeRawBytes(ws.path("config"), config.encodeToByteArray())
    val expected = linkedMapOf("init" to "magiskinit", ".backup/.magisk" to "config")
    val commands = mutableListOf("add 0750 init magiskinit", "mkdir 0750 overlay.d", "mkdir 0750 overlay.d/sbin")
    for ((dest, file) in payload) {
        ws.checked("compress=xz", file, dest)
        require((fileSize64(ws.path(dest)) ?: 0) > 0) { "Magisk 压缩失败：$file" }
        commands += "add 0644 overlay.d/sbin/$dest $dest"
        expected["overlay.d/sbin/$dest"] = dest
    }
    commands += listOf("patch", "backup ramdisk.cpio.orig", "mkdir 000 .backup", "add 000 .backup/.magisk config")
    val stockInit = ws.entryBytes("init")
    ws.cpio(*commands.toTypedArray())
    ws.inspectRamdisk()
    check(ws.run("cpio", "ramdisk.cpio", "test").exitCode == 1 && (ws.entryExists(".backup/init") || ws.entryExists(".backup/init.xz"))) {
        "Magisk 修补镜像缺少有效的原始 ramdisk 备份"
    }
    if (ws.entryExists(".backup/init")) {
        check(ws.entryBytes(".backup/init").contentEquals(stockInit)) { "Magisk 备份与原始 init 不一致" }
        writeRawBytes(ws.path("original-init"), stockInit)
        expected[".backup/init"] = "original-init"
    }
    PatchContents("Magisk", expected)
}

// Mirrors APatch's checkSuperKeyValidation, restricted to characters that survive every
// command-line layer unchanged. An empty key means the manager authorizes itself (APatch "su").
private val superKeyCharset = Regex("[A-Za-z0-9_.@#%+=-]+")

internal fun kernelPatchSuperKeyError(key: String): String? = when {
    key.isEmpty() -> null
    key.length !in 8..63 -> "超级密钥长度需为 8~63 位"
    !superKeyCharset.matches(key) -> "超级密钥只能包含字母、数字和 _ . @ # % + = -"
    key.none(Char::isLetter) || key.none(Char::isDigit) -> "超级密钥需同时包含字母和数字"
    else -> null
}

internal fun isKernelPatched(listing: List<String>): Boolean? {
    val values = listing.map { it.trim() }.filter { it.startsWith("patched=") }.map { it.substringAfter('=') }
    return when {
        values.isEmpty() -> null
        values.all { it == "true" } -> true
        values.all { it == "false" } -> false
        else -> null
    }
}

internal fun hasKernelConfig(ikconfig: List<String>, option: String): Boolean = ikconfig.any { it.trim() == "$option=y" }

private fun ByteArray.avbNumber(offset: Int, length: Int): Long {
    var value = 0L
    for (i in offset until offset + length) value = (value shl 8) or (this[i].toLong() and 255)
    require(value >= 0) { "AVB 字段超出可寻址范围" }
    return value
}

// AVB integers are big-endian. Read only the footer and the fixed VBMeta header.
private fun validateAvbIfPresent(path: String, size: Long): Boolean {
    if (size < 64) return false
    val file = requireNotNull(_wfopen(path.wcstr, "rb".wcstr)) { "无法读取 AVB 元数据" }
    fun read(offset: Long, count: Int): ByteArray {
        require(_fseeki64(file, offset, SEEK_SET) == 0) { "无法定位 AVB 元数据" }
        return ByteArray(count).also { bytes ->
            require(bytes.usePinned { fread(it.addressOf(0), 1.convert(), count.convert(), file).toInt() } == count) { "AVB 元数据不完整" }
        }
    }
    try {
        val end = size - 64
        val footer = read(end, 64)
        if (footer.decodeToString(0, 4) != "AVBf") return false
        require(footer.avbNumber(4, 4) == 1L && footer.avbNumber(8, 4) == 0L) { "AVB footer 版本必须为 1.0" }
        val original = footer.avbNumber(12, 8)
        val offset = footer.avbNumber(20, 8)
        val length = footer.avbNumber(28, 8)
        require(original in 1..offset && offset <= end && length in 256..(end - offset)) { "AVB footer 指向的镜像或元数据越界" }
        val header = read(offset, 256)
        require(header.decodeToString(0, 4) == "AVB0" && header.avbNumber(4, 4) == 1L) { "无效的 AVB0 元数据头" }
        val auth = header.avbNumber(12, 8)
        val aux = header.avbNumber(20, 8)
        require(auth % 64 == 0L && aux % 64 == 0L && auth <= length - 256 && aux == length - 256 - auth) { "AVB0 数据块长度无效" }
        for (field in listOf(32, 48, 64, 80, 96)) {
            val block = if (field < 64) auth else aux
            val start = header.avbNumber(field, 8)
            require(start <= block && header.avbNumber(field + 8, 8) <= block - start) { "AVB0 元数据字段越界" }
        }
        return true
    } finally { fclose(file) }
}

internal fun checkPatchedImageSize(original: String, patched: String): Boolean {
    val inputSize = requireNotNull(fileSize64(original)) { "无法读取输入镜像大小" }
    val outputSize = requireNotNull(fileSize64(patched)) { "无法读取修补镜像大小" }
    require(outputSize >= 4096) { "修补镜像过短 ($outputSize)" }
    if (!validateAvbIfPresent(original, inputSize)) return false
    require(outputSize == inputSize) { "带 AVB footer 的修补镜像必须与输入等长 ($outputSize / $inputSize)" }
    require(validateAvbIfPresent(patched, outputSize)) { "修补镜像丢失 AVB footer" }
    return true
}

private fun reportReadback(hasAvb: Boolean, appendLog: (String) -> Unit) {
    appendLog("修补内容回读通过")
    if (hasAvb) appendLog("AVB 元数据结构校验通过。设备能否启动已修改的镜像取决于 BL 解锁及验签策略。")
}

internal fun prepareOfflineKernelPatchImage(
    variantId: String?,
    superKey: String,
    appendLog: (String) -> Unit,
): PreparedFlashImage? = try {
    kernelPatchSuperKeyError(superKey)?.let { error(it) }
    val assets = checkNotNull(resolveKernelPatchAssets(variantId, appendLog)) { "内置 KernelPatch 修补工具不完整，请重新获取 WinFlasher" }
    val tool = verifiedMagiskboot()
    val boot = requireNotNull(packageImage("boot")) { "${assets.title} 需要刷机包中的 boot.img" }
    appendLog("离线修补 boot.img，方案 ${assets.title}")
    appendLog(if (superKey.isEmpty()) "未设置超级密钥，开机后由管理器签名授权" else "已设置自定义超级密钥（不会写入日志）")
    val root = checkNotNull(createWorkDirectory("patched_boot")) { "无法创建修补输出目录" }
    val working = "$root\\work"
    val checking = "$root\\verify"
    var complete = false
    try {
        check(ensureDirectoryUnicodeSafe(working) && ensureDirectoryUnicodeSafe(checking)) { "无法创建修补工作目录" }
        val ws = BootWorkspace(working, tool)
        ws.copyIn(boot, "boot.img")
        require(readPrefix(ws.path("boot.img"), 8).decodeToString() == "ANDROID!") { "boot.img 缺少 Android boot 镜像头" }
        // Full unpack: kptools needs the decompressed Image; repack restores the original codec.
        ws.checked("unpack", "boot.img")
        require((fileSize64(ws.path("kernel")) ?: 0) > 0) { "boot.img 中缺少内核，KernelPatch 需要包含内核的 boot 分区" }
        val ramdiskHash = if (fileExistsUnicodeSafe(ws.path("ramdisk.cpio"))) ws.checksum("ramdisk.cpio") else null
        ws.copyIn(assets.kpimgPath, "kpimg")

        fun kptools(vararg args: String, capture: Boolean = true): StreamCommandResult =
            runPrivateProcess(assets.kptoolsPath, args.toList(), working, capture)

        fun inspect(option: String): List<String> {
            val result = kptools(option, "-i", "kernel")
            check(result.exitCode == 0) { "kptools 内核检查失败 (${result.exitCode})" }
            return result.outputLines
        }
        when (isKernelPatched(inspect("-l"))) {
            true -> error("boot.img 已被 KernelPatch 修补，请提供原始未修补的 boot.img，以保留已有 KPM 和密钥配置")
            false -> Unit
            null -> error("kptools 无法识别此内核")
        }
        val ikconfig = inspect("-f")
        require(hasKernelConfig(ikconfig, "CONFIG_KALLSYMS")) { "该内核未开启 CONFIG_KALLSYMS（或缺少 ikconfig），KernelPatch 无法修补" }
        if (!hasKernelConfig(ikconfig, "CONFIG_KALLSYMS_ALL")) {
            appendLog("警告：内核未开启 CONFIG_KALLSYMS_ALL，修补后可能无法开机，请保留原厂 boot.img")
        }
        check(MoveFileW(ws.path("kernel"), ws.path("kernel.ori")) != 0) { "无法备份原始内核" }
        val args = mutableListOf("-p", "-i", "kernel.ori", "-k", "kpimg", "-o", "kernel")
        // kptools 0.13.9 accepts the hash-mode key only via -S KEY in the child argv.
        if (superKey.isNotEmpty()) args += listOf("-S", superKey)
        val patch = kptools(*args.toTypedArray(), capture = false)
        check(patch.exitCode == 0 && (fileSize64(ws.path("kernel")) ?: 0) > 0) { "kptools 修补内核失败 (${patch.exitCode})" }
        check(isKernelPatched(inspect("-l")) == true) { "修补后的内核缺少 KernelPatch 标记" }
        val patchedKernelHash = ws.checksum("kernel")

        val outputName = "patched_boot.img"
        ws.checked("repack", "boot.img", outputName)
        val hasAvb = checkPatchedImageSize(ws.path("boot.img"), ws.path(outputName))

        val verify = BootWorkspace(checking, tool)
        verify.copyIn(ws.path(outputName), outputName)
        verify.checked("unpack", outputName)
        check(verify.checksum("kernel") == patchedKernelHash) { "回读校验失败：boot.img 中的内核与修补结果不一致" }
        val verifyRamdisk = if (fileExistsUnicodeSafe(verify.path("ramdisk.cpio"))) verify.checksum("ramdisk.cpio") else null
        check(verifyRamdisk == ramdiskHash) { "回读校验失败：ramdisk 被意外改动" }

        val output = "$root\\$outputName"
        check(MoveFileW(verify.path(outputName), output) != 0) { "无法保存已校验的修补镜像" }
        complete = true
        reportReadback(hasAvb, appendLog)
        appendLog("已生成 ${assets.title} 修补镜像 $output")
        appendLog("开机后请安装对应管理器：${assets.managerUrl}")
        PreparedFlashImage(output, "boot", "${assets.title} 离线修补的 boot.img")
    } finally {
        if (complete) {
            removePath(working)
            removePath(checking)
        } else removePath(root)
    }
} catch (e: Exception) {
    appendLog("离线修补失败：${e.message}")
    null
}

internal fun prepareOfflineKernelSuImage(
    target: BootPatchTarget,
    managerId: String?,
    appendLog: (String) -> Unit,
    onDownloadProgressUpdate: (ManagerDownloadProgress) -> Unit,
): PreparedFlashImage? = prepareRootImage(target, true, appendLog) { ws, detectedKmi, status ->
    val kmi = requireNotNull(detectedKmi)
    require(!ws.entryExists(".backup/.magisk")) { "当前镜像已被 Magisk 修补，请使用原始未修补镜像" }
    val installed = ws.entryExists("kernelsu.ko")
    val hasBackup = ws.entryExists("init.real")
    // Some magiskboot versions also flag the init.real kept by a previous KernelSU install.
    require((status == 0 || (installed && status == 4)) && installed == hasBackup) {
        "当前 ramdisk 中的 ROOT 标记或原始 init 备份异常，请使用原始未修补镜像"
    }
    val assets = checkNotNull(resolveKernelSuOfflineAssets(managerId, kmi, appendLog, onDownloadProgressUpdate)) {
        "缺少与 $kmi 对应的 KernelSU-LKM 资源"
    }
    require(assets.kmi == kmi && hasValidElfFile(assets.ksuinitPath) && hasValidElfFile(assets.koPath)) { "KernelSU-LKM 资源无效或 KMI 不匹配" }
    ws.copyIn(assets.ksuinitPath, "ksuinit")
    ws.copyIn(assets.koPath, "kernelsu.ko")
    writeRawBytes(ws.path("ksu_config"), "bundled=1".encodeToByteArray())
    val originalInit = if (installed) "init.real" else "init"
    ws.cpio("extract $originalInit original-init")
    val commands = buildList {
        if (!installed) add("mv init init.real")
        add("add 0755 init ksuinit")
        add("add 0755 kernelsu.ko kernelsu.ko")
        add("add 0644 ksu_config ksu_config")
        if (installed) addAll(listOf("rm allow_shell", "rm force_debuggable", "rm adb_debug.prop"))
    }
    ws.cpio(*commands.toTypedArray())
    PatchContents(assets.variantTitle, mapOf("init" to "ksuinit", "kernelsu.ko" to "kernelsu.ko", "ksu_config" to "ksu_config", "init.real" to "original-init"))
}
