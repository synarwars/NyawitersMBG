package dev.nyawit.mbg.privileged

import android.content.Context
import android.util.Log
import android.os.Build
import android.util.Base64
import org.json.JSONObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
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
     * Installs the bundled Zygisk payload through the active root manager.
     * Returns true when a new installation was staged and a reboot is required.
     */
    private suspend fun ensureZygiskModuleInstalled(): Result<Boolean> = withContext(Dispatchers.IO) {
        try {
            val state = execRoot("""
                ACTIVE='/data/adb/modules/nyawitersmbg'
                PENDING='/data/adb/modules_update/nyawitersmbg'
                if [ -s "$ACTIVE/zygisk/arm64-v8a.so" ]; then
                    if [ -f "$ACTIVE/disable" ]; then echo DISABLED; else echo ACTIVE; fi
                elif [ -s "$PENDING/zygisk/arm64-v8a.so" ]; then
                    echo PENDING
                else
                    echo MISSING
                fi
            """.trimIndent())
            when (state.stdout.trim()) {
                "ACTIVE" -> return@withContext Result.success(false)
                "DISABLED" -> return@withContext Result.failure(IllegalStateException("NyawitersMBG Zygisk module is disabled in the root manager. Enable it and reboot."))
                "PENDING" -> return@withContext Result.failure(IllegalStateException("NyawitersMBG Zygisk module installation is pending. Reboot Android before applying a driver."))
            }

            val localZip = File(context.cacheDir, "nyawitersmbg-zygisk-payload.zip")
            context.assets.open("nyawitersmbg-zygisk-payload.zip").use { input ->
                localZip.outputStream().use { output -> input.copyTo(output) }
            }
            require(localZip.isFile && localZip.length() > 0L) { "Bundled Zygisk installer payload is empty." }
            val remoteZip = "/data/local/tmp/nyawitersmbg-zygisk-payload.zip"
            val staged = execRoot("mkdir -p /data/local/tmp && cp '${localZip.absolutePath}' '$remoteZip' && chmod 0644 '$remoteZip'")
            if (!staged.isSuccess) throw IllegalStateException("Could not stage Zygisk installer: " + staged.combined)

            val install = execRoot("""
                ZIP='$remoteZip'
                if command -v magisk >/dev/null 2>&1; then
                    magisk --install-module "$ZIP"
                elif [ -x /data/adb/magisk/magisk ]; then
                    /data/adb/magisk/magisk --install-module "$ZIP"
                elif [ -x /data/adb/ksud ]; then
                    /data/adb/ksud module install "$ZIP"
                elif command -v ksud >/dev/null 2>&1; then
                    ksud module install "$ZIP"
                elif [ -x /data/adb/apd ]; then
                    /data/adb/apd module install "$ZIP"
                else
                    echo "No supported Magisk, KernelSU, or APatch module installer was found."
                    exit 44
                fi
            """.trimIndent())
            if (!install.isSuccess) throw IllegalStateException("Zygisk module installation failed: " + install.combined)
            val verified = execRoot("test -s /data/adb/modules_update/nyawitersmbg/zygisk/arm64-v8a.so || test -s /data/adb/modules/nyawitersmbg/zygisk/arm64-v8a.so")
            if (!verified.isSuccess) throw IllegalStateException("Root manager did not stage the NyawitersMBG Zygisk module. " + install.combined)
            Result.success(true)
        } catch (error: Exception) {
            Log.e(TAG, "Zygisk module installation failed", error)
            Result.failure(error)
        }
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
    ): Result<Unit> = withContext(Dispatchers.IO) {
        var extracted: File? = null
        try {
            require(packageName.matches(Regex("[A-Za-z0-9_.]{1,255}"))) { "Invalid target package name." }
            require(Build.SUPPORTED_ABIS.contains("arm64-v8a")) {
                "The current Zygisk Vulkan loader payload supports arm64-v8a only."
            }
            require(driverZip.isFile && driverZip.length() > 0L) { "Driver archive is missing or empty." }
            val installedNow = ensureZygiskModuleInstalled().getOrElse {
                return@withContext Result.failure(it)
            }
            if (installedNow) {
                return@withContext Result.failure(
                    IllegalStateException("NyawitersMBG Zygisk module was installed. Reboot Android once, then apply the driver again.")
                )
            }

            val config = JSONObject(configJson)
            val expectedDir = "$KAOS_ROOT_DIR/drivers/$packageName"
            val driverDir = config.getString("driverDir")
            val driverName = config.getString("driverName")
            require(driverDir == expectedDir) { "Driver configuration directory does not match the target package." }
            require(driverName.matches(Regex("[A-Za-z0-9_.+-]{1,255}\\.so"))) {
                "Driver library name is not a valid shared-library soname."
            }

            extracted = extractDriverLibrary(driverZip, driverName, libraryNameHint)
            validateArm64Elf(extracted!!)

            val stamp = System.currentTimeMillis()
            val stageDir = "$KAOS_ROOT_DIR/staging/$packageName-$stamp"
            val activeDir = expectedDir
            val backupDir = "$KAOS_ROOT_DIR/backups/$packageName/$stamp"
            val encodedConfig = Base64.encodeToString(configJson.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            val sourcePath = extracted!!.absolutePath
            val script = """
                set -eu
                ROOT='$KAOS_ROOT_DIR'
                STAGE='$stageDir'
                ACTIVE='$activeDir'
                BACKUP='$backupDir'
                mkdir -p "§ROOT/staging" "§ROOT/backups/$packageName"
                rm -rf "§STAGE"
                mkdir -p "§STAGE"
                cp '$sourcePath' "§STAGE/$driverName"
                printf '%s' '$encodedConfig' | base64 -d > "§STAGE/driver.json"
                chown -R 0:0 "§STAGE"
                chmod 0700 "§STAGE"
                chmod 0644 "§STAGE/$driverName" "§STAGE/driver.json"
                HAD_OLD=0
                if [ -d "§ACTIVE" ]; then
                    mv "§ACTIVE" "§BACKUP"
                    HAD_OLD=1
                fi
                if ! mv "§STAGE" "§ACTIVE"; then
                    if [ "§HAD_OLD" = 1 ]; then mv "§BACKUP" "§ACTIVE"; fi
                    exit 1
                fi
                test -s "§ACTIVE/$driverName"
                test -s "§ACTIVE/driver.json"
                am force-stop '$packageName' >/dev/null 2>&1 || true
                echo "APPLIED:§ACTIVE/$driverName"
            """.replace("§", 36.toChar().toString()).trimIndent()
            val applied = execRoot(script)
            if (!applied.isSuccess || !applied.stdout.contains("APPLIED:")) {
                throw IllegalStateException("Root Zygisk driver staging failed: " + applied.combined)
            }
            Log.i(TAG, "Per-app Zygisk Vulkan driver staged for $packageName: $driverName")
            Result.success(Unit)
        } catch (error: Exception) {
            Log.e(TAG, "Per-app Root driver apply failed for $packageName", error)
            Result.failure(error)
        } finally {
            extracted?.delete()
        }
    }

    private fun extractDriverLibrary(archive: File, driverName: String, hint: String): File {
        val hintName = File(hint).name
        val selectedName = ZipFile(archive).use { zip ->
            val entries = zip.entries().asSequence()
                .filter { !it.isDirectory && it.name.substringAfterLast('/').endsWith(".so", true) }
                .toList()
            require(entries.isNotEmpty()) { "No native shared libraries were found in the driver archive." }
            (entries.firstOrNull { it.name.substringAfterLast('/') == driverName }
                ?: entries.firstOrNull { it.name.substringAfterLast('/') == hintName }
                ?: entries.singleOrNull()
                ?: throw IllegalArgumentException("Driver archive contains multiple .so files and none matches the configured library name.")).name
        }
        val output = File(context.cacheDir, "nyawitersmbg-${System.currentTimeMillis()}-$driverName")
        ZipFile(archive).use { zip ->
            val entry = zip.getEntry(selectedName) ?: error("Selected driver library disappeared from the archive.")
            require(entry.size in 1..(512L * 1024L * 1024L)) { "Driver library size is outside the supported limit." }
            zip.getInputStream(entry).use { input ->
                output.outputStream().use { out ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        require(total <= 512L * 1024L * 1024L) { "Driver library expands beyond the supported size limit." }
                        out.write(buffer, 0, count)
                    }
                    require(total > 0L) { "Extracted driver library is empty." }
                }
            }
        }
        return output
    }

    private fun validateArm64Elf(file: File) {
        val header = ByteArray(64)
        file.inputStream().use { input ->
            var offset = 0
            while (offset < header.size) {
                val count = input.read(header, offset, header.size - offset)
                if (count < 0) break
                offset += count
            }
            require(offset == header.size) { "ELF header is truncated." }
        }
        require(header.size == 64 &&
            header[0] == 0x7f.toByte() && header[1] == 'E'.code.toByte() &&
            header[2] == 'L'.code.toByte() && header[3] == 'F'.code.toByte() &&
            header[4] == 2.toByte() && header[5] == 1.toByte()) {
            "Selected driver is not a little-endian ELF64 library."
        }
        val elf = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        require((elf.getShort(16).toInt() and 0xffff) == 3 &&
            (elf.getShort(18).toInt() and 0xffff) == 183) {
            "Selected driver is not an AArch64 ET_DYN shared library."
        }
    }

    suspend fun removeRootDriver(packageName: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            require(packageName.matches(Regex("[A-Za-z0-9_.]{1,255}"))) { "Invalid target package name." }
            val active = "$KAOS_ROOT_DIR/drivers/$packageName"
            val backups = "$KAOS_ROOT_DIR/backups/$packageName"
            val script = """
                set -eu
                ACTIVE='$active'
                BACKUPS='$backups'
                if [ -d "§BACKUPS" ]; then
                    LATEST=§(ls -1d "§BACKUPS"/* 2>/dev/null | sort | tail -n 1 || true)
                else
                    LATEST=''
                fi
                rm -rf "§ACTIVE"
                if [ -n "§LATEST" ] && [ -d "§LATEST" ]; then
                    mv "§LATEST" "§ACTIVE"
                    echo "RESTORED:§ACTIVE"
                else
                    echo "REMOVED:§ACTIVE"
                fi
                am force-stop '$packageName' >/dev/null 2>&1 || true
            """.replace("§", 36.toChar().toString()).trimIndent()
            val removed = execRoot(script)
            if (!removed.isSuccess) throw IllegalStateException("Root driver removal failed: " + removed.combined)
            Log.i(TAG, "Per-app Zygisk driver removed/restored for $packageName")
            Result.success(Unit)
        } catch (error: Exception) {
            Log.e(TAG, "Per-app Root driver removal failed for $packageName", error)
            Result.failure(error)
        }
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

        suspend fun getDriverConfigRoot(packageName: String): String = withContext(Dispatchers.IO) {
        val rootConfig = execRoot("cat '$KAOS_ROOT_DIR/drivers/$packageName/driver.json' 2>/dev/null")
        if (rootConfig.isSuccess && rootConfig.stdout.isNotBlank()) {
            return@withContext rootConfig.stdout
        }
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

}
