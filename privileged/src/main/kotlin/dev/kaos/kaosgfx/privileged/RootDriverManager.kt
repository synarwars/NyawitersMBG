package dev.nyawit.mbg.privileged

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.zip.ZipFile

data class RootStatus(
    val isRootAvailable: Boolean,
    val providerName: String = "",
    val activeCarrierPkg: String = "",
    val stockDriverProp: String = "",
    val viaShellBridge: Boolean = false
)

data class CarrierInfo(
    val packageName: String,
    val codePath: String,
    val libArm64Dir: String,
    val requiresOverlayMount: Boolean
)

class RootDriverManager(
    private val context: Context,
    private val shizukuServiceProvider: suspend () -> IPrivilegedService? = { null }
) {
    companion object {
        private const val TAG = "NyawitersMBG-Root"
        private const val KAOS_ROOT_DIR = "/data/adb/nyawitersmbg"
        private const val STOCK_PROP_FILE = "$KAOS_ROOT_DIR/stock_driver_prop"

        private val CANDIDATE_CARRIERS = listOf(
            "com.google.android.apps.wellbeing",
            "com.google.android.tts",
            "com.google.android.gms",
            "com.google.android.ext.services"
        )
    }

    data class ShellResult(val exitCode: Int, val stdout: String, val stderr: String) {
        val isSuccess: Boolean get() = exitCode == 0
        val combined: String get() = "$stdout\n$stderr".trim()
    }

    suspend fun execRoot(script: String): ShellResult = withContext(Dispatchers.IO) {
        // 1. Try direct `su -c` from our app process
        val direct = runDirectSu(script)
        if (direct.isSuccess) {
            return@withContext direct
        }

        // 2. Fallback: if user granted root to `com.android.shell` (UID 2000) and Shizuku service is active
        try {
            val svc = shizukuServiceProvider()
            if (svc != null && svc.hasShellRootAccess()) {
                val raw = svc.execRootScript(script)
                val firstNewline = raw.indexOf('\n')
                if (firstNewline > 0) {
                    val code = raw.substring(0, firstNewline).trim().toIntOrNull() ?: -1
                    val out = raw.substring(firstNewline + 1)
                    return@withContext ShellResult(code, out, "")
                } else {
                    val code = raw.trim().toIntOrNull() ?: -1
                    return@withContext ShellResult(code, "", "")
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Shell bridge root fallback failed: ${e.message}")
        }

        direct
    }

    private fun runDirectSu(script: String): ShellResult {
        return try {
            val proc = ProcessBuilder("su", "-c", script)
                .redirectErrorStream(false)
                .start()
            val stdout = proc.inputStream.bufferedReader().use { it.readText() }
            val stderr = proc.errorStream.bufferedReader().use { it.readText() }
            val exitCode = proc.waitFor()
            ShellResult(exitCode, stdout.trim(), stderr.trim())
        } catch (e: Exception) {
            ShellResult(-1, "", e.message ?: "su execution failed")
        }
    }

    suspend fun detectRootStatus(): RootStatus = withContext(Dispatchers.IO) {
        val probeScript = """
            id
            if [ -x /data/adb/ksud ]; then
                /data/adb/ksud -V 2>/dev/null || echo "KernelSU"
            elif command -v ksud >/dev/null 2>&1; then
                ksud -V 2>/dev/null
            elif command -v magisk >/dev/null 2>&1; then
                echo "Magisk $(magisk -v 2>/dev/null)"
            elif [ -x /data/adb/apd ]; then
                /data/adb/apd -V 2>/dev/null || echo "APatch"
            else
                su -v 2>/dev/null || echo "Root (su)"
            fi
            echo "DRV0=$(getprop ro.gfx.driver.0)"
            if [ -f $STOCK_PROP_FILE ]; then
                echo "STOCK=$(cat $STOCK_PROP_FILE)"
            fi
        """.trimIndent()

        val direct = runDirectSu(probeScript)
        if (direct.isSuccess && direct.stdout.contains("uid=0")) {
            return@withContext parseRootStatusOutput(direct.stdout, viaShell = false)
        }

        try {
            val svc = shizukuServiceProvider()
            if (svc != null && svc.hasShellRootAccess()) {
                val raw = svc.execRootScript(probeScript)
                val firstNewline = raw.indexOf('\n')
                val out = if (firstNewline > 0) raw.substring(firstNewline + 1) else raw
                if (out.contains("uid=0")) {
                    return@withContext parseRootStatusOutput(out, viaShell = true)
                }
            }
        } catch (_: Exception) {
        }

        RootStatus(isRootAvailable = false)
    }

    private fun parseRootStatusOutput(output: String, viaShell: Boolean): RootStatus {
        val lines = output.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val providerLine = lines.drop(1).firstOrNull { !it.startsWith("DRV0=") && !it.startsWith("STOCK=") } ?: "Root"
        val provider = when {
            providerLine.contains("ksud", ignoreCase = true) -> {
                val ver = providerLine.substringAfter("ksud", "").trim()
                if (ver.isNotEmpty()) "KernelSU Next ($ver)" else "KernelSU Next"
            }
            providerLine.contains("KernelSU", ignoreCase = true) -> providerLine
            providerLine.contains("Magisk", ignoreCase = true) -> providerLine
            providerLine.contains("APatch", ignoreCase = true) || providerLine.contains("apd", ignoreCase = true) -> "APatch"
            else -> providerLine
        }
        val drv0 = lines.firstOrNull { it.startsWith("DRV0=") }?.substringAfter("DRV0=")?.trim().orEmpty()
        val stock = lines.firstOrNull { it.startsWith("STOCK=") }?.substringAfter("STOCK=")?.trim()
            ?.takeIf { it.isNotEmpty() } ?: drv0

        return RootStatus(
            isRootAvailable = true,
            providerName = if (viaShell) "$provider (via Shell)" else provider,
            activeCarrierPkg = drv0,
            stockDriverProp = stock,
            viaShellBridge = viaShell
        )
    }

    /**
     * Resolves a preinstalled system package that satisfies all 5 Android GraphicsEnvironment.chooseDriver
     * checks:
     * 1. FLAG_SYSTEM (MATCH_SYSTEM_ONLY)
     * 2. forceQueryable=true (visible to untrusted_app without <queries>)
     * 3. targetSdkVersion >= 26
     * 4. primaryCpuAbi == arm64-v8a
     * 5. applicationInfo.metaData != null
     */
    suspend fun resolveCarrierPackage(): Result<CarrierInfo> = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        for (pkg in CANDIDATE_CARRIERS) {
            try {
                val pkgInfo = pm.getPackageInfo(
                    pkg,
                    android.content.pm.PackageManager.MATCH_SYSTEM_ONLY or
                        android.content.pm.PackageManager.GET_META_DATA
                )
                val appInfo = pkgInfo.applicationInfo ?: continue
                if (appInfo.metaData == null) continue
                val sourceDir = appInfo.sourceDir ?: continue
                val codePath = File(sourceDir).parentFile?.absolutePath ?: continue
                val nativeLibDir = appInfo.nativeLibraryDir ?: "$codePath/lib/arm64"
                if (!nativeLibDir.endsWith("arm64") && !nativeLibDir.contains("arm64")) continue

                val isOnDataPartition = codePath.startsWith("/data/")
                return@withContext Result.success(
                    CarrierInfo(
                        packageName = pkg,
                        codePath = codePath,
                        libArm64Dir = "$codePath/lib/arm64",
                        requiresOverlayMount = !isOnDataPartition
                    )
                )
            } catch (_: Exception) {
            }
        }

        // Fallback: scan all installed system packages for a qualifying carrier
        try {
            val installed = pm.getInstalledPackages(
                android.content.pm.PackageManager.MATCH_SYSTEM_ONLY or
                    android.content.pm.PackageManager.GET_META_DATA
            )
            val match = installed
                .mapNotNull { info ->
                    val app = info.applicationInfo ?: return@mapNotNull null
                    val src = app.sourceDir ?: return@mapNotNull null
                    val codePath = File(src).parentFile?.absolutePath ?: return@mapNotNull null
                    val nlib = app.nativeLibraryDir ?: ""
                    if (app.metaData != null && app.targetSdkVersion >= 26 && nlib.endsWith("/arm64")) {
                        CarrierInfo(
                            packageName = info.packageName,
                            codePath = codePath,
                            libArm64Dir = nlib,
                            requiresOverlayMount = !codePath.startsWith("/data/")
                        )
                    } else null
                }
                .sortedBy { it.requiresOverlayMount } // Prefer /data/app carriers first
                .firstOrNull()

            if (match != null) {
                return@withContext Result.success(match)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed scanning system packages for carrier", e)
        }

        Result.failure(IllegalStateException("No suitable system GraphicsEnvironment carrier package found"))
    }

    /**
     * Extracts the Vulkan driver `.so` from [driverZip] and applies it per-app via Root
     * WITHOUT modifying or reinstalling the target APK.
     */
    suspend fun applyRootDriver(
        packageName: String,
        driverZip: File,
        libraryNameHint: String,
        configJson: String,
    ): Result<CarrierInfo> = withContext(Dispatchers.IO) {
        Result.failure(
            UnsupportedOperationException(
                "Root driver apply is disabled until carrier backups, isolated overlays, and verified rollback are implemented."
            )
        )
    }

    /**
     * Removes the per-app Root driver override for [packageName] and restores stock driver behavior.
     */
    suspend fun removeRootDriver(packageName: String): Result<Unit> = withContext(Dispatchers.IO) {
        Result.failure(
            UnsupportedOperationException(
                "Root driver removal is disabled because the previous carrier mutation path cannot guarantee restoration of unrelated system files."
            )
        )
    }

    suspend fun getOptedInRootPackages(): Set<String> = withContext(Dispatchers.IO) {
        try {
            val raw = android.provider.Settings.Global.getString(
                context.contentResolver,
                "updatable_driver_production_opt_in_apps"
            )
            if (!raw.isNullOrBlank() && raw != "null") {
                return@withContext raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            }
        } catch (_: Exception) {
        }
        val res = execRoot("settings get global updatable_driver_production_opt_in_apps")
        if (!res.isSuccess || res.stdout == "null" || res.stdout.isBlank()) return@withContext emptySet()
        res.stdout.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    }

    suspend fun updateAngleSettingRoot(packageName: String, driverType: AngleDriverType): Result<Unit> = withContext(Dispatchers.IO) {
        val getRes = execRoot(
            """
            echo "PKGS=$(settings get global angle_gl_driver_selection_pkgs)"
            echo "VALS=$(settings get global angle_gl_driver_selection_values)"
            """.trimIndent()
        )
        if (!getRes.isSuccess) return@withContext Result.failure(RuntimeException(getRes.combined))

        val lines = getRes.stdout.lines()
        val rawPkgs = lines.firstOrNull { it.startsWith("PKGS=") }?.substringAfter("PKGS=")?.trim().orEmpty()
        val rawVals = lines.firstOrNull { it.startsWith("VALS=") }?.substringAfter("VALS=")?.trim().orEmpty()

        val currentPkgs = if (rawPkgs == "null" || rawPkgs.isBlank()) mutableListOf() else rawPkgs.split(",").filter { it.isNotBlank() }.toMutableList()
        val currentVals = if (rawVals == "null" || rawVals.isBlank()) mutableListOf() else rawVals.split(",").filter { it.isNotBlank() }.toMutableList()

        val index = currentPkgs.indexOf(packageName)
        if (index >= 0) {
            if (driverType == AngleDriverType.DEFAULT) {
                currentPkgs.removeAt(index)
                if (index < currentVals.size) currentVals.removeAt(index)
            } else {
                if (index < currentVals.size) currentVals[index] = driverType.value else currentVals.add(driverType.value)
            }
        } else if (driverType != AngleDriverType.DEFAULT) {
            currentPkgs.add(packageName)
            currentVals.add(driverType.value)
        }

        val setScript = buildString {
            if (currentPkgs.isEmpty()) {
                appendLine("settings delete global angle_gl_driver_selection_pkgs")
                appendLine("settings delete global angle_gl_driver_selection_values")
            } else {
                appendLine("settings put global angle_gl_driver_selection_pkgs '${currentPkgs.joinToString(",")}'")
                appendLine("settings put global angle_gl_driver_selection_values '${currentVals.joinToString(",")}'")
            }
        }
        val setRes = execRoot(setScript)
        if (setRes.isSuccess) Result.success(Unit) else Result.failure(RuntimeException(setRes.combined))
    }

    suspend fun getDriverConfigRoot(packageName: String): String = withContext(Dispatchers.IO) {
        val localDownloadCfg = File("/sdcard/Download/NyawitersMBG/configs/$packageName.json")
        if (localDownloadCfg.exists() && localDownloadCfg.canRead()) {
            return@withContext localDownloadCfg.readText()
        }
        val tmpCfg = File("/data/local/tmp/nyawitersmbg/$packageName/nyawitersmbg_driver_config.json")
        if (tmpCfg.exists() && tmpCfg.canRead()) {
            return@withContext tmpCfg.readText()
        }
        val res = execRoot("cat '/data/local/tmp/nyawitersmbg/$packageName/nyawitersmbg_driver_config.json' 2>/dev/null || cat '/sdcard/Download/NyawitersMBG/configs/$packageName.json' 2>/dev/null")
        if (res.isSuccess) res.stdout else ""
    }

    suspend fun getPipelineLogsRoot(packageName: String, maxLines: Int = 150): String = withContext(Dispatchers.IO) {
        val takeCount = if (maxLines in 10..500) maxLines else 150
        val script = """
            PID=$(pidof "$packageName" 2>/dev/null | awk '{print ${'$'}1}')
            OUT=$(logcat -d -s NyawitersMBG-Bootstrap NyawitersMBG-Bridge NyawitersMBG-PLTHook Turnip freedreno vulkan Adreno MESA TU GraphicsEnvironment | tail -n $takeCount)
            if [ -n "${'$'}OUT" ]; then
                echo "${'$'}OUT"
            elif [ -n "${'$'}PID" ]; then
                logcat -d --pid="${'$'}PID" | tail -n $takeCount
            else
                echo "No pipeline logs found in logcat buffer."
            fi
        """.trimIndent()
        val res = execRoot(script)
        if (res.isSuccess && res.stdout.isNotBlank()) res.stdout else "No pipeline logs available."
    }

    suspend fun getPackageProcessIdRoot(packageName: String): Int = withContext(Dispatchers.IO) {
        val res = execRoot("pidof '$packageName' 2>/dev/null")
        if (!res.isSuccess) return@withContext -1
        res.stdout.trim().split("\\s+".toRegex()).firstOrNull()?.toIntOrNull() ?: -1
    }

    private suspend fun writeRootDriverConfigs(packageName: String, configJson: String) {
        try {
            val dlDir = File("/sdcard/Download/NyawitersMBG/configs").apply { mkdirs() }
            File(dlDir, "$packageName.json").writeText(configJson)
        } catch (_: Exception) {
        }
        val escaped = configJson.replace("'", "'\\''")
        execRoot(
            """
            mkdir -p "/data/local/tmp/nyawitersmbg/$packageName"
            mkdir -p "/sdcard/Download/NyawitersMBG/configs"
            printf '%s' '$escaped' > "/data/local/tmp/nyawitersmbg/$packageName/nyawitersmbg_driver_config.json"
            printf '%s' '$escaped' > "/sdcard/Download/NyawitersMBG/configs/$packageName.json"
            chmod -R 777 "/data/local/tmp/nyawitersmbg/$packageName"
            """.trimIndent()
        )
    }

    private fun extractVulkanSoFromZip(driverZip: File, libraryNameHint: String, destFile: File) {
        ZipFile(driverZip).use { zip ->
            var targetLibName = libraryNameHint

            // Check meta.json inside the zip first
            val metaEntry = zip.getEntry("meta.json")
            if (metaEntry != null) {
                try {
                    val metaStr = zip.getInputStream(metaEntry).bufferedReader().use { it.readText() }
                    val json = JSONObject(metaStr)
                    val metaLib = json.optString("libraryName", "")
                    if (metaLib.isNotBlank()) {
                        targetLibName = metaLib
                    }
                } catch (_: Exception) {
                }
            }

            val entries = zip.entries().asSequence().toList()
            val chosenEntry = entries.firstOrNull { !it.isDirectory && it.name.substringAfterLast('/') == targetLibName }
                ?: entries.firstOrNull { !it.isDirectory && it.name.endsWith(".so", ignoreCase = true) && it.name.contains("vulkan", ignoreCase = true) }
                ?: entries.firstOrNull { !it.isDirectory && it.name.endsWith(".so", ignoreCase = true) }
                ?: throw IllegalArgumentException("No Vulkan .so library found inside ${driverZip.name}")

            zip.getInputStream(chosenEntry).use { input ->
                destFile.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
        }
    }
}
