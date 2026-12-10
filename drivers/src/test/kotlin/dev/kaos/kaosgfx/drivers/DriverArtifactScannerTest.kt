package dev.nyawit.mbg.drivers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class DriverArtifactScannerTest {
    @Test
    fun scansEveryArchiveEntryAndParsesJsonAndElfHeaders() {
        val archive = File.createTempFile("driver-inventory", ".zip")
        try {
            ZipOutputStream(archive.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("meta.json"))
                zip.write("""{"name":"Universal Driver","libraryName":"libvulkan_test.so","targets":{"vendor":"Example"}}""".toByteArray())
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("arm64-v8a/libvulkan_test.so"))
                zip.write(minimalArm64Elf())
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("README.txt"))
                zip.write("complete package".toByteArray())
                zip.closeEntry()
            }

            val inventory = DriverArtifactScanner.scan(archive)
            assertEquals(3, inventory.archiveEntries)
            assertEquals(setOf("meta.json", "arm64-v8a/libvulkan_test.so", "README.txt"), inventory.files.toSet())
            assertEquals(1, inventory.fileTypes["txt"])
            assertEquals(listOf("meta.json"), inventory.jsonFiles)
            assertEquals(listOf("arm64-v8a/libvulkan_test.so"), inventory.nativeLibraries)
            assertEquals(listOf("arm64-v8a"), inventory.detectedAbis)
            assertEquals("libvulkan_test.so", inventory.metadataFields["meta.json:libraryName"])
            assertTrue(inventory.metadataFields.containsKey("meta.json:targets.vendor"))
        } finally {
            archive.delete()
        }
    }

    @Test
    fun indexesBundledNativeAndBuildSourceFiles() {
        val archive = File.createTempFile("driver-source-inventory", ".zip")
        try {
            ZipOutputStream(archive.outputStream()).use { zip ->
                val sources = mapOf(
                    "src/driver.cpp" to "extern \"C\" void driver_entry() {}",
                    "include/driver_api.h" to "#pragma once",
                    "jni/CMakeLists.txt" to "add_library(driver SHARED driver.cpp)",
                    "assets/driver.json" to """{"driver":{"name":"Universal"}}"""
                )
                sources.forEach { (name, content) ->
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(content.toByteArray())
                    zip.closeEntry()
                }
            }
            val inventory = DriverArtifactScanner.scan(archive)
            assertEquals(4, inventory.archiveEntries)
            assertTrue(inventory.textFiles.contains("src/driver.cpp"))
            assertTrue(inventory.textFiles.contains("include/driver_api.h"))
            assertTrue(inventory.textFiles.contains("jni/CMakeLists.txt"))
            assertTrue(inventory.textContents["src/driver.cpp"]?.contains("driver_entry") == true)
            assertTrue(inventory.metadataFields.containsKey("assets/driver.json:driver.name"))
        } finally {
            archive.delete()
        }
    }

    @Test
    fun scansStandaloneSourceAndAndroidArchiveVariants() {
        val source = File.createTempFile("driver-source", ".cpp")
        val archive = File.createTempFile("driver-bundle", ".aar")
        try {
            source.writeText("int driver_probe() { return 1; }")
            val sourceInventory = DriverArtifactScanner.scan(source)
            assertEquals(listOf(source.name), sourceInventory.textFiles)
            assertTrue(sourceInventory.textContents[source.name]?.contains("driver_probe") == true)

            ZipOutputStream(archive.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("jni/arm64-v8a/libvulkan_vendor.so"))
                zip.write(minimalArm64Elf())
                zip.closeEntry()
            }
            val archiveInventory = DriverArtifactScanner.scan(archive)
            assertEquals(1, archiveInventory.archiveEntries)
            assertEquals(listOf("jni/arm64-v8a/libvulkan_vendor.so"), archiveInventory.nativeLibraries)
            assertEquals(listOf("arm64-v8a"), archiveInventory.detectedAbis)
        } finally {
            source.delete()
            archive.delete()
        }
    }

    private fun minimalArm64Elf(): ByteArray {
        val bytes = ByteArray(64)
        bytes[0] = 0x7f
        bytes[1] = 'E'.code.toByte()
        bytes[2] = 'L'.code.toByte()
        bytes[3] = 'F'.code.toByte()
        bytes[4] = 2
        bytes[5] = 1
        bytes[6] = 1
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putShort(18, 183.toShort())
        return bytes
    }
}
