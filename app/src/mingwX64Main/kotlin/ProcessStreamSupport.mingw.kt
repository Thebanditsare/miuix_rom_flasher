import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.value
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.wcstr
import kotlin.random.Random
import kotlinx.cinterop.sizeOf
import platform.windows.*

data class StreamCommandResult(
    val exitCode: Int,
    val outputLines: List<String>,
)

@OptIn(ExperimentalForeignApi::class)
fun runStreamingShellCommand(
    command: String,
    workingDirectory: String? = null,
    onLine: ((String) -> Unit)? = null,
): StreamCommandResult {
    val outputPath = resolveTempPath(".\\__winflasher_stream_${Random.nextInt(100000, 999999)}.log")
    if (!ensureDirectoryUnicodeSafe(outputPath.substringBeforeLast('\\'))) {
        return StreamCommandResult(-1, listOf("无法创建命令输出目录 $outputPath"))
    }
    val started = startHiddenCommand(
        command = command,
        outputPath = outputPath,
        workingDirectory = workingDirectory,
    ) ?: return StreamCommandResult(
        exitCode = -1,
        outputLines = listOf("无法启动命令: $command"),
    )

    val emittedLines = mutableListOf<String>()
    var lastVisibleSnapshot = emptyList<String>()
    try {
        while (true) {
            val visibleSnapshot = readUtf8Lines(outputPath)
            emitSnapshotDiff(lastVisibleSnapshot, visibleSnapshot, emittedLines, onLine)
            lastVisibleSnapshot = visibleSnapshot

            if (WaitForSingleObject(started.processHandle, 0u) != WAIT_TIMEOUT.toUInt()) {
                val finalSnapshot = readUtf8Lines(outputPath)
                emitSnapshotDiff(lastVisibleSnapshot, finalSnapshot, emittedLines, onLine)
                val exitCode = memScoped {
                    val code = alloc<UIntVar>()
                    if (GetExitCodeProcess(started.processHandle, code.ptr) != 0) code.value.toInt() else -1
                }
                return StreamCommandResult(exitCode = exitCode, outputLines = emittedLines)
            }

            Sleep(80u)
        }
    } finally {
        CloseHandle(started.threadHandle)
        CloseHandle(started.processHandle)
        DeleteFileW(outputPath)
    }
}

private fun emitSnapshotDiff(
    previous: List<String>,
    current: List<String>,
    emittedLines: MutableList<String>,
    onLine: ((String) -> Unit)?,
) {
    val sharedPrefixLength = previous.zip(current).takeWhile { (old, new) -> old == new }.count()
    current.drop(sharedPrefixLength).forEach { line ->
        if (line.isBlank()) return@forEach
        emittedLines += line
        onLine?.invoke(line)
    }
}

@OptIn(ExperimentalForeignApi::class)
private data class StartedProcess(
    val processHandle: COpaquePointer?,
    val threadHandle: COpaquePointer?,
)

@OptIn(ExperimentalForeignApi::class)
private fun startHiddenCommand(
    command: String,
    outputPath: String,
    workingDirectory: String?,
): StartedProcess? = memScoped {
    val startupInfo = alloc<STARTUPINFOW>().apply {
        cb = kotlinx.cinterop.sizeOf<STARTUPINFOW>().convert()
        dwFlags = STARTF_USESHOWWINDOW.convert()
        wShowWindow = SW_HIDE.toUShort()
    }
    val processInfo = alloc<platform.windows.PROCESS_INFORMATION>()

    val fullCommand = buildHiddenCommandLine(command, outputPath)
    val created = CreateProcessW(
        null,
        fullCommand.wcstr.ptr,
        null,
        null,
        FALSE,
        CREATE_NO_WINDOW.toUInt(),
        null,
        workingDirectory?.replace('/', '\\'),
        startupInfo.ptr,
        processInfo.ptr,
    )
    if (created == 0) return@memScoped null

    StartedProcess(
        processHandle = processInfo.hProcess,
        threadHandle = processInfo.hThread,
    )
}

private fun buildHiddenCommandLine(command: String, outputPath: String): String {
    val normalizedOutputPath = outputPath.replace('/', '\\')
    val sanitizedCommand = command
        .trim()
        .removeSuffix("2>&1")
        .trim()
    return "cmd.exe /d /c chcp 65001>nul & $sanitizedCommand > \"${normalizedOutputPath}\" 2>&1"
}

@OptIn(ExperimentalForeignApi::class)
private fun readUtf8Lines(path: String): List<String> {
    val bytes = readAllBytesUnicodeSafe(path)
    if (bytes.isEmpty()) return emptyList()
    return bytes.decodeCommandText()
        .replace("\r\n", "\n")
        .replace('\r', '\n')
        .split('\n')
        .dropLastWhile { it.isEmpty() }
}

@OptIn(ExperimentalForeignApi::class)
private fun ByteArray.decodeAsUtf8(): String {
    val terminated = ByteArray(size + 1)
    copyInto(terminated)
    return terminated.usePinned { pinned ->
        pinned.addressOf(0).reinterpret<ByteVar>().toKString()
    }
}

private fun ByteArray.decodeCommandText(): String {
    if (size >= 3 &&
        this[0] == 0xEF.toByte() &&
        this[1] == 0xBB.toByte() &&
        this[2] == 0xBF.toByte()
    ) {
        return copyOfRange(3, size).decodeAsUtf8()
    }
    return decodeAsUtf8()
}

// Quote one argv element for the Windows CRT, including trailing backslashes before the closing quote.
private fun quoteWindowsArg(arg: String): String = buildString {
    append('"')
    var slashes = 0
    for (ch in arg) {
        if (ch == '\\') {
            slashes++
        } else {
            repeat(if (ch == '"') slashes * 2 + 1 else slashes) { append('\\') }
            append(ch)
            slashes = 0
        }
    }
    repeat(slashes * 2) { append('\\') }
    append('"')
}

// Keep stdout/stderr in a pipe even on failure. Patch-mode output is drained and discarded.
@OptIn(ExperimentalForeignApi::class)
internal fun runPrivateProcess(executable: String, args: List<String>, dir: String, capture: Boolean): StreamCommandResult = memScoped {
    val failed = StreamCommandResult(-1, emptyList())
    val security = alloc<SECURITY_ATTRIBUTES>().apply {
        nLength = sizeOf<SECURITY_ATTRIBUTES>().convert()
        lpSecurityDescriptor = null
        bInheritHandle = TRUE
    }
    val reader = alloc<HANDLEVar>()
    val writer = alloc<HANDLEVar>()
    if (CreatePipe(reader.ptr, writer.ptr, security.ptr, 0u) == 0) return@memScoped failed
    try {
        if (SetHandleInformation(reader.value, HANDLE_FLAG_INHERIT.toUInt(), 0u) == 0) return@memScoped failed
        val stdin = CreateFileW("NUL", GENERIC_READ, (FILE_SHARE_READ or FILE_SHARE_WRITE).toUInt(), security.ptr,
            OPEN_EXISTING.toUInt(), FILE_ATTRIBUTE_NORMAL.toUInt(), null)
        if (stdin == INVALID_HANDLE_VALUE) return@memScoped failed
        val process = alloc<PROCESS_INFORMATION>()
        val created = try {
            val startup = alloc<STARTUPINFOW>().apply {
                cb = sizeOf<STARTUPINFOW>().convert()
                dwFlags = STARTF_USESTDHANDLES.toUInt()
                hStdInput = stdin
                hStdOutput = writer.value
                hStdError = writer.value
            }
            val line = (listOf(executable) + args).joinToString(" ", transform = ::quoteWindowsArg)
            CreateProcessW(executable, line.wcstr.ptr, null, null, TRUE, CREATE_NO_WINDOW.toUInt(), null, dir, startup.ptr, process.ptr)
        } finally { CloseHandle(stdin) }
        if (created == 0) return@memScoped failed
        CloseHandle(process.hThread)
        CloseHandle(writer.value)
        writer.value = null
        try {
            val bytes = ByteArray(8192)
            val count = alloc<UIntVar>()
            val output = StringBuilder()
            // kptools inspection uses ASCII field names and values. Split lines after draining the pipe.
            var readOk = true
            bytes.usePinned { pinned ->
                while (true) {
                    if (ReadFile(reader.value, pinned.addressOf(0), bytes.size.toUInt(), count.ptr, null) == 0) {
                        readOk = GetLastError() == ERROR_BROKEN_PIPE.toUInt()
                        break
                    }
                    if (count.value == 0u) break
                    if (capture) output.append(bytes.decodeToString(0, count.value.toInt()))
                }
            }
            CloseHandle(reader.value)
            reader.value = null
            if (!readOk || WaitForSingleObject(process.hProcess, INFINITE) != WAIT_OBJECT_0 ||
                GetExitCodeProcess(process.hProcess, count.ptr) == 0) return@memScoped failed
            StreamCommandResult(count.value.toInt(), if (capture) output.lines() else emptyList())
        } finally { CloseHandle(process.hProcess) }
    } finally {
        reader.value?.let { CloseHandle(it) }
        writer.value?.let { CloseHandle(it) }
    }
}
