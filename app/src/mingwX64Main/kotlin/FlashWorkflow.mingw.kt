@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlin.math.max
import kotlin.random.Random
import platform.windows.CopyFileW
import platform.windows.CreateDirectoryW
import platform.windows.DeleteFileW
import platform.windows.FALSE
import platform.windows.FILE_ATTRIBUTE_DIRECTORY
import platform.windows.GetFileAttributesW
import platform.windows.INVALID_FILE_ATTRIBUTES
import platform.windows.MoveFileExW
import platform.windows.MOVEFILE_REPLACE_EXISTING

internal data class CommandResult(
    val exitCode: Int,
    val commandText: String,
    val outputLines: List<String>,
)

internal data class PreparedFlashImage(
    val imagePath: String,
    val partition: String,
    val description: String,
)

data class RootPreparationResult(
    val imagePath: String,
    val partition: String,
    val description: String,
)

@Suppress("UNUSED_PARAMETER") // rootDebugMode is retained for callers of the original workflow.
fun executeFlashWorkflow(
    serial: String,
    flashMode: FlashMode,
    rootMode: RootMode,
    rootManagerVersion: String?,
    rootDebugMode: Boolean,
    autoReboot: Boolean,
    clearGoogleLock: Boolean,
    verifyPackage: Boolean,
    romPackageInfo: RomPackageInfo,
    appendLog: (String) -> Unit,
    onProgressUpdate: (FlashPartitionProgress) -> Unit = {},
    onExtractionProgressUpdate: (ZstdExtractionProgress) -> Unit = {},
    onWaitProgressUpdate: (WaitProgress) -> Unit = {},
    onManagerDownloadProgressUpdate: (ManagerDownloadProgress) -> Unit = {},
    bootPatchTarget: BootPatchTarget = BootPatchTarget.Auto,
    superKey: String = "",
): Boolean {
    appendLog("开始处理刷机任务")
    appendLog("目标设备 $serial")
    appendLog("刷写方式 ${flashMode.title}")
    appendLog("ROOT 方案 ${rootMode.title}")
    onProgressUpdate(FlashPartitionProgress())
    onWaitProgressUpdate(WaitProgress())
    onManagerDownloadProgressUpdate(ManagerDownloadProgress())

    if (verifyPackage && !romPackageInfo.verifiedUser) {
        appendLog("已启用包校验，但当前 ROM 包未通过验证")
        return false
    }
    if (rootMode == RootMode.FolkPatch) {
        kernelPatchSuperKeyError(superKey)?.let { appendLog("刷机已停止：$it"); return false }
    }

    cleanupLegacyTempDirectory(appendLog)
    val zstdPackages = listFilesInDirectory(resolveRuntimePath("."), "*.zstd")
    val superArchives = zstdPackages.map { fileNameWithoutExtension(fileNameOf(it)).lowercase() }.filter(::isPhysicalSuper).toSet()
    if (!verifySuperArchives(superArchives, appendLog)) return false
    if (!extractZstdPackages(zstdPackages, appendLog, onExtractionProgressUpdate)) {
        return false
    }
    val firmwareDir = resolveRuntimePath(".\\firmware-update")
    warnIfMissingLogicalPartitions(zstdPackages.isNotEmpty(), appendLog)
    onExtractionProgressUpdate(ZstdExtractionProgress())

    val preparedImage = if (rootMode == RootMode.KeepOriginal) null else {
        prepareRootImage(rootMode, bootPatchTarget, rootManagerVersion, superKey, appendLog, onManagerDownloadProgressUpdate)
            ?: return false
    }
    return flashPreparedFirmware(
        listFilesInDirectory(firmwareDir, "*.img"), preparedImage, superArchives, romPackageInfo.deviceName,
        flashMode, clearGoogleLock, autoReboot, appendLog, onProgressUpdate,
    ) { args -> fastbootCommand(serial, args) }
}

internal fun flashPreparedFirmware(
    files: List<String>,
    prepared: PreparedFlashImage?,
    superArchives: Set<String>,
    expectedProduct: String,
    flashMode: FlashMode,
    clearGoogleLock: Boolean,
    autoReboot: Boolean,
    appendLog: (String) -> Unit,
    onProgressUpdate: (FlashPartitionProgress) -> Unit = {},
    command: (List<String>) -> CommandResult,
): Boolean {
    val flashTargets = files.map { path ->
        PreparedFlashImage(path, partitionNameForFile(fileNameOf(path)), "ROM 原始镜像")
    }.toMutableList()
    if (prepared != null) {
        flashTargets.removeAll { it.partition.equals(prepared.partition, true) }
        flashTargets += prepared
        appendLog("已使用 ${prepared.partition} 修补镜像覆盖原始镜像")
    }
    flashTargets.removeAll { isSkippedFlashPartition(it.partition) }
    if (flashTargets.isEmpty()) {
        appendLog("过滤后没有可刷写镜像，已停止刷机")
        return false
    }
    flashTargets.sortWith(compareBy<PreparedFlashImage> { physicalFlashOrder(it.partition) }.thenBy { it.partition.lowercase() })
    val superImages = flashTargets.filter { isPhysicalSuper(it.partition) }.associate { it.partition.lowercase() to it.imagePath }
    val dualSuper = "super_ext" in superImages
    fun getVar(key: String): String? = command(listOf("getvar", key)).let {
        if (it.exitCode == 0) fastbootValue(it.outputLines, key) else null
    }
    val hasSlots: Boolean
    try {
        val product = getVar("product")
        val expected = expectedProduct.trim()
        require(expected.isNotEmpty() && !expected.equals("unknown", true) && expected.equals(product, true)) {
            "机型不匹配：刷机包 $expected，设备 ${product ?: "未知"}"
        }
        verifyPhysicalSuper(superImages, superArchives)
        val probe = prepared?.partition ?: "boot"
        hasSlots = resolveBootSlots(getVar("slot-count"), getVar("has-slot:$probe"))
        require(!dualSuper || hasSlots) { "双 super 包需要 A/B 设备" }
        require(!hasSlots || flashTargets.none { slotSuffix.containsMatchIn(it.partition) }) {
            "刷机包包含分槽别名，无法确定唯一的 A 槽刷写目标"
        }
        for (target in flashTargets.filter { it.partition.equals("boot", true) || it.partition.equals("init_boot", true) }) {
            if (target.partition != probe) {
                val flag = getVar("has-slot:${target.partition}")
                require(flag == null || flag.equals(if (hasSlots) "yes" else "no", true)) { "${target.partition} 的槽位信息不一致" }
            }
            val name = if (hasSlots) "${target.partition}_a" else target.partition
            val capacity = partitionSize(getVar("partition-size:$name"))
            val size = fileSize64(target.imagePath)
            require(size != null && size > 0 && (capacity == null || size <= capacity)) {
                "$name 分区容量 ${capacity ?: "未知"}，镜像大小 ${size ?: "未知"}"
            }
        }
    } catch (e: Exception) {
        appendLog("刷机已停止：${e.message}")
        return false
    }
    fun write(args: List<String>): Boolean {
        val result = command(args)
        if (result.exitCode != 0) result.outputLines.filter(String::isNotBlank).forEach(appendLog)
        return result.exitCode == 0
    }
    val stages = buildPartitionStages(
        flashMode = flashMode,
        flashTargets = flashTargets,
        autoReboot = autoReboot,
        clearGoogleLock = clearGoogleLock,
    )
    var completedCount = 0

    fun activateStage(stage: String) {
        val currentIndex = stages.indexOf(stage).takeIf { it >= 0 } ?: return
        onProgressUpdate(
            FlashPartitionProgress(
                stages = stages,
                currentIndex = currentIndex,
                completedCount = completedCount,
            ),
        )
    }

    fun completeStage(stage: String) {
        val currentIndex = stages.indexOf(stage).takeIf { it >= 0 } ?: return
        completedCount = max(completedCount, currentIndex + 1)
        onProgressUpdate(
            FlashPartitionProgress(
                stages = stages,
                currentIndex = if (completedCount >= stages.size) stages.lastIndex else completedCount,
                completedCount = completedCount,
            ),
        )
    }

    if (stages.isNotEmpty()) {
        onProgressUpdate(FlashPartitionProgress(stages = stages, currentIndex = 0, completedCount = 0))
    }

    appendLog("=========================== 开始刷机 =================================")
    if (hasSlots && !dualSuper && !write(listOf("set_active", "a"))) {
        appendLog("设置活动槽位 A 失败，已停止刷机")
        return false
    }

    for (target in flashTargets) {
        activateStage(target.partition)
        appendLog("刷入分区 ${target.partition}")
        val args = buildList {
            if (hasSlots && !isPhysicalSuper(target.partition)) add("--slot=a")
            addAll(listOf("flash", target.partition, target.imagePath))
        }
        val success = write(args)
        if (!success) {
            appendLog("刷入 ${target.partition} 失败")
            return false
        }
        completeStage(target.partition)
    }

    if (dualSuper && !write(listOf("set_active", "a"))) {
        appendLog("激活 A 槽失败，已停止刷机")
        return false
    }
    if (flashMode == FlashMode.CleanData) {
        activateStage("userdata")
        appendLog("用户数据正在清除中...")
        if (!write(listOf("erase", "userdata"))) {
            if (dualSuper) return false
            appendLog("清除 userdata 失败，继续执行")
        }
        if (!write(listOf("erase", "metadata"))) {
            if (dualSuper) return false
            appendLog("清除 metadata 失败，继续执行")
        }
        completeStage("userdata")
    }

    appendLog("分区刷写阶段完成")
    if (clearGoogleLock) {
        activateStage("frp")
        appendLog("正在清除谷歌锁 frp")
        if (!write(listOf("erase", "frp"))) {
            appendLog("清除 frp 失败")
            return false
        }
        completeStage("frp")
    }

    if (autoReboot) {
        activateStage("reboot")
        appendLog("发送重启命令")
        if (!write(listOf("reboot"))) {
            appendLog("重启命令执行失败")
            return false
        }
        completeStage("reboot")
    } else {
        appendLog("已关闭自动开机")
    }

    appendLog("刷机流程执行完成")
    return true
}

private val slotSuffix = Regex("_(?:ab|a|b)$", RegexOption.IGNORE_CASE)

internal fun isSkippedFlashPartition(partition: String): Boolean =
    partition.lowercase().replace(slotSuffix, "") in setOf("efisp", "abl_loadelisp", "abl_loadefisp")

private fun resolveBootSlots(count: String?, hasSlot: String?): Boolean {
    val fromCount = when (count?.trim()?.lowercase()) {
        "2" -> true
        "0", "1" -> false
        null, "", "unknown" -> null
        else -> error("设备报告不支持的 slot-count：$count")
    }
    val fromPartition = when (hasSlot?.trim()?.lowercase()) {
        "yes" -> true
        "no" -> false
        null, "", "unknown" -> null
        else -> error("设备报告无效的 has-slot：$hasSlot")
    }
    require(fromCount == null || fromPartition == null || fromCount == fromPartition) { "设备槽位信息矛盾" }
    return fromPartition ?: fromCount ?: error("无法确定设备槽位")
}

private fun buildPartitionStages(
    flashMode: FlashMode,
    flashTargets: List<PreparedFlashImage>,
    autoReboot: Boolean,
    clearGoogleLock: Boolean,
): List<String> {
    val stages = mutableListOf<String>()
    stages += flashTargets.map { it.partition }
    if (flashMode == FlashMode.CleanData) stages += "userdata"
    if (clearGoogleLock) stages += "frp"
    if (autoReboot) stages += "reboot"
    return stages.distinct()
}

private fun cleanupLegacyTempDirectory(appendLog: (String) -> Unit) {
    val legacyTemp = resolveRuntimePath(".\\Temp").trimEnd('\\')
    val liveTemp = resolveTempPath("").trimEnd('\\')
    if (liveTemp.equals(legacyTemp, ignoreCase = true) || liveTemp.startsWith("$legacyTemp\\", ignoreCase = true)) return
    if (directoryExists(legacyTemp)) {
        appendLog("清理旧的 Temp 目录")
        removePath(legacyTemp)
    }
}

private fun verifySuperArchives(archives: Set<String>, appendLog: (String) -> Unit): Boolean {
    val manifest = resolveRuntimeMetaInfPath("super_archives.sha256")
    if (!fileExists(manifest)) return true
    val names = listOf("super", "super_ext")
    if (archives != names.toSet()) {
        appendLog("双分区刷机包缺少原始 super.zstd 或 super_ext.zstd，请完整解压同一个 ZIP")
        return false
    }
    val entries = readTextLines(manifest).filter { it.isNotBlank() }
    val pattern = Regex("([0-9a-fA-F]{64})  (super|super_ext)\\.zstd")
    val expected = entries.mapNotNull { pattern.matchEntire(it)?.destructured?.let { (hash, name) -> name to hash } }.toMap()
    if (entries.size != names.size || expected.keys != archives) {
        appendLog("双分区刷机包的 SHA-256 清单无效")
        return false
    }
    appendLog("正在校验 super.zstd 和 super_ext.zstd 是否属于本刷机包")
    val checks = names.joinToString("\n") { name ->
        val path = escapeForPowerShell(resolveRuntimePath("$name.zstd"))
        "if ((Get-FileHash -LiteralPath '$path' -Algorithm SHA256 -ErrorAction Stop).Hash -ne '${expected.getValue(name)}') { exit 1 }"
    }
    if (runPatchPowerShellScript("${'$'}ErrorActionPreference = 'Stop'\n$checks") == 0) return true
    appendLog("物理分区镜像 SHA-256 不符或读取失败，请重新完整解压同一个 ZIP")
    return false
}

@OptIn(ExperimentalForeignApi::class)
private fun extractZstdPackages(
    zstdPackages: List<String>,
    appendLog: (String) -> Unit,
    onExtractionProgressUpdate: (ZstdExtractionProgress) -> Unit,
): Boolean {
    if (zstdPackages.isEmpty()) return true

    val brxPath = resolveFirstExistingPath(listOf(".\\META-INF\\brx.exe"))
    if (brxPath == null) {
        appendLog("未找到 brx.exe，无法解压 .zstd 线刷包")
        return false
    }

    val firmwareDir = resolveRuntimePath(".\\firmware-update")
    if (!ensureDirectoryUnicodeSafe(firmwareDir)) {
        appendLog("无法创建 firmware-update 目录")
        return false
    }

    zstdPackages.forEachIndexed { index, packagePath ->
        val partition = fileNameWithoutExtension(fileNameOf(packagePath))
        val outputImage = "$firmwareDir\\$partition.img"
        val partial = "$outputImage.${Random.nextLong().toULong()}.partial"
        appendLog("线刷文件 $partition 正在准备中...")
        onExtractionProgressUpdate(
            ZstdExtractionProgress(
                isActive = true,
                currentFile = "$partition.zstd",
                completedCount = index,
                totalCount = zstdPackages.size,
            ),
        )
        val result = runCommand(
            executable = brxPath,
            args = listOf("-d", packagePath, "-o", partial),
            appendLog = appendLog,
        )
        if (result.exitCode != 0 || (fileSize64(partial) ?: 0L) <= 0L ||
            MoveFileExW(partial, outputImage, MOVEFILE_REPLACE_EXISTING.toUInt()) == 0) {
            DeleteFileW(partial)
            appendLog("$partition.zstd 解压失败")
            onExtractionProgressUpdate(
                ZstdExtractionProgress(
                    isActive = false,
                    currentFile = "$partition.zstd",
                    completedCount = index,
                    totalCount = zstdPackages.size,
                ),
            )
            return false
        }
        // Keep the original archives so a failed or interrupted flash can be retried.
        onExtractionProgressUpdate(
            ZstdExtractionProgress(
                isActive = true,
                currentFile = "$partition.zstd",
                completedCount = index + 1,
                totalCount = zstdPackages.size,
            ),
        )
    }
    return true
}

private fun warnIfMissingLogicalPartitions(
    hasZstdPackages: Boolean,
    appendLog: (String) -> Unit,
) {
    val superImagePath = resolveRuntimePath(".\\firmware-update\\super.img")
    if (!hasZstdPackages && !fileExists(superImagePath)) {
        appendLog("未找到 .zstd 或 firmware-update\\super.img")
        appendLog("当前刷机包不包含逻辑分区")
        appendLog("有可能只会刷入底层分区，而非系统分区")
    }
}

private fun partitionNameForFile(fileName: String): String {
    val rawName = fileName.substringBeforeLast('.', fileName)
    return if (rawName.equals("preloader_raw", ignoreCase = true)) "preloader" else rawName
}

private fun fileNameWithoutExtension(fileName: String): String =
    fileName.substringBeforeLast('.', fileName)

private fun listFilesInDirectory(
    path: String,
    filter: String? = null,
): List<String> {
    if (!directoryExists(path)) return emptyList()
    val outputPath = resolveTempPath(".\\__winflasher_files_${Random.nextInt(100000, 999999)}.txt")
    val filterClause = filter?.let { " -Filter '${escapeForPowerShell(it)}'" } ?: ""
    val script = """
        Get-ChildItem -LiteralPath '${escapeForPowerShell(normalizePath(path))}' -File$filterClause -ErrorAction SilentlyContinue |
            Sort-Object Name |
            ForEach-Object FullName |
            Set-Content -LiteralPath '${escapeForPowerShell(outputPath)}' -Encoding utf8
    """.trimIndent()
    runPatchPowerShellScript(script)
    val files = readTextLines(outputPath)
        .map { it.trim() }
        .filter { it.isNotEmpty() }
    DeleteFileW(outputPath)
    return files
}

internal fun removePath(path: String): Boolean {
    val normalized = normalizePath(path)
    if (!fileExists(normalized) && !directoryExists(normalized)) return true
    val script = """
        Remove-Item -LiteralPath '${escapeForPowerShell(normalized)}' -Force -Recurse -ErrorAction Stop
    """.trimIndent()
    return runPatchPowerShellScript(script) == 0
}

private fun prepareRootImage(
    rootMode: RootMode,
    target: BootPatchTarget,
    managerId: String?,
    superKey: String,
    appendLog: (String) -> Unit,
    onDownloadProgressUpdate: (ManagerDownloadProgress) -> Unit,
): PreparedFlashImage? {
    val image = when (rootMode) {
        RootMode.MagiskPatch -> prepareOfflineMagiskImage(target, managerId, appendLog, onDownloadProgressUpdate)
        RootMode.KernelSuLkm -> prepareOfflineKernelSuImage(target, managerId, appendLog, onDownloadProgressUpdate)
        RootMode.FolkPatch -> prepareOfflineKernelPatchImage(managerId, superKey, appendLog)
        RootMode.KeepOriginal -> null
    } ?: return null
    val validPartition = when {
        rootMode == RootMode.FolkPatch || target == BootPatchTarget.Boot -> image.partition == "boot"
        target == BootPatchTarget.InitBoot -> image.partition == "init_boot"
        else -> image.partition == "boot" || image.partition == "init_boot"
    }
    if (!validPartition || (fileSize64(image.imagePath) ?: 0L) <= 0L) {
        appendLog("修补失败：输出镜像无效或分区与选择不符（${image.partition}）")
        return null
    }
    return image
}

fun executeOfflineRootDebug(
    rootMode: RootMode,
    rootManagerVersion: String?,
    appendLog: (String) -> Unit,
    onManagerDownloadProgressUpdate: (ManagerDownloadProgress) -> Unit = {},
    bootPatchTarget: BootPatchTarget = BootPatchTarget.Auto,
    superKey: String = "",
): Boolean {
    if (rootMode == RootMode.KeepOriginal) {
        appendLog("保留原始镜像，已跳过本机修补")
        return true
    }
    val image = prepareRootImage(rootMode, bootPatchTarget, rootManagerVersion, superKey, appendLog, onManagerDownloadProgressUpdate)
        ?: return false
    appendLog("${image.partition} 离线修补完成，输出文件 ${image.imagePath}")
    return true
}

private fun fastbootCommand(serial: String, args: List<String>): CommandResult {
    val fastbootPath = resolveFirstExistingPath(listOf(".\\META-INF\\fastboot.exe")) ?: "fastboot"
    return runCommand(
        executable = fastbootPath,
        args = buildList {
            add("-s")
            add(serial)
            addAll(args)
        },
        appendLog = null,
    )
}

internal fun resolveFirstExistingPath(candidates: List<String>): String? =
    candidates
        .flatMap(::resolveCandidatePaths)
        .map(::normalizePath)
        .distinct()
        .firstOrNull(::fileExists)

@OptIn(ExperimentalForeignApi::class)
internal fun createWorkDirectory(prefix: String): String? {
    val baseDir = resolveTempPath(".\\WinFlasherWork")
    if (!ensureDirectoryUnicodeSafe(baseDir)) return null
    repeat(8) {
        val candidate = "$baseDir\\${prefix}_${Random.nextInt(100000, 999999)}"
        if (CreateDirectoryW(candidate, null) != 0) return candidate
    }
    return null
}

@OptIn(ExperimentalForeignApi::class)
internal fun copyFile(source: String, target: String): Boolean =
    CopyFileW(normalizePath(source), normalizePath(target), FALSE) != 0

internal fun runCommand(
    executable: String,
    args: List<String>,
    workDir: String? = null,
    appendLog: ((String) -> Unit)? = null,
    preserveArgsVerbatim: Boolean = false,
    environment: Map<String, String> = emptyMap(),
): CommandResult {
    val normalizedWorkDir = normalizePath(workDir ?: ".")
    val executionExecutable = toExecutionPath(executable, normalizedWorkDir)
    val executionArgs = if (preserveArgsVerbatim) args else args.map { toExecutionPath(it, normalizedWorkDir) }
    val displayCommandText = buildDisplayCommandText(executionExecutable, executionArgs)
    appendLog?.invoke("执行 $displayCommandText")

    val scriptPath = resolveTempPath(".\\__winflasher_exec_${Random.nextInt(100000, 999999)}.ps1")
    val environmentSetup = environment.entries.joinToString("\n") { (name, value) ->
        "[Environment]::SetEnvironmentVariable('${escapeForPowerShell(name)}', '${escapeForPowerShell(value)}', 'Process')"
    }
    val script = """
        [Console]::OutputEncoding = [System.Text.UTF8Encoding]::new(${'$'}false)
        Set-Location -LiteralPath '${escapeForPowerShell(normalizedWorkDir)}' -ErrorAction Stop
        $environmentSetup
        ${'$'}exe = '${escapeForPowerShell(executionExecutable)}'
        ${'$'}args = @(${buildPowerShellArrayLiteral(executionArgs)})
        ${'$'}LASTEXITCODE = -1
        & ${'$'}exe @args 2>&1 | ForEach-Object {
            ${'$'}text = if (${'$'}_ -is [System.Management.Automation.ErrorRecord]) {
                ${'$'}_.ToString()
            } else {
                [string]${'$'}_
            }
            if (-not [string]::IsNullOrWhiteSpace(${'$'}text)) {
                [Console]::Out.WriteLine(${'$'}text)
                [Console]::Out.Flush()
            }
        }
        exit ${'$'}LASTEXITCODE
    """.trimIndent()

    if (!writeUtf8BomFile(scriptPath, script)) {
        appendLog?.invoke("无法创建命令代理脚本")
        return CommandResult(exitCode = -1, commandText = displayCommandText, outputLines = emptyList())
    }

    val commandResult = runStreamingShellCommand(
        command = "powershell -NoProfile -ExecutionPolicy Bypass -File ${quoteForCmd(scriptPath)}",
        workingDirectory = normalizedWorkDir,
        onLine = appendLog,
    )
    DeleteFileW(scriptPath)
    return CommandResult(
        exitCode = commandResult.exitCode,
        commandText = displayCommandText,
        outputLines = commandResult.outputLines,
    )
}

private fun buildPowerShellArrayLiteral(args: List<String>): String =
    args.joinToString(", ") { "'${escapeForPowerShell(it)}'" }

private fun toExecutionPath(value: String, baseDir: String): String {
    val normalized = value.replace('/', '\\')
    val equalsIndex = normalized.indexOf('=')
    if (equalsIndex > 0 && equalsIndex < normalized.lastIndex) {
        val prefix = normalized.substring(0, equalsIndex + 1)
        val suffix = normalized.substring(equalsIndex + 1)
        if (isAbsoluteWindowsStylePath(suffix)) {
            return prefix + relativizeWindowsPath(suffix, baseDir)
        }
    }
    return if (isAbsoluteWindowsStylePath(normalized)) {
        relativizeWindowsPath(normalized, baseDir)
    } else {
        normalized
    }
}

private fun relativizeWindowsPath(targetPath: String, baseDir: String): String {
    val normalizedTarget = targetPath.replace('/', '\\').trimEnd('\\')
    val normalizedBase = baseDir.replace('/', '\\').trimEnd('\\')
    if (!isAbsoluteWindowsStylePath(normalizedTarget) || !isAbsoluteWindowsStylePath(normalizedBase)) {
        return normalizedTarget
    }

    val targetDrive = normalizedTarget.substring(0, 2)
    val baseDrive = normalizedBase.substring(0, 2)
    if (!targetDrive.equals(baseDrive, ignoreCase = true)) {
        return normalizedTarget
    }

    val targetParts = normalizedTarget.substring(3).split('\\').filter { it.isNotEmpty() }
    val baseParts = normalizedBase.substring(3).split('\\').filter { it.isNotEmpty() }

    var shared = 0
    while (
        shared < targetParts.size &&
        shared < baseParts.size &&
        targetParts[shared].equals(baseParts[shared], ignoreCase = true)
    ) {
        shared++
    }

    val upward = List(baseParts.size - shared) { ".." }
    val downward = targetParts.drop(shared)
    val relativeParts = upward + downward
    return when {
        relativeParts.isEmpty() -> "."
        relativeParts.firstOrNull() == ".." -> relativeParts.joinToString("\\")
        else -> ".\\" + relativeParts.joinToString("\\")
    }
}

private fun buildDisplayCommandText(executable: String, args: List<String>): String =
    buildList {
        add(quoteForShell(displayPathForLog(executable)))
        addAll(args.map { quoteForShell(displayPathForLog(it)) })
    }.joinToString(" ")

private fun displayPathForLog(value: String): String {
    val normalized = value.replace('/', '\\')
    if (!isAbsoluteWindowsStylePath(normalized)) {
        return if (value.contains('/')) value else normalized
    }

    val runtimeBase = resolveRuntimePath(".").trimEnd('\\')
    val runtimeTemp = resolveTempPath("").trimEnd('\\')

    return when {
        normalized.equals(runtimeBase, ignoreCase = true) -> "."
        normalized.startsWith("$runtimeBase\\", ignoreCase = true) ->
            ".\\" + normalized.substring(runtimeBase.length + 1)
        normalized.equals(runtimeTemp, ignoreCase = true) -> "%TEMP%\\WinFlasher"
        normalized.startsWith("$runtimeTemp\\", ignoreCase = true) ->
            "%TEMP%\\WinFlasher\\" + normalized.substring(runtimeTemp.length + 1)
        else -> normalized
    }
}

private fun isAbsoluteWindowsStylePath(path: String): Boolean =
    path.length >= 3 && path[1] == ':' && (path[2] == '\\' || path[2] == '/')

private fun quoteForShell(value: String): String {
    if (value.isEmpty()) return "\"\""
    val shouldQuote = value.any { it.isWhitespace() || it == '"' || it == '&' || it == '(' || it == ')' }
    return if (!shouldQuote) value else "\"${value.replace("\"", "\\\"")}\""
}

private fun fileNameOf(path: String): String =
    normalizePath(path).substringAfterLast('\\')

private fun normalizePath(path: String): String =
    resolveRuntimePath(path)

private fun quoteForCmd(value: String): String =
    "\"${value.replace("\"", "\"\"")}\""

@OptIn(ExperimentalForeignApi::class)
private fun directoryExists(path: String): Boolean {
    val attributes = GetFileAttributesW(normalizePath(path))
    return attributes != INVALID_FILE_ATTRIBUTES && (attributes and FILE_ATTRIBUTE_DIRECTORY.toUInt()) != 0u
}

@OptIn(ExperimentalForeignApi::class)
private fun fileExists(path: String): Boolean {
    return fileExistsUnicodeSafe(normalizePath(path))
}

@OptIn(ExperimentalForeignApi::class)
private fun writeUtf8BomFile(path: String, content: String): Boolean {
    return writeUtf8BomFileUnicodeSafe(normalizePath(path), content)
}

@OptIn(ExperimentalForeignApi::class)
private fun readTextLines(path: String): List<String> {
    if (!fileExists(path)) return emptyList()
    val bytes = readAllBytes(path)
    if (bytes.isEmpty()) return emptyList()
    val text = bytes.decodeAsUtf8()
        .removePrefix("\uFEFF")
        .replace("\r\n", "\n")
        .replace('\r', '\n')
    return text.split('\n')
}

@OptIn(ExperimentalForeignApi::class)
private fun readAllBytes(path: String): ByteArray {
    return readAllBytesUnicodeSafe(normalizePath(path))
}

@OptIn(ExperimentalForeignApi::class)
private fun ByteArray.decodeAsUtf8(): String {
    val terminated = ByteArray(size + 1)
    copyInto(terminated)
    return terminated.usePinned { pinned -> pinned.addressOf(0).toKString() }
}

private fun escapeForPowerShell(value: String): String =
    value.replace("'", "''")

internal fun runPatchPowerShellScript(script: String): Int {
    val scriptPath = resolveTempPath(".\\__winflasher_ps_${Random.nextInt(100000, 999999)}.ps1")
    if (!writeUtf8BomFile(scriptPath, script)) return -1
    val exitCode = runStreamingShellCommand(
        "powershell -NoProfile -ExecutionPolicy Bypass -File ${quoteForCmd(scriptPath)}",
    ).exitCode
    DeleteFileW(scriptPath)
    return exitCode
}
