package dev.nyawit.mbg.privileged

import android.os.Process
import android.util.Log
import androidx.annotation.Keep
import java.io.File
import java.util.regex.Pattern
import kotlin.system.exitProcess

@Keep
class PrivilegedService : IPrivilegedService.Stub() {

    companion object {
        private const val TAG = "NyawitersMBG-Privileged"
        private val SESSION_PATTERN = Pattern.compile("\\[(\\d+)\\]")
    }

    init {
        Log.i(TAG, "PrivilegedService started with UID: ${Process.myUid()} (expected 2000 for shell)")
    }

    override fun installPackage(baseApkPath: String, splitApkPaths: List<String>?): Int {
        val resultStr = installPackageDetailed("", baseApkPath, splitApkPaths, false)
        return if (resultStr.isEmpty()) 0 else -1
    }

    override fun installPackageDetailed(
        packageName: String,
        baseApkPath: String,
        splitApkPaths: List<String>?,
        allowReinstallOnSignatureMismatch: Boolean
    ): String {
        val baseFile = File(baseApkPath)
        if (!baseFile.exists()) {
            val msg = "Base APK not found at $baseApkPath (readable: ${baseFile.canRead()})"
            Log.e(TAG, msg)
            return msg
        }

        val splits = splitApkPaths?.filter { File(it).exists() } ?: emptyList()

        // Stage APKs to /data/local/tmp/kaos_staging so system_server can read them without FUSE SELinux denial
        val stagingDir = File("/data/local/tmp/kaos_staging").apply { mkdirs() }
        val stagedBase = File(stagingDir, "base.apk")

        try {
            baseFile.copyTo(stagedBase, overwrite = true)
            executeCommand(listOf("chmod", "644", stagedBase.absolutePath))

            val stagedSplits: List<String> = splits.mapIndexed { index, splitPath ->
                val dest = File(stagingDir, "split_$index.apk")
                File(splitPath).copyTo(dest, overwrite = true)
                executeCommand(listOf("chmod", "644", dest.absolutePath))
                dest.absolutePath
            }

            val result = if (stagedSplits.isEmpty()) {
                installSingleApk(stagedBase)
            } else {
                installSplitApks(stagedBase, stagedSplits)
            }

            val isSigMismatch = result.combinedOutput.contains("INSTALL_FAILED_UPDATE_INCOMPATIBLE", ignoreCase = true) ||
                result.combinedOutput.contains("signatures do not match", ignoreCase = true)
            if (!result.isSuccess && isSigMismatch) {
                Log.e(TAG, "Signature mismatch for $packageName. Refusing destructive uninstall/reinstall; original app and its private data are preserved.")
            }

            return if (result.isSuccess) {
                ""
            } else {
                result.combinedOutput.ifEmpty { "Installation exited with code ${result.exitCode}" }
            }
        } finally {
            stagingDir.deleteRecursively()
        }
    }

    private data class InstallRunResult(val isSuccess: Boolean, val exitCode: Int, val combinedOutput: String)

    private fun installSingleApk(apk: File): InstallRunResult {
        Log.i(TAG, "Installing single APK: ${apk.absolutePath}")
        val cmd = listOf(
            "pm", "install",
            "-r", "-d", "-t",
            "--bypass-low-target-sdk-block",
            apk.absolutePath
        )
        val result = executeCommand(cmd)
        val combined = "${result.stdout}\n${result.stderr}".trim()
        Log.i(TAG, "pm install exit: ${result.exitCode}, combined: $combined")
        val isOk = result.exitCode == 0 && combined.contains("Success", ignoreCase = true)
        return InstallRunResult(isOk, result.exitCode, combined)
    }

    private fun installSplitApks(baseApk: File, splitApkPaths: List<String>): InstallRunResult {
        Log.i(TAG, "Installing multi-split APK: base=${baseApk.absolutePath}, ${splitApkPaths.size} splits")

        val createCmd = listOf(
            "pm", "install-create",
            "-r", "-d", "-t",
            "--bypass-low-target-sdk-block"
        )
        val createRes = executeCommand(createCmd)
        if (createRes.exitCode != 0) {
            val err = "pm install-create failed: ${createRes.stderr} ${createRes.stdout}"
            Log.e(TAG, err)
            return InstallRunResult(false, createRes.exitCode, err)
        }

        val matcher = SESSION_PATTERN.matcher(createRes.stdout)
        if (!matcher.find()) {
            val err = "Failed to parse session ID from: ${createRes.stdout}"
            Log.e(TAG, err)
            return InstallRunResult(false, -3, err)
        }
        val sessionId = matcher.group(1) ?: return InstallRunResult(false, -3, "Null session ID")

        try {
            val writeBaseCmd = listOf(
                "pm", "install-write",
                "-S", baseApk.length().toString(),
                sessionId,
                "base.apk",
                baseApk.absolutePath
            )
            val writeBaseRes = executeCommand(writeBaseCmd)
            if (writeBaseRes.exitCode != 0) {
                val err = "pm install-write base failed: ${writeBaseRes.stderr} ${writeBaseRes.stdout}"
                Log.e(TAG, err)
                abandonSession(sessionId)
                return InstallRunResult(false, writeBaseRes.exitCode, err)
            }

            for ((index, splitPath) in splitApkPaths.withIndex()) {
                val splitFile = File(splitPath)
                val splitName = "split_$index.apk"
                val writeSplitCmd = listOf(
                    "pm", "install-write",
                    "-S", splitFile.length().toString(),
                    sessionId,
                    splitName,
                    splitFile.absolutePath
                )
                val writeSplitRes = executeCommand(writeSplitCmd)
                if (writeSplitRes.exitCode != 0) {
                    val err = "pm install-write split $splitName failed: ${writeSplitRes.stderr} ${writeSplitRes.stdout}"
                    Log.e(TAG, err)
                    abandonSession(sessionId)
                    return InstallRunResult(false, writeSplitRes.exitCode, err)
                }
            }

            val commitCmd = listOf("pm", "install-commit", sessionId)
            val commitRes = executeCommand(commitCmd)
            val combined = "${commitRes.stdout}\n${commitRes.stderr}".trim()
            Log.i(TAG, "pm install-commit exit: ${commitRes.exitCode}, combined: $combined")

            val isOk = commitRes.exitCode == 0 && combined.contains("Success", ignoreCase = true)
            return InstallRunResult(isOk, commitRes.exitCode, combined)
        } catch (e: Exception) {
            Log.e(TAG, "Exception during multi-split install", e)
            abandonSession(sessionId)
            return InstallRunResult(false, -5, e.message ?: "Exception in split install")
        }
    }

    private fun abandonSession(sessionId: String) {
        try {
            executeCommand(listOf("pm", "install-abandon", sessionId))
        } catch (ignored: Exception) {}
    }

    override fun forceStop(packageName: String) {
        Log.i(TAG, "forceStop: $packageName")
        executeCommand(listOf("am", "force-stop", packageName))
    }

    override fun stageDriverBundle(packageName: String, driverZipPath: String?, configJson: String): Boolean {
        return try {
            // Primary staging location: /data/local/tmp/nyawitersmbg/<packageName>
            // World-readable by any app process without requiring storage permissions
            require(packageName.matches(Regex("[A-Za-z0-9_.]+"))) {
                "Invalid target package identifier."
            }
            require(configJson.toByteArray(Charsets.UTF_8).size <= 1024 * 1024) {
                "Driver configuration exceeds the 1 MiB staging limit."
            }
            val stagingRoot = File("/data/local/tmp/nyawitersmbg")
            val stagingDir = File(stagingRoot, packageName)
            if (!stagingRoot.exists() && !stagingRoot.mkdirs()) {
                throw IllegalStateException("Could not create driver staging root.")
            }
            if (!stagingDir.exists() && !stagingDir.mkdirs()) {
                throw IllegalStateException("Could not create package driver staging directory.")
            }

            val configFile = File(stagingDir, "nyawitersmbg_driver_config.json")
            configFile.writeText(configJson)

            if (!driverZipPath.isNullOrEmpty()) {
                val srcZip = File(driverZipPath)
                if (srcZip.exists()) {
                    val destZip = File(stagingDir, "driver.zip")
                    srcZip.copyTo(destZip, overwrite = true)
                    Log.i(TAG, "Copied driver zip from $driverZipPath to ${destZip.absolutePath} (${destZip.length()} bytes)")
                } else {
                    Log.w(TAG, "Driver zip file does not exist or unreadable by UID 2000: $driverZipPath")
                }
            } else {
                Log.i(TAG, "No driver zip path provided for $packageName; using config-only routing.")
            }

            // Target processes only need read/execute access to staged artifacts.
            // Avoid world-writable directories and files.
            executeCommand(listOf("chmod", "755", stagingRoot.absolutePath))
            executeCommand(listOf("chmod", "755", stagingDir.absolutePath))
            executeCommand(listOf("chmod", "644", configFile.absolutePath))
            File(stagingDir, "driver.zip").takeIf { it.exists() }?.let {
                executeCommand(listOf("chmod", "644", it.absolutePath))
            }

            // Fallback staging location: /sdcard/Android/data/<packageName>/files/nyawitersmbg
            try {
                val fallbackDir = File("/sdcard/Android/data/$packageName/files/nyawitersmbg")
                if (!fallbackDir.exists()) {
                    fallbackDir.mkdirs()
                }
                File(fallbackDir, "nyawitersmbg_driver_config.json").writeText(configJson)
                if (!driverZipPath.isNullOrEmpty() && File(driverZipPath).exists()) {
                    File(driverZipPath).copyTo(File(fallbackDir, "driver.zip"), overwrite = true)
                }
                // App-specific external-storage fallback is governed by Android scoped-storage permissions.
            } catch (ignored: Exception) {}

            Log.i(TAG, "Successfully staged driver bundle for $packageName at ${stagingDir.absolutePath}")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to stage driver bundle for $packageName", e)
            false
        }
    }

    override fun getDriverConfig(packageName: String): String {
        return try {
            val primaryFile = File("/data/local/tmp/nyawitersmbg/$packageName/nyawitersmbg_driver_config.json")
            if (primaryFile.exists() && primaryFile.canRead()) {
                return primaryFile.readText()
            }
            val fallbackFile = File("/sdcard/Android/data/$packageName/files/nyawitersmbg/nyawitersmbg_driver_config.json")
            if (fallbackFile.exists() && fallbackFile.canRead()) {
                fallbackFile.readText()
            } else ""
        } catch (e: Exception) {
            Log.w(TAG, "Failed reading driver config for $packageName via privileged service: ${e.message}")
            ""
        }
    }

    override fun getPipelineLogs(packageName: String, maxLines: Int): String {
        return try {
            // Do NOT use -t with -s: on Android, -t takes the last N lines of the ENTIRE system buffer BEFORE filtering!
            val cmd = listOf(
                "logcat", "-d",
                "-s", "NyawitersMBG-Bootstrap", "NyawitersMBG-Bridge", "NyawitersMBG-PLTHook", "Turnip", "freedreno", "vulkan", "Adreno", "MESA", "TU", "GraphicsEnvironment"
            )
            val res = executeCommand(cmd)
            val allLines = res.stdout.lines().filter { it.isNotBlank() }
            val takeCount = if (maxLines in 10..500) maxLines else 150
            if (allLines.isEmpty()) {
                val pid = getPackageProcessId(packageName)
                if (pid > 0) {
                    val pidRes = executeCommand(listOf("logcat", "-d", "--pid", pid.toString()))
                    pidRes.stdout.lines().takeLast(takeCount).joinToString("\n")
                } else {
                    "No pipeline logs found in logcat buffer."
                }
            } else {
                allLines.takeLast(takeCount).joinToString("\n")
            }
        } catch (e: Exception) {
            "Error retrieving logcat: ${e.message}"
        }
    }

    override fun getPackageProcessId(packageName: String): Int {
        return try {
            val res = executeCommand(listOf("pidof", packageName))
            val pidStr = res.stdout.trim().split("\\s+".toRegex()).firstOrNull()
            pidStr?.toIntOrNull() ?: -1
        } catch (e: Exception) {
            -1
        }
    }

    override fun hasShellRootAccess(): Boolean {
        if (Process.myUid() == 0) return true
        return try {
            val res = executeCommand(listOf("su", "-c", "id"))
            res.exitCode == 0 && res.stdout.contains("uid=0")
        } catch (e: Exception) {
            false
        }
    }

    override fun execRootScript(script: String): String {
        return try {
            val cmd = if (Process.myUid() == 0) {
                listOf("/system/bin/sh", "-c", script)
            } else {
                listOf("su", "-c", script)
            }
            val res = executeCommand(cmd)
            "${res.exitCode}\n${res.stdout}\n${res.stderr}".trimEnd()
        } catch (e: Exception) {
            "-1\n${e.message ?: "Exception"}"
        }
    }

    override fun destroy() {
        Log.i(TAG, "PrivilegedService destroy requested, exiting process...")
        exitProcess(0)
    }

    private data class CommandResult(val exitCode: Int, val stdout: String, val stderr: String)

    private fun executeCommand(cmd: List<String>): CommandResult {
        return try {
            val proc = ProcessBuilder(cmd).redirectErrorStream(false).start()
            val stdout = proc.inputStream.bufferedReader().use { it.readText() }
            val stderr = proc.errorStream.bufferedReader().use { it.readText() }
            val exitCode = proc.waitFor()
            CommandResult(exitCode, stdout, stderr)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to execute cmd: ${cmd.joinToString(" ")}", e)
            CommandResult(-1, "", e.message ?: "Exception")
        }
    }
}
