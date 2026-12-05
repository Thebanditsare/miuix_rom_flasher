@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

import kotlin.random.Random
import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.windows.CreateDirectoryW
import platform.windows.CryptHashCertificate2
import platform.windows.DeleteFileW
import platform.windows.MOVEFILE_REPLACE_EXISTING
import platform.windows.MoveFileExW

data class RootManagerOption(val id: String, val title: String)

enum class BootPatchTarget { Auto, InitBoot, Boot }

fun BootPatchTarget.displayTitle(firmwareImageInfo: FirmwareImageInfo): String = when (this) {
    BootPatchTarget.Auto -> if (firmwareImageInfo.hasBootImage || firmwareImageInfo.hasInitBootImage) {
        "自动识别（修补前检查镜像）"
    } else {
        "自动识别（等待镜像）"
    }
    BootPatchTarget.InitBoot -> "修补 init_boot.img"
    BootPatchTarget.Boot -> "修补 boot.img"
}

data class ResolvedKernelSuAssets(
    val variantId: String,
    val variantTitle: String,
    val kmi: String,
    val ksuinitPath: String,
    val koPath: String,
    val managerApkPath: String?,
)

private data class ReleaseFile(val name: String, val sha256: String)

private data class KernelSuRelease(
    val id: String,
    val title: String,
    val repo: String,
    val tag: String,
    val manager: ReleaseFile,
    val initSha256: String,
    val moduleHashes: Map<String, String>,
) {
    val baseUrl get() = "https://github.com/$repo/releases/download/$tag"
    // ReSukiSU publishes from a CI tag; show the manager version instead.
    val version get() = if (id == "resukisu") "v4.2.0-rc3" else tag
    fun moduleName(kmi: String) = when (id) {
        "resukisu" -> "${kmi}_kernelsu.ko"
        "kernelsu-next" -> "aarch64_${kmi}_kernelsu.ko"
        else -> "lkm-aarch64-${kmi}_kernelsu.ko"
    }
}

// Release hashes also identify manually supplied files. Multiple Android KMIs share the same
// kernel major/minor, and upstream modules do not always include the Android version in vermagic.
private val kernelSuReleases = listOf(
    KernelSuRelease(
        "kernelsu-official", "KernelSU 官方", "tiann/KernelSU", "v3.3.1",
        ReleaseFile("KernelSU_v3.3.1_32680-release.apk", "b4a059ace71de2fa65cc7f12b1c58d55fc23ab25e057ee4230ce779742abe450"),
        "365c66e5435a9ecdb3dbb23ceda2d9253568defeee3682af95220087094eff5d",
        mapOf(
            "android12-5.10" to "11373ebe84e2ff1848b0e075f6ad325b96f298f19c45db5c180a48119e476256",
            "android13-5.10" to "0714eb724d0ad862e11f560f695aae18f09fd20bffe93129b17d976d253fa29d",
            "android13-5.15" to "70da6b2b93329441b81d18581671ff4e0580984630095bc155b295d07e9802fd",
            "android14-5.15" to "aa0c03bc2e3f70697f66a34231f1ce593b6317dfa7b9850a3ce6fcdbf6b70c3b",
            "android14-6.1" to "27d45be86a68e03aa9d8e103fe229c66245f5c3ddccd236e52272131ad156f0e",
            "android15-6.6" to "e57ce23de951be6b0dee5030f6724322fed126aa4af71828994437bfb0bb61ad",
            "android16-6.12" to "7e25d68419d08535d35e3630d9f0ff1a08e97a7026d36e878991eecb13554d9f",
            "android17-6.18" to "d848bcbeb3f4daffeea4b2ad2d70aac8f79211ce9f15f200dd87c7b8d68ebe30",
        ),
    ),
    KernelSuRelease(
        "kernelsu-next", "KernelSU-Next", "KernelSU-Next/KernelSU-Next", "v3.4.2",
        ReleaseFile("KernelSU_Next_v3.4.2_33355-release.apk", "774a5511f7034a4930e881114e202319cbdc34c5aaaa5c7c6b6d2902364e4c58"),
        "bd7dbc13500819eca90356d6af03647a5ddf11d5a0d6d14c5818066cde0698b3",
        mapOf(
            "android12-5.10" to "9978f9f6b791d9cae8ccab204b4084bb5f5cda5e7641c01809429a93f046a970",
            "android13-5.10" to "e29592cb7196869662df503b116e4efc48c92b0cdf8cb0dfe21e0567e59254c1",
            "android13-5.15" to "d58d71d00e1ff49998a9c6d690fa2d8aa9567959ecff399a1b9ccc20199e68f0",
            "android14-5.15" to "fac9464f54ebca4d1d7fd1ee3a4b8744bcb1965759dc1d7b68346ae9c85c9dd2",
            "android14-6.1" to "961d2ef0e135a71d2620f10ebdc6932ff5b43069c5cf7da595fba5ab666c4b72",
            "android15-6.6" to "8d610b3070d4aa6fb116008c2e2caf4e3972aa73744d9106dc257a50e9bda66d",
            "android16-6.12" to "67c5d9e9026c52ff4c9b2e681aa81d1884160282ecef71bfa72f53e7a8c211e7",
            "android17-6.18" to "71931508be33ae4a0c24e5d727299835bea5add595020adf8e19b87fd223f593",
        ),
    ),
    KernelSuRelease(
        "sukisu-ultra", "SukiSU-Ultra", "SukiSU-Ultra/SukiSU-Ultra", "v3.0.0",
        ReleaseFile("SukiSU_Nova_v3.0.0_35000-arm64-v8a-release.apk", "1202adb835a64d8b3df703da7884a2966f8728c131cffb29fb5f48d31d81ac85"),
        "8ccf81d30ba553aae9c66e617e0440fbad3d1ad48c5f046c636566a448ea1763",
        mapOf(
            "android12-5.10" to "3b669b23b8b826a30666189514fdcf9db8eb11e55453df3c2d9c29d788bca65b",
            "android13-5.10" to "44717e29957cff855f7e6a36cddfab5aad750f75ff208f3c7517a0c60d6ab3c8",
            "android13-5.15" to "d28d9aef604af9d50a74aa04a8651bf46ed9b2d3ef78a4cddbf7b631a773bb3f",
            "android14-5.15" to "71714a9de7dc4de14d3a005c97ff79a3d7d91ff56bc69c305e63663dbe811dff",
            "android14-6.1" to "73748b0b87a674b9384181c52bb38619e9298fee77ca77974b6df1e5f75d095f",
            "android15-6.6" to "e95d40f51d5a6aa59f5321a39e704240569c6bd167131a052678a4871984ec3e",
            "android16-6.12" to "9a9e9288c073a0336143b920356f4f8fce4b1615bd053034782bc99bb57929cb",
            "android17-6.18" to "823a82a7a40c46ef3ff19fa3ec58356af794a149399cece09c93ab0ae97d48a2",
        ),
    ),
    KernelSuRelease(
        "resukisu", "ReSukiSU", "cctv18/ReSukiSU_CI", "ReSukiSU_37180105212",
        ReleaseFile("ReSukiSU_v4.2.0-rc3_35203-arm64-v8a-release.apk", "8c760adde1a256202e9b6e7c0523219f0b7af71c4f5306bd3b564875d8d70dad"),
        "733d9cc2cc0801042b59f63c1a277f00924fc856f8cfe45349ee881310d59814",
        mapOf(
            "android12-5.10" to "6203d588d391c0f67597a23f08e1159fc8182957bd41b40ba901478462605b59",
            "android13-5.10" to "63ee35d368a2130f88bdeec766fcfa42d0ecbe60d3cd63c91940e638b2aebada",
            "android13-5.15" to "8079886f390619705e24bf56ee33dd4ad59ed53d0cb515ae295775495a3847a8",
            "android14-5.15" to "dc797c98705c099fdc4d786f6caed8e870b13e9ee47c273e9f6b41bd513868ca",
            "android14-6.1" to "41542511f64b6de46d196b6a5758ae2e2a5a0fcfdaae46c9a2240cdfa4ce1f76",
            "android15-6.6" to "36d66044b170f9ebdc9fee62b0be1d17b9ba6e982ba56a291cbeaddf595484fb",
            "android16-6.12" to "18f5185e790e8a6c0b13b5ae99bf4cc2c06582cf868a654a8497c957f084c40b",
            "android17-6.18" to "03f2b635cf918a3575cfb8482f6d290913414db0d054a58f810468bf2c3e6958",
        ),
    ),
)

private const val managerProgressPrefix = "__WINFLASHER_MANAGER_PROGRESS__|"
private const val magiskTag = "v31.1"
private val officialMagisk = ReleaseFile("Magisk-$magiskTag.apk", "89cefac0a318afa39fb3880c45c87b036c05bc1ebf02a7a715b7f8d7c26ac6e7")
private val nextDaemon = ReleaseFile("ksud-aarch64-linux-android", "2771a2ae989b522b5d70f3288ad5a2f379488962d09c1fe11e13a745eba89362")
private val reSukiDaemon = ReleaseFile("libksud.so", "d8af226c736bc39a41e728ce1e032e128cc9479457c0832b0f8a62e440426e92")

private data class EmbeddedRange(val offset: Int, val length: Int)

// The ReSukiSU tag's loose init and lkm-all.zip target x86_64. These raw DEFLATE ranges
// are the arm64 APK's rust-embed payloads, measured against the exact libksud.so hash above.
private val reSukiModuleRanges = mapOf(
    "android12-5.10" to EmbeddedRange(0x526a0, 125590),
    "android13-5.10" to EmbeddedRange(0x2b30f9, 126670),
    "android13-5.15" to EmbeddedRange(0x71136, 138705),
    "android14-5.15" to EmbeddedRange(0x92f07, 171646),
    "android14-6.1" to EmbeddedRange(0xbcd85, 142696),
    "android15-6.6" to EmbeddedRange(0xdfaed, 122527),
    "android16-6.12" to EmbeddedRange(0xfd98c, 142915),
    "android17-6.18" to EmbeddedRange(0x1207cf, 133613),
)

fun rootManagerOptionsFor(rootMode: RootMode): List<RootManagerOption> = when (rootMode) {
    RootMode.MagiskPatch -> listOf(RootManagerOption("auto", "内置 Magisk $magiskTag")) +
        localMagiskApks().map { RootManagerOption(it, "本地 " + it.substringAfterLast('\\')) }
    RootMode.KernelSuLkm -> kernelSuReleases.map { RootManagerOption(it.id, "${it.title} ${it.version}") }
    RootMode.FolkPatch -> kernelPatchVariants.map { RootManagerOption(it.id, it.title) }
    RootMode.KeepOriginal -> emptyList()
}

private val magiskCache get() = resolveRuntimePath(".codex-cache\\RootManagers\\Magisk")
private val magiskBundle get() = resolveRuntimePath("META-INF\\tools\\magisk")

// Extra APKs the user dropped next to the exe. The pinned bundled APK is offered as "auto".
private fun localMagiskApks(): List<String> {
    val roots = listOf(resolveRuntimePath("."), resolveRuntimePath("META-INF"), magiskCache)
    val script = $$"""
        foreach ($root in @($${roots.joinToString(", ", transform = ::psLiteral)})) {
            if ([IO.Directory]::Exists($root)) {
                Get-ChildItem -LiteralPath $root -File -Filter '*.apk' | Where-Object { $_.Name -match 'magisk|kitsune|^alpha' } |
                    Sort-Object Name | ForEach-Object FullName
            }
        }
    """.trimIndent()
    val result = runRootSupportScript(script)
    return if (result.exitCode == 0) result.outputLines.distinctBy { it.lowercase() } else emptyList()
}

fun resolveMagiskApk(
    selectedOptionId: String?,
    appendLog: (String) -> Unit,
    onDownloadProgressUpdate: (ManagerDownloadProgress) -> Unit = {},
): String? {
    val option = selectedOptionId?.takeIf(String::isNotBlank) ?: "auto"
    // "github-*" ids came from older builds; they resolve to the same pinned release.
    val pinned = option == "auto" || option.startsWith("github-")
    if (!pinned) {
        val path = resolveRuntimePath(option)
        if (validMagiskApk(path)) return path.also { appendLog("使用本地 Magisk 管理器 $it") }
        appendLog("所选 Magisk APK 不可用或缺少 arm64 修补文件：$path")
        return null
    }
    val cache = "$magiskCache\\$magiskTag"
    val roots = listOf(magiskBundle, resolveRuntimePath("."), resolveRuntimePath("META-INF"), magiskCache, cache)
    val assets = ReleaseAssets(roots, cache, "https://github.com/topjohnwu/Magisk/releases/download/$magiskTag", appendLog, onDownloadProgressUpdate)
    val local = assets.local(officialMagisk)
    if (local == null) appendLog("未找到内置 Magisk $magiskTag，尝试从 GitHub 获取")
    return (local ?: assets.get(officialMagisk))?.takeIf(::validMagiskApk)?.also { appendLog("使用官方 Magisk $magiskTag：$it") }
}

private fun validMagiskApk(path: String): Boolean {
    if (!fileExistsUnicodeSafe(path)) return false
    return runRootSupportScript($$"""
        Add-Type -AssemblyName System.IO.Compression.FileSystem
        $apk = [IO.Compression.ZipFile]::OpenRead($${psLiteral(path)})
        try {
            $init = $apk.GetEntry('lib/arm64-v8a/libmagiskinit.so')
            $core = $apk.GetEntry('lib/arm64-v8a/libmagisk.so')
            if (!$core) { $core = $apk.GetEntry('lib/arm64-v8a/libmagisk64.so') }
            if (!$apk.GetEntry('AndroidManifest.xml') -or $init.Length -lt 4096 -or $core.Length -lt 4096) { exit 1 }
        } finally { $apk.Dispose() }
    """.trimIndent()).exitCode == 0
}

fun resolveKernelSuOfflineAssets(
    managerId: String?,
    kmi: String,
    appendLog: (String) -> Unit,
    onDownloadProgressUpdate: (ManagerDownloadProgress) -> Unit = {},
): ResolvedKernelSuAssets? {
    val id = managerId?.takeIf(String::isNotBlank) ?: "kernelsu-official"
    val release = kernelSuReleases.firstOrNull { it.id == id } ?: run {
        appendLog("未知 KernelSU 管理器：$id")
        return null
    }
    val moduleHash = release.moduleHashes[kmi] ?: run {
        appendLog("${release.title} ${release.tag} 未提供 $kmi 的 arm64 内核模块")
        return null
    }
    val bundle = resolveRuntimePath("META-INF\\tools\\kernelsu\\$id")
    val cacheRoot = resolveRuntimePath(".codex-cache\\RootManagers\\KernelSU-LKM\\$id")
    val cache = "$cacheRoot\\${release.tag}"
    val roots = listOf(resolveRuntimePath("."), bundle, "$bundle\\${release.tag}", cacheRoot, cache)
    val assets = ReleaseAssets(roots, cache, release.baseUrl, appendLog, onDownloadProgressUpdate)
    val init = ReleaseFile("ksuinit-aarch64", release.initSha256)
    val module = ReleaseFile(release.moduleName(kmi), moduleHash)
    val embeddedDaemon: String? by lazy {
        when (id) {
            "kernelsu-next" -> assets.get(nextDaemon)
            "resukisu" -> assets.local(reSukiDaemon) ?: assets.get(release.manager)?.let { apk ->
                assets.materialize(reSukiDaemon) { temp -> extractZipEntry(apk, "lib/arm64-v8a/libksud.so", temp) }
            }
            else -> null
        }
    }
    fun unpack(file: ReleaseFile, range: EmbeddedRange): String? {
        val daemon = embeddedDaemon ?: return null
        return assets.materialize(file) { temp -> inflateEmbedded(daemon, range, temp) }
    }
    val initPath = assets.local(init, listOf("ksuinit")) ?: when (id) {
        "kernelsu-next" -> unpack(init, EmbeddedRange(0x3c0097, 329046))
        "resukisu" -> unpack(init, EmbeddedRange(0x24a516, 333125))
        else -> assets.get(init)
    } ?: return null
    val aliases = listOf("${kmi}_kernelsu.ko", "aarch64_${kmi}_kernelsu.ko", "lkm-aarch64-${kmi}_kernelsu.ko", "kernelsu.ko")
    val koPath = assets.local(module, aliases) ?: when (id) {
        "resukisu" -> unpack(module, reSukiModuleRanges.getValue(kmi))
        else -> assets.get(module)
    } ?: return null
    if (!isArm64Elf(initPath, setOf(2, 3)) || !isArm64Elf(koPath, setOf(1))) {
        appendLog("${release.title} 的 init 或 $kmi 模块 ELF 架构、类型无效")
        return null
    }
    // The manager APK is optional. Never contact GitHub solely for it during an offline flash.
    val apk = assets.local(release.manager) ?: if (assets.downloaded) assets.get(release.manager) else null
    appendLog("已核对 ${release.title} ${release.tag} 的 arm64 init 和 $kmi 模块")
    if (apk != null) {
        appendLog("开机后可自行安装管理器：$apk")
    } else {
        appendLog("开机后可从该版本发布页获取管理器：${release.baseUrl}/${release.manager.name}")
    }
    return ResolvedKernelSuAssets(id, release.title, kmi, initPath, koPath, apk)
}

private class ReleaseAssets(
    private val roots: List<String>,
    private val cache: String,
    private val baseUrl: String,
    private val appendLog: (String) -> Unit,
    private val progress: (ManagerDownloadProgress) -> Unit,
) {
    var downloaded = false
        private set

    fun local(file: ReleaseFile, aliases: List<String> = emptyList()): String? {
        val names = (listOf(file.name) + aliases).distinct()
        for (root in roots) for (name in names) {
            val path = "$root\\$name"
            if (!fileExistsUnicodeSafe(path)) continue
            if (matchesRelease(path, file)) return path
            appendLog("已忽略与所选发行版或 KMI 不匹配的本地文件：$path")
        }
        return null
    }

    fun get(file: ReleaseFile): String? = local(file) ?: materialize(file) { temp ->
        appendLog("从 GitHub 获取 ${file.name}")
        val ok = downloadRootAsset("$baseUrl/${file.name}", file.name, temp, appendLog, progress)
        if (ok) downloaded = true
        ok
    }

    fun materialize(file: ReleaseFile, produce: (String) -> Boolean): String? {
        if (!ensureDirectoryUnicodeSafe(cache)) {
            appendLog("无法写入 ROOT 资源缓存目录：$cache")
            return null
        }
        val target = "$cache\\${file.name}"
        val temp = "$target.${Random.nextLong().toULong()}.part"
        try {
            if (!produce(temp) || !matchesRelease(temp, file)) {
                appendLog("获取或校验 ${file.name} 失败，可将同版本发布文件放入 $cache")
                return null
            }
            if (MoveFileExW(temp, target, MOVEFILE_REPLACE_EXISTING.toUInt()) == 0 && !matchesRelease(target, file)) {
                appendLog("无法保存 ${file.name} 到 $cache")
                return null
            }
            return target
        } finally {
            DeleteFileW(temp)
        }
    }
}

internal fun verifiedMagiskboot(): String {
    val files = listOf(
        ReleaseFile("magiskboot.exe", "9284ab86f910ae33821de23991cab244b89557ffa8adabdc4c42a3e5842ea312"),
        ReleaseFile("cygwin1.dll", "b62ee04c0d293df8335853e01e7ab8baaaf035ab3fa58236888537666ac22d7e"),
    )
    for (file in files) {
        require(matchesRelease(resolveRuntimeMetaInfPath(file.name), file)) { "内置 ${file.name} 缺失或 SHA-256 不符" }
    }
    return resolveRuntimeMetaInfPath("magiskboot.exe")
}

private fun matchesRelease(path: String, file: ReleaseFile): Boolean {
    // Bound memory for user-provided candidates before reading them. All pinned assets are under 64 MiB.
    if ((fileSize64(path) ?: return false) !in 1L..64L * 1024 * 1024) return false
    val bytes = readAllBytesUnicodeSafe(path)
    if (bytes.isEmpty()) return false
    return memScoped {
        val digest = ByteArray(32)
        val size = alloc<UIntVar>().apply { value = 32u }
        val ok = bytes.usePinned { input -> digest.usePinned { output ->
            CryptHashCertificate2("SHA256", 0u, null, input.addressOf(0).reinterpret(), bytes.size.toUInt(),
                output.addressOf(0).reinterpret(), size.ptr) != 0
        } }
        ok && size.value == 32u && digest.toHexString() == file.sha256
    }
}

private fun isArm64Elf(path: String, types: Set<Int>): Boolean {
    val bytes = readAllBytesUnicodeSafe(path)
    return bytes.size >= 4096 && bytes[0] == 0x7f.toByte() && bytes[1] == 'E'.code.toByte() &&
        bytes[2] == 'L'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
        bytes[4].toInt() == 2 && bytes[5].toInt() == 1 && bytes[6].toInt() == 1 &&
        bytes[16].toInt() in types && bytes[17].toInt() == 0 &&
        (bytes[18].toInt() and 255) == 183 && bytes[19].toInt() == 0
}

// KernelSU-Next and ReSukiSU compile rust-embed resources into the same-version daemon.
// Both the container and expanded file are checked against their recorded release hashes.
private fun inflateEmbedded(daemon: String, range: EmbeddedRange, target: String): Boolean = runRootSupportScript($$"""
    $bytes = [IO.File]::ReadAllBytes($${psLiteral(daemon)})
    $inputStream = [IO.MemoryStream]::new($bytes, $${range.offset}, $${range.length}, $false)
    $inflate = [IO.Compression.DeflateStream]::new($inputStream, [IO.Compression.CompressionMode]::Decompress)
    try {
        $output = [IO.File]::OpenWrite($${psLiteral(target)})
        try { $inflate.CopyTo($output) } finally { $output.Dispose() }
    } finally { $inflate.Dispose(); $inputStream.Dispose() }
""".trimIndent()).exitCode == 0

private fun extractZipEntry(archive: String, entry: String, target: String): Boolean = runRootSupportScript($$"""
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $zip = [IO.Compression.ZipFile]::OpenRead($${psLiteral(archive)})
    try {
        $item = $zip.GetEntry($${psLiteral(entry)})
        if (!$item) { exit 1 }
        [IO.Compression.ZipFileExtensions]::ExtractToFile($item, $${psLiteral(target)})
    } finally { $zip.Dispose() }
""".trimIndent()).exitCode == 0

private fun downloadRootAsset(
    url: String,
    name: String,
    target: String,
    log: (String) -> Unit,
    progress: (ManagerDownloadProgress) -> Unit,
): Boolean {
    val script = $$"""
        [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
        $request = [Net.HttpWebRequest]::Create($${psLiteral(url)})
        $request.UserAgent = 'Hanfy-ROM-Flasher'
        $request.Timeout = 30000
        $request.ReadWriteTimeout = 30000
        $response = $request.GetResponse()
        try {
            $total = $response.ContentLength
            $stream = $response.GetResponseStream()
            $output = [IO.File]::Open($${psLiteral(target)}, [IO.FileMode]::CreateNew)
            try {
                $buffer = New-Object byte[] 131072
                $downloaded = [int64]0
                $clock = [Diagnostics.Stopwatch]::StartNew()
                [Console]::WriteLine("$${managerProgressPrefix}0|$total")
                while (($count = $stream.Read($buffer, 0, $buffer.Length)) -gt 0) {
                    $downloaded += $count
                    if ($downloaded -gt 64MB) { throw '发布文件超过预期大小' }
                    $output.Write($buffer, 0, $count)
                    if ($clock.ElapsedMilliseconds -ge 250) {
                        [Console]::WriteLine("$${managerProgressPrefix}$downloaded|$total")
                        $clock.Restart()
                    }
                }
                [Console]::WriteLine("$${managerProgressPrefix}$downloaded|$total")
            } finally { $output.Dispose(); $stream.Dispose() }
        } finally { $response.Close() }
    """.trimIndent()
    return try {
        runRootSupportScript(script) { line ->
            if (line.startsWith(managerProgressPrefix)) {
                val counts = line.removePrefix(managerProgressPrefix).split('|')
                progress(ManagerDownloadProgress(true, "下载 ROOT 资源", name,
                    counts.getOrNull(0)?.toLongOrNull() ?: 0L, counts.getOrNull(1)?.toLongOrNull() ?: -1L))
            } else if (line.isNotBlank()) log(line)
        }.exitCode == 0
    } finally { progress(ManagerDownloadProgress()) }
}

// FolkPatch and APatch each pair their manager with their own kpimg build. Both are
// KernelPatch 0.13.9 cores and are patched with the same bundled Windows kptools.
internal data class KernelPatchVariant(
    val id: String,
    val title: String,
    val managerUrl: String,
    val kpimg: String,
)

internal val kernelPatchVariants = listOf(
    KernelPatchVariant(
        "folkpatch", "FolkPatch 115465（KernelPatch 0.13.9）",
        "https://github.com/LyraVoid/FolkPatch/releases/download/115465/FolkPatch_115465_c458d7e1_on_main-release.apk",
        "7ff9508143c3c5b3a1ff6c0ae78bf142228c19c4fe09cf61df4bd2060c4d327b",
    ),
    KernelPatchVariant(
        "apatch", "APatch 11289（KernelPatch 0.13.9）",
        "https://github.com/bmax121/APatch/releases/download/11289/APatch_11289_e5b8618_HEAD-release-signed.apk",
        "efbe3bec7c6d552a1dbce45982ecd966c2866a1fe517dabeab05cd1caf70bef4",
    ),
)

private val kernelPatchTools = mapOf(
    "kptools.exe" to "b4ff25dd4d6bca1217e93f0fd93cae6aed8b41ab16002d03812f1ff5339d3a92",
    "msys-2.0.dll" to "d5983eccf5ac3340bc35774f68e576ea1735eb01e7a7578d9bfb30e8b065a5e2",
    "msys-z.dll" to "8b74060f4f22944933e0ef41023109d95e594d7678a4bd666da7e78bcc6a6a82",
)

internal data class ResolvedKernelPatchAssets(
    val title: String,
    val kptoolsPath: String,
    val kpimgPath: String,
    val managerUrl: String,
)

internal fun resolveKernelPatchAssets(variantId: String?, appendLog: (String) -> Unit): ResolvedKernelPatchAssets? {
    val variant = kernelPatchVariants.firstOrNull { it.id == variantId } ?: kernelPatchVariants.first()
    val dir = resolveRuntimePath("META-INF\\tools\\kernelpatch")
    for ((name, sha) in kernelPatchTools) {
        if (!matchesRelease("$dir\\$name", ReleaseFile(name, sha))) {
            appendLog("内置 kptools 组件缺失或校验失败：$dir\\$name")
            return null
        }
    }
    val kpimg = "$dir\\${variant.id}\\kpimg"
    if (!matchesRelease(kpimg, ReleaseFile("kpimg", variant.kpimg))) {
        appendLog("${variant.title} 的内置 kpimg 缺失或校验失败：$kpimg")
        return null
    }
    return ResolvedKernelPatchAssets(variant.title, "$dir\\kptools.exe", kpimg, variant.managerUrl)
}

private fun psLiteral(value: String) = "'${value.replace("'", "''")}'"

private fun runRootSupportScript(script: String, onLine: ((String) -> Unit)? = null): StreamCommandResult {
    CreateDirectoryW(resolveTempPath("."), null)
    val path = resolveTempPath("__winflasher_root_${Random.nextLong().toULong()}.ps1")
    val preamble = "[Console]::OutputEncoding = [Text.UTF8Encoding]::new(\$false)\n\$ErrorActionPreference = 'Stop'\n"
    if (!writeUtf8BomFileUnicodeSafe(path, preamble + script)) return StreamCommandResult(-1, emptyList())
    return try {
        runStreamingShellCommand("powershell -NoProfile -NonInteractive -ExecutionPolicy Bypass -File \"$path\"", onLine = onLine)
    } finally { DeleteFileW(path) }
}
