@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.wcstr
import platform.posix.SEEK_END
import platform.posix._wfopen
import platform.posix.fclose
import platform.posix.fread
import platform.posix.fseek
import platform.posix.ftell
import platform.posix.fwrite
import platform.posix.rewind
import platform.windows.CreateDirectoryW
import platform.windows.FILE_ATTRIBUTE_DIRECTORY
import platform.windows.GetFileAttributesW
import platform.windows.INVALID_FILE_ATTRIBUTES

fun hasNonAsciiChars(value: String): Boolean = value.any { it.code > 0x7F }

fun detectExecutableDirectoryViaPowerShell(): String = resolveRuntimePath(".")

fun ensureDirectoryUnicodeSafe(path: String): Boolean {
    var current = path.replace('/', '\\')
    if (current.isEmpty()) return false
    val missing = mutableListOf<String>()
    while (true) {
        val attributes = GetFileAttributesW(current)
        if (attributes != INVALID_FILE_ATTRIBUTES) {
            if ((attributes and FILE_ATTRIBUTE_DIRECTORY.toUInt()) == 0u) return false
            break
        }
        current = current.trimEnd('\\')
        if (current.isEmpty() || current.endsWith(':')) return false
        // A missing UNC share or drive root cannot be created as a child directory.
        if (current.startsWith("\\\\") && current.indexOf('\\', 2) == current.lastIndexOf('\\')) return false
        val parent = windowsParentDirectory(current)
        if (parent == current) return false
        missing += current
        current = parent
    }
    for (dir in missing.asReversed()) {
        if (CreateDirectoryW(dir, null) != 0) continue
        val attributes = GetFileAttributesW(dir)
        if (attributes == INVALID_FILE_ATTRIBUTES || (attributes and FILE_ATTRIBUTE_DIRECTORY.toUInt()) == 0u) return false
    }
    return true
}

private fun windowsParentDirectory(path: String): String {
    val separator = path.lastIndexOf('\\')
    return when {
        separator == 0 -> "\\"
        separator == 2 && path[1] == ':' -> path.take(3)
        separator > 0 -> path.substring(0, separator)
        path.length >= 2 && path[1] == ':' -> path.take(2) + "."
        else -> "."
    }
}

fun fileExistsUnicodeSafe(path: String): Boolean {
    val attributes = GetFileAttributesW(path.replace('/', '\\'))
    return attributes != INVALID_FILE_ATTRIBUTES && (attributes and FILE_ATTRIBUTE_DIRECTORY.toUInt()) == 0u
}

fun readAllBytesUnicodeSafe(path: String): ByteArray {
    val file = _wfopen(path.replace('/', '\\').wcstr, "rb".wcstr) ?: return ByteArray(0)
    try {
        if (fseek(file, 0, SEEK_END) != 0) return ByteArray(0)
        val size = ftell(file)
        if (size <= 0L) return ByteArray(0)
        rewind(file)
        val bytes = ByteArray(size.toInt())
        val readSize = bytes.usePinned { fread(it.addressOf(0), 1.convert(), bytes.size.convert(), file).toInt() }
        return if (readSize == bytes.size) bytes else bytes.copyOf(readSize)
    } finally {
        fclose(file)
    }
}

fun writeBytesUnicodeSafe(path: String, bytes: ByteArray): Boolean {
    val normalized = path.replace('/', '\\')
    if (!ensureDirectoryUnicodeSafe(windowsParentDirectory(normalized))) return false
    val file = _wfopen(normalized.wcstr, "wb".wcstr) ?: return false
    val written = try {
        bytes.isEmpty() || bytes.usePinned { fwrite(it.addressOf(0), 1.convert(), bytes.size.convert(), file).toInt() == bytes.size }
    } finally {
        if (fclose(file) != 0) return false
    }
    return written
}

fun writeUtf8BomFileUnicodeSafe(path: String, content: String): Boolean =
    writeBytesUnicodeSafe(path, byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + content.encodeToByteArray())

fun readUtf8LinesUnicodeSafe(path: String): List<String> {
    val bytes = readAllBytesUnicodeSafe(path)
    if (bytes.isEmpty()) return emptyList()
    return bytes.decodeToString().removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n').split('\n')
}
