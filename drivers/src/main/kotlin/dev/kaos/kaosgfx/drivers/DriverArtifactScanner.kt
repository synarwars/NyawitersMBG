package dev.nyawit.mbg.drivers

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipFile

@Serializable
data class ElfArtifact(
    val path: String,
    val abi: String,
    val bitness: Int,
    val machine: Int,
    val soname: String? = null,
    val neededLibraries: List<String> = emptyList(),
    val isElf: Boolean = true
)

@Serializable
data class ArtifactInventory(
    val scannedFiles: Int = 0,
    val archiveEntries: Int = 0,
    val jsonFiles: List<String> = emptyList(),
    val nativeLibraries: List<String> = emptyList(),
    val elfObjects: List<ElfArtifact> = emptyList(),
    val metadataFields: Map<String, String> = emptyMap(),
    val warnings: List<String> = emptyList(),
    val files: List<String> = emptyList(),
    val fileTypes: Map<String, Int> = emptyMap(),
    val textFiles: List<String> = emptyList(),
    val textContents: Map<String, String> = emptyMap()
) {
    val detectedAbis: List<String> get() = elfObjects.map { it.abi }.filter { it != "unknown" }.distinct().sorted()
    val dependencies: List<String> get() = elfObjects.flatMap { it.neededLibraries }.distinct().sorted()
}

/**
 * Read-only inventory of driver packages. It never extracts or loads native libraries.
 * ZIP archives, directory trees, JSON metadata and ELF shared objects are inspected together.
 */
object DriverArtifactScanner {
    private const val MAX_NATIVE_BYTES = 64 * 1024 * 1024
    private const val MAX_JSON_BYTES = 1024 * 1024
    private const val MAX_TEXT_BYTES = 64 * 1024
    private val TEXT_EXTENSIONS = setOf(
        "txt", "md", "ini", "properties", "xml", "yaml", "yml", "toml", "cfg",
        "c", "cc", "cpp", "cxx", "h", "hh", "hpp", "hxx", "java", "kt", "kts",
        "gradle", "cmake", "mk", "make", "sh", "bash", "py", "rs", "go", "js",
        "ts", "json5", "xml", "aidl", "proto", "glsl", "vert", "frag", "comp"
    )
    private val ARCHIVE_EXTENSIONS = setOf("zip", "apk", "adpkg", "jar", "aar", "apks", "xapk", "obb")
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun scan(file: File): ArtifactInventory {
        if (!file.exists() || !file.canRead()) {
            return ArtifactInventory(warnings = listOf("File is missing or unreadable: ${file.name}"))
        }
        return when {
            file.isDirectory -> scanDirectory(file)
            file.extension.lowercase() in ARCHIVE_EXTENSIONS -> scanArchive(file)
            file.extension.equals("so", true) -> try {
                val elf = inspectElf(file.name, readBounded(file, MAX_NATIVE_BYTES))
                ArtifactInventory(
                    scannedFiles = 1,
                    nativeLibraries = listOf(file.name),
                    elfObjects = listOf(elf).filter { it.isElf },
                    warnings = if (elf.isElf) emptyList() else listOf("${file.name} is not a valid ELF shared object"),
                    files = listOf(file.name),
                    fileTypes = mapOf("so" to 1)
                )
            } catch (t: Throwable) {
                ArtifactInventory(scannedFiles = 1, warnings = listOf("Cannot inspect ${file.name}: ${t.message}"))
            }
            file.extension.equals("json", true) -> try {
                val fields = parseJsonFields(file.name, readBounded(file, MAX_JSON_BYTES))
                ArtifactInventory(scannedFiles = 1, jsonFiles = listOf(file.name), metadataFields = fields, files = listOf(file.name), fileTypes = mapOf("json" to 1))
            } catch (t: Throwable) {
                ArtifactInventory(scannedFiles = 1, jsonFiles = listOf(file.name), warnings = listOf("Cannot inspect ${file.name}: ${t.message}"))
            }
            file.extension.lowercase() in TEXT_EXTENSIONS -> try {
                val content = readBounded(file, MAX_TEXT_BYTES).toString(Charsets.UTF_8).take(8192)
                ArtifactInventory(
                    scannedFiles = 1,
                    files = listOf(file.name),
                    fileTypes = mapOf(file.extension.lowercase() to 1),
                    textFiles = listOf(file.name),
                    textContents = mapOf(file.name to content)
                )
            } catch (t: Throwable) {
                ArtifactInventory(scannedFiles = 1, warnings = listOf("Cannot inspect ${file.name}: ${t.message}"))
            }
            else -> ArtifactInventory(scannedFiles = 1, files = listOf(file.name), warnings = listOf("Unsupported artifact type: ${file.name}"))
        }
    }

    private fun scanDirectory(root: File): ArtifactInventory {
        val jsonFiles = mutableListOf<String>()
        val libraries = mutableListOf<String>()
        val elf = mutableListOf<ElfArtifact>()
        val fields = linkedMapOf<String, String>()
        val warnings = mutableListOf<String>()
        val allFiles = mutableListOf<String>()
        val fileTypes = linkedMapOf<String, Int>()
        val textFiles = mutableListOf<String>()
        val textContents = linkedMapOf<String, String>()
        var count = 0
        root.walkTopDown().filter { it.isFile }.forEach { f ->
            count++
            val relative = f.relativeTo(root).invariantSeparatorsPath
            allFiles += relative
            val ext = f.extension.lowercase().ifBlank { "<none>" }
            fileTypes[ext] = (fileTypes[ext] ?: 0) + 1
            when (ext) {
                in ARCHIVE_EXTENSIONS -> try {
                    val nested = scanArchive(f)
                    count += nested.scannedFiles
                    allFiles += nested.files.map { "$relative!/$it" }
                    jsonFiles += nested.jsonFiles.map { "$relative!/$it" }
                    libraries += nested.nativeLibraries.map { "$relative!/$it" }
                    elf += nested.elfObjects.map { it.copy(path = "$relative!/${it.path}") }
                    fields.putAll(nested.metadataFields.mapKeys { "$relative!/${it.key}" })
                    warnings += nested.warnings
                    textFiles += nested.textFiles.map { "$relative!/$it" }
                    textContents.putAll(nested.textContents.mapKeys { "$relative!/${it.key}" })
                    nested.fileTypes.forEach { (type, amount) -> fileTypes[type] = (fileTypes[type] ?: 0) + amount }
                } catch (t: Throwable) {
                    warnings += "Cannot inspect nested archive $relative: ${t.message}"
                }
                "json" -> try {
                    jsonFiles += relative
                    fields.putAll(parseJsonFields(relative, readBounded(f, MAX_JSON_BYTES)))
                } catch (t: Throwable) {
                    warnings += "Cannot inspect $relative: ${t.message}"
                }
                "so" -> try {
                    libraries += relative
                    val item = inspectElf(relative, readBounded(f, MAX_NATIVE_BYTES))
                    if (item.isElf) elf += item else warnings += "$relative is not a valid ELF file"
                } catch (t: Throwable) {
                    warnings += "Cannot inspect $relative: ${t.message}"
                }
                in TEXT_EXTENSIONS -> try {
                    textFiles += relative
                    textContents[relative] = readBounded(f, MAX_TEXT_BYTES).toString(Charsets.UTF_8).take(8192)
                } catch (t: Throwable) {
                    warnings += "Cannot inspect $relative: ${t.message}"
                }
            }
        }
        return ArtifactInventory(count, 0, jsonFiles, libraries, elf, fields, warnings, allFiles, fileTypes, textFiles, textContents)
    }

    private fun scanArchive(file: File): ArtifactInventory {
        val jsonFiles = mutableListOf<String>()
        val libraries = mutableListOf<String>()
        val elf = mutableListOf<ElfArtifact>()
        val fields = linkedMapOf<String, String>()
        val warnings = mutableListOf<String>()
        val allFiles = mutableListOf<String>()
        val fileTypes = linkedMapOf<String, Int>()
        val textFiles = mutableListOf<String>()
        val textContents = linkedMapOf<String, String>()
        var count = 0
        try {
            ZipFile(file).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (entry.isDirectory) continue
                    count++
                    val path = entry.name.replace('\\', '/')
                    allFiles += path
                    val ext = path.substringAfterLast('.', "").lowercase().ifBlank { "<none>" }
                    fileTypes[ext] = (fileTypes[ext] ?: 0) + 1
                    when {
                        path.endsWith(".json", true) && entry.size in 0..MAX_JSON_BYTES.toLong() -> {
                            jsonFiles += path
                            val bytes = zip.getInputStream(entry).use { readBounded(it, MAX_JSON_BYTES) }
                            fields.putAll(parseJsonFields(path, bytes))
                        }
                        path.endsWith(".json", true) -> warnings += "$path exceeds JSON inspection limit"
                        path.endsWith(".so", true) && entry.size in 0..MAX_NATIVE_BYTES.toLong() -> {
                            libraries += path
                            val bytes = zip.getInputStream(entry).use { readBounded(it, MAX_NATIVE_BYTES) }
                            val item = inspectElf(path, bytes)
                            if (item.isElf) elf += item else warnings += "$path is not a valid ELF file"
                        }
                        path.endsWith(".so", true) -> warnings += "$path exceeds native library inspection limit"
                        path.substringAfterLast('.', "").lowercase() in TEXT_EXTENSIONS && entry.size in 0..MAX_TEXT_BYTES.toLong() -> {
                            textFiles += path
                            textContents[path] = zip.getInputStream(entry).use { readBounded(it, MAX_TEXT_BYTES).toString(Charsets.UTF_8).take(8192) }
                        }
                        path.substringAfterLast('.', "").lowercase() in TEXT_EXTENSIONS -> warnings += "$path exceeds text inspection limit"
                    }
                }
            }
        } catch (t: Throwable) {
            warnings += "Archive scan failed: ${t.message ?: t.javaClass.simpleName}"
        }
        return ArtifactInventory(count, count, jsonFiles, libraries, elf, fields, warnings, allFiles, fileTypes, textFiles, textContents)
    }

    private fun readBounded(file: File, limit: Int): ByteArray =
        file.inputStream().use { readBounded(it, limit) }

    private fun readBounded(input: java.io.InputStream, limit: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            total += n
            require(total <= limit) { "Artifact exceeds inspection limit ($limit bytes)" }
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    private fun parseJsonFields(path: String, bytes: ByteArray): Map<String, String> {
        if (bytes.isEmpty()) return emptyMap()
        return try {
            val root = json.parseToJsonElement(bytes.toString(Charsets.UTF_8))
            val out = linkedMapOf<String, String>()
            fun visit(prefix: String, node: JsonElement) {
                when (node) {
                    is JsonObject -> node.forEach { (key, value) -> visit(if (prefix.isEmpty()) key else "$prefix.$key", value) }
                    is JsonArray -> node.forEachIndexed { index, value -> visit("$prefix[$index]", value) }
                    is JsonPrimitive -> out["$path:$prefix"] = node.content.take(512)
                    else -> Unit
                }
            }
            visit("", root)
            out
        } catch (t: Throwable) {
            mapOf("$path:<parse-error>" to (t.message ?: "Invalid JSON").take(256))
        }
    }

    private fun inspectElf(path: String, data: ByteArray): ElfArtifact {
        if (data.size < 52 || data[0] != 0x7f.toByte() || data[1] != 'E'.code.toByte() ||
            data[2] != 'L'.code.toByte() || data[3] != 'F'.code.toByte()
        ) return ElfArtifact(path, "unknown", 0, 0, isElf = false)
        return try {
            val clazz = data[4].toInt() and 0xff
            val endian = data[5].toInt() and 0xff
            if (clazz !in 1..2 || endian !in 1..2) return ElfArtifact(path, "unknown", 0, 0, isElf = false)
            val bits = if (clazz == 2) 64 else 32
            val order = if (endian == 1) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN
            val b = ByteBuffer.wrap(data).order(order)
            val machine = b.getShort(18).toInt() and 0xffff
            val abi = when (machine) {
                183 -> "arm64-v8a"
                40 -> "armeabi-v7a"
                62 -> "x86_64"
                3 -> "x86"
                243 -> if (bits == 64) "riscv64" else "riscv32"
                else -> "unknown"
            }
            val phoff = if (bits == 64) b.getLong(32) else b.getInt(28).toLong() and 0xffffffffL
            val phentsize = b.getShort(if (bits == 64) 54 else 42).toInt() and 0xffff
            val phnum = b.getShort(if (bits == 64) 56 else 44).toInt() and 0xffff
            data class Segment(val type: Int, val offset: Long, val vaddr: Long, val size: Long)
            val segments = mutableListOf<Segment>()
            for (i in 0 until phnum.coerceAtMost(4096)) {
                val p = phoff + i.toLong() * phentsize
                if (p < 0 || p + phentsize > data.size || phentsize < if (bits == 64) 56 else 32) continue
                val at = p.toInt()
                val type = b.getInt(at)
                val offset = if (bits == 64) b.getLong(at + 8) else b.getInt(at + 4).toLong() and 0xffffffffL
                val vaddr = if (bits == 64) b.getLong(at + 16) else b.getInt(at + 8).toLong() and 0xffffffffL
                val size = if (bits == 64) b.getLong(at + 32) else b.getInt(at + 16).toLong() and 0xffffffffL
                segments += Segment(type, offset, vaddr, size)
            }
            val dynamic = segments.firstOrNull { it.type == 2 }
            var soname: String? = null
            val neededOffsets = mutableListOf<Long>()
            var strtabAddr = -1L
            var strtabSize = 0L
            if (dynamic != null && dynamic.offset >= 0 && dynamic.size > 0 && dynamic.offset + dynamic.size <= data.size) {
                val entrySize = if (bits == 64) 16 else 8
                var pos = dynamic.offset.toInt()
                val end = (dynamic.offset + dynamic.size).toInt()
                while (pos + entrySize <= end) {
                    val tag = if (bits == 64) b.getLong(pos) else b.getInt(pos).toLong()
                    val value = if (bits == 64) b.getLong(pos + 8) else b.getInt(pos + 4).toLong() and 0xffffffffL
                    when (tag) {
                        0L -> break
                        1L -> neededOffsets += value
                        5L -> strtabAddr = value
                        10L -> strtabSize = value
                        14L -> neededOffsets += -value - 1 // temporary SONAME marker
                    }
                    pos += entrySize
                }
            }
            val strtabFile = segments.firstOrNull { it.type == 1 && strtabAddr >= it.vaddr && strtabAddr - it.vaddr < it.size }
                ?.let { it.offset + (strtabAddr - it.vaddr) } ?: -1L
            fun stringAt(offset: Long): String? {
                if (strtabFile < 0 || offset < 0 || offset >= strtabSize.coerceAtMost(data.size.toLong())) return null
                val start = strtabFile + offset
                if (start < 0 || start >= data.size) return null
                var end = start.toInt()
                while (end < data.size && data[end] != 0.toByte() && end - start < 4096) end++
                return String(data, start.toInt(), end - start.toInt(), Charsets.UTF_8).takeIf { it.isNotBlank() }
            }
            val needed = neededOffsets.filter { it >= 0 }.mapNotNull(::stringAt).distinct()
            soname = neededOffsets.firstOrNull { it < 0 }?.let { stringAt(-it - 1) }
            ElfArtifact(path, abi, bits, machine, soname, needed)
        } catch (_: Throwable) {
            ElfArtifact(path, "unknown", 0, 0, isElf = false)
        }
    }
}
