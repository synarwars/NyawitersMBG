package dev.nyawit.mbg.domain

import android.content.Context
import android.os.Build
import android.os.Environment
import android.util.Log
import dev.nyawit.mbg.drivers.DriverManager
import dev.nyawit.mbg.drivers.DriverMetadata
import dev.nyawit.mbg.patcher.ApkPatcherEngine
import dev.nyawit.mbg.signing.SigningKeyManager
import dev.nyawit.mbg.privileged.PrivilegedClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.zip.ZipFile

class PatchOrchestrator(
    private val context: Context,
    private val patcherEngine: ApkPatcherEngine,
    private val privilegedClient: PrivilegedClient,
    private val driverManager: DriverManager,
    private val driverDownloader: dev.nyawit.mbg.drivers.DriverDownloader,
    private val signingKeyManager: SigningKeyManager
) {

    companion object {
        private const val TAG = "NyawitersMBG-Orchestrator"
    }

    private fun getWorkDir(): File {
        val downloadKaos = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "NyawitersMBG")
        if (downloadKaos.exists() || downloadKaos.mkdirs()) {
            return downloadKaos
        }
        val extFiles = context.getExternalFilesDir("patch_work")
        if (extFiles != null && (extFiles.exists() || extFiles.mkdirs())) {
            return extFiles
        }
        val extCache = context.externalCacheDir
        if (extCache != null && (extCache.exists() || extCache.mkdirs())) {
            return File(extCache, "patch_work").apply { mkdirs() }
        }
        return File("/sdcard/Download/NyawitersMBG").apply { mkdirs() }
    }

    /**
     * Builds a signed patch artifact for inspection/testing without installing it.
     * The installed target APK, app data, system drivers and graphics settings are never modified.
     */
    suspend fun preparePatchArtifact(
        game: GameApp,
        driver: DriverMetadata,
        onProgress: (step: String, progress: Float) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        var stagingDir: File? = null
        try {
            if (game.isDenylisted) {
                throw SecurityException("Cannot prepare a patch for ${game.appName}: ${game.denylistReason}")
            }
            // Export-only preparation is safe in Root Mode: it writes a separate artifact
            // and does not install it or modify root/system graphics state.
            if (game.isPatched) {
                throw IllegalStateException("This package is already patched. Restore the stock package before preparing another patch.")
            }
            if (Build.SUPPORTED_ABIS.none { it == "arm64-v8a" }) {
                throw UnsupportedOperationException("The current patch payload contains arm64-v8a native libraries only. This device ABI is not supported by this patch build.")
            }
            require(game.packageName.matches(Regex("[A-Za-z0-9_.]+"))) {
                "Invalid target package identifier."
            }

            val baseApk = File(game.baseApkPath)
            require(baseApk.isFile && baseApk.length() > 0L) {
                "Installed base APK is missing or empty."
            }
            fun validateApkArchive(file: File, label: String) {
                require(file.isFile && file.length() > 0L) { "$label is missing or empty." }
                ZipFile(file).use { zip ->
                    require(zip.getEntry("AndroidManifest.xml") != null) {
                        "$label does not contain AndroidManifest.xml."
                    }
                }
            }

            onProgress("Validating target APK and device ABI...", 0.05f)
            validateApkArchive(baseApk, "Base APK")
            game.splitApkPaths.forEachIndexed { index, path ->
                validateApkArchive(File(path), "Split APK ${index + 1}")
            }

            val publicOutput = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "NyawitersMBG/prepared-patches"
            )
            val privateOutput = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                ?.let { File(it, "NyawitersMBG/prepared-patches") }
            val outputRoot = listOfNotNull(publicOutput, privateOutput).firstOrNull { candidate ->
                (candidate.isDirectory || candidate.mkdirs()) && candidate.canWrite()
            } ?: throw IllegalStateException("No writable patch output directory is available.")
            val stamp = System.currentTimeMillis()
            val staging = File(outputRoot, ".${game.packageName}-$stamp.tmp")
            val completed = File(outputRoot, "${game.packageName}-$stamp")
            if (staging.exists()) staging.deleteRecursively()
            if (completed.exists()) throw IllegalStateException("Patch output already exists. Please retry.")
            if (!staging.mkdirs()) throw IllegalStateException("Could not create temporary patch workspace.")
            stagingDir = staging

            val credentials = signingKeyManager.credentialsForPackage(game.packageName)
            val patchedBase = File(staging, "${game.packageName}-patched.apk")
            onProgress("Building patched base APK (export only)...", 0.20f)
            val summary = patcherEngine.patchBaseApk(baseApk, patchedBase, credentials)
            require(summary.originalPackageName == game.packageName) {
                "Package identity mismatch: expected ${game.packageName}, found ${summary.originalPackageName ?: "unknown"}."
            }

            onProgress("Verifying patched APK signature and contents...", 0.60f)
            val baseErrors = patcherEngine.verifySignedApk(patchedBase)
            require(baseErrors.isEmpty()) {
                "Patched base APK failed signature verification: ${baseErrors.joinToString("; ")}"
            }
            ZipFile(patchedBase).use { zip ->
                require(zip.getEntry("AndroidManifest.xml") != null) { "Patched APK is missing AndroidManifest.xml." }
                require(zip.getEntry(summary.injectedDexName) != null) { "Patched APK is missing injected bootstrap DEX." }
                summary.injectedLibs.forEach { library ->
                    require(zip.getEntry("lib/arm64-v8a/$library") != null) {
                        "Patched APK is missing native payload $library."
                    }
                }
            }

            val splitOutputDir = File(staging, "splits")
            if (game.splitApkPaths.isNotEmpty() && !splitOutputDir.mkdirs()) {
                throw IllegalStateException("Could not create split APK output directory.")
            }
            game.splitApkPaths.forEachIndexed { index, splitPath ->
                val source = File(splitPath)
                val output = File(splitOutputDir, source.name)
                val progress = 0.68f + 0.20f * ((index + 1f) / game.splitApkPaths.size)
                onProgress("Re-signing split APK ${index + 1}/${game.splitApkPaths.size}...", progress)
                patcherEngine.reSignSplitApk(source, output, credentials)
                val errors = patcherEngine.verifySignedApk(output)
                require(errors.isEmpty()) {
                    "Split APK ${source.name} failed signature verification: ${errors.joinToString("; ")}"
                }
            }

            File(staging, "patch-report.txt").writeText(
                buildString {
                    appendLine("NyawitersMBG Patch Artifact")
                    appendLine("Target package: ${game.packageName}")
                    appendLine("Target version: ${game.versionName}")
                    appendLine("Selected driver: ${driver.name} (${driver.version})")
                    appendLine("Driver ID: ${driver.id}")
                    appendLine("Injected DEX: ${summary.injectedDexName}")
                    appendLine("Injected native libraries: ${summary.injectedLibs.joinToString()}")
                    appendLine("Device ABI: arm64-v8a")
                    appendLine()
                    appendLine("MODE: EXPORT ONLY")
                    appendLine("The target application was NOT installed or modified.")
                    appendLine("No app data, system graphics settings, native GLES/Vulkan drivers, or HWUI settings were changed.")
                    appendLine("Custom Vulkan runtime loading remains disabled by the safety lock.")
                    appendLine("The selected driver is recorded as metadata only; this artifact does not activate it.")
                    appendLine("The generated APK uses the NyawitersMBG signing identity and may not update the original signed package.")
                    appendLine("Do not install this artifact over the original app unless you understand the package-signature and data-migration implications.")
                }
            )

            onProgress("Finalizing verified patch artifact...", 0.98f)
            if (!staging.renameTo(completed)) {
                throw IllegalStateException("Could not finalize patch output directory.")
            }
            stagingDir = null
            onProgress("Patch artifact created and verified. Original app left untouched.", 1.0f)
            Result.success(completed)
        } catch (error: Exception) {
            stagingDir?.let { runCatching { it.deleteRecursively() } }
            Log.e(TAG, "Patch artifact preparation failed for ${game.packageName}", error)
            Result.failure(error)
        }
    }

    suspend fun patchAndInstallGame(
        game: GameApp,
        driver: DriverMetadata,
        onProgress: (step: String, progress: Float) -> Unit
    ): Result<Unit> = withContext(Dispatchers.IO) {
        if (privilegedClient.isRootModeActive()) {
            if (game.isPatched) {
                return@withContext Result.failure(IllegalStateException("Restore the previously APK-patched package before switching it to the zero-APK Zygisk path."))
            }
            return@withContext applyDriverRootMode(game, driver, onProgress)
        }
        return@withContext Result.failure(
            UnsupportedOperationException("Direct per-app Vulkan injection requires Root/Zygisk. Shizuku remains available for diagnostics and package management, but cannot inject into another app process without root.")
        )

        if (game.isDenylisted) {
            return@withContext Result.failure(
                SecurityException("Cannot patch ${game.appName}: ${game.denylistReason}")
            )
        }

        val baseApk = File(game.baseApkPath)
        if (!baseApk.exists()) {
            return@withContext Result.failure(
                IllegalArgumentException("Base APK not found at ${game.baseApkPath}")
            )
        }

        try {
            val workDir = getWorkDir()

            // Back up pristine stock APK if not already backed up or if currently running unpatched stock
            val stockBackup = File(workDir, "${game.packageName}-stock.apk")
            val stockSplitsDir = File(workDir, "${game.packageName}-stock-splits")
            if (!stockBackup.exists() || !game.isPatched) {
                try {
                    baseApk.copyTo(stockBackup, overwrite = true)
                    Log.i(TAG, "Pristine stock APK backed up to ${stockBackup.absolutePath}")
                    if (game.splitApkPaths.isNotEmpty()) {
                        stockSplitsDir.mkdirs()
                        game.splitApkPaths.forEach { sp ->
                            val sf = File(sp)
                            if (sf.exists()) {
                                sf.copyTo(File(stockSplitsDir, sf.name), overwrite = true)
                            }
                        }
                        Log.i(TAG, "Pristine stock splits backed up (${game.splitApkPaths.size} splits)")
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Could not back up stock APK: ${e.message}")
                }
            }

            // Always select the pristine stock APK as the source for patching
            val sourceApk = if (stockBackup.exists() && stockBackup.length() > 0) {
                Log.i(TAG, "Using pristine stock backup as source for patching: ${stockBackup.absolutePath}")
                stockBackup
            } else {
                baseApk
            }

            // Use the same user-managed signing identity for base and split APKs.
            val credentials = signingKeyManager.credentialsForPackage(game.packageName)

            // Step 1: Patch APK
            onProgress("Patching base APK (injecting bootstrap DEX and native hooks)...", 0.2f)
            val patchedApk = File(workDir, "${game.packageName}-patched.apk")
            if (patchedApk.exists()) patchedApk.delete()

            patcherEngine.patchBaseApk(sourceApk, patchedApk, credentials)
            Log.i(TAG, "Patched APK successfully written to ${patchedApk.absolutePath}")

            // Step 2: Re-sign split APKs with matching NyawitersMBG credentials so pm install-commit accepts the session
            val splitsToInstall = mutableListOf<File>()
            if (game.splitApkPaths.isNotEmpty()) {
                val signedSplitsDir = File(workDir, "${game.packageName}-signed-splits").apply { mkdirs() }
                val totalSplits = game.splitApkPaths.size
                game.splitApkPaths.forEachIndexed { idx, splitPath ->
                    val origFile = File(splitPath)
                    val pristineSplit = File(stockSplitsDir, origFile.name).takeIf { it.exists() && it.length() > 0 } ?: origFile
                    val outSplit = File(signedSplitsDir, origFile.name)
                    val progressFraction = 0.25f + 0.2f * ((idx + 1f) / totalSplits)
                    onProgress("Re-signing split APK ${idx + 1}/$totalSplits (${origFile.name})...", progressFraction)
                    patcherEngine.reSignSplitApk(pristineSplit, outSplit, credentials)
                    splitsToInstall.add(outSplit)
                }
                Log.i(TAG, "Successfully re-signed ${splitsToInstall.size} split APKs with consistent key")
            }

            // Step 3: Install via Shizuku (with automatic data backup & signature mismatch handling)
            onProgress("Installing patched APK via privileged PackageInstaller...", 0.5f)
            val installResult = privilegedClient.installApk(
                game.packageName,
                patchedApk,
                splitsToInstall,
                allowReinstallOnSignatureMismatch = false
            )
            if (installResult.isFailure) {
                return@withContext Result.failure(
                    installResult.exceptionOrNull() ?: RuntimeException("Installation failed")
                )
            }

            // Step 4: Ensure driver is downloaded and stage driver bundle
            val driverToStage = ensureDriverDownloaded(driver, onProgress, baseProgress = 0.6f, span = 0.15f)
                .getOrElse { return@withContext Result.failure(it) }

            onProgress("Staging ${driverToStage.name} bundle into external storage...", 0.78f)
            val configJson = driverManager.buildConfigJson(game.packageName, driverToStage, mode = "patch")
            val driverZip = resolveLocalDriverZip(driverToStage)
            val stageResult = privilegedClient.stageDriver(game.packageName, driverZip, configJson)
            if (stageResult.isFailure) {
                Log.w(TAG, "Driver staging warning: ${stageResult.exceptionOrNull()?.message}")
            }

            // Save shared config copy in Downloads/NyawitersMBG/configs/ for instant reading by NyawitersMBG
            try {
                val configsDir = File(dev.nyawit.mbg.drivers.DriverStorage.getDriversDir(context), "configs").apply { mkdirs() }
                File(configsDir, "${game.packageName}.json").writeText(configJson)
            } catch (e: Exception) {
                Log.w(TAG, "Failed writing local config copy: ${e.message}")
            }

            // Step 6: Force stop to apply changes
            onProgress("Finalizing setup and stopping stale process...", 1.0f)
            privilegedClient.forceStop(game.packageName)

            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to patch and install ${game.packageName}", e)
            Result.failure(e)
        }
    }

    /**
     * Zero-Patch Root Mode: Applies custom Vulkan driver per-app via Android's native
     * GraphicsEnvironment updatable driver namespace and carrier package WITHOUT modifying
     * or reinstalling the target APK.
     */
    suspend fun applyDriverRootMode(
        game: GameApp,
        driver: DriverMetadata,
        onProgress: (step: String, progress: Float) -> Unit
    ): Result<Unit> = withContext(Dispatchers.IO) {
        if (!privilegedClient.isRootModeActive()) {
            return@withContext Result.failure(IllegalStateException("Root/Zygisk mode is not active."))
        }
        if (game.isDenylisted) {
            return@withContext Result.failure(SecurityException("Cannot patch ${game.appName}: ${game.denylistReason}"))
        }
        try {
            onProgress("Preparing universal driver archive...", 0.12f)
            val selected = ensureDriverDownloaded(driver, onProgress, 0.15f, 0.35f)
                .getOrElse { return@withContext Result.failure(it) }
            val archive = resolveLocalDriverZip(selected)
                ?: return@withContext Result.failure(IllegalStateException("Selected driver archive is unavailable."))
            val config = driverManager.buildConfigJson(game.packageName, selected, mode = "root")
            onProgress("Staging per-app Vulkan driver for Zygisk...", 0.62f)
            privilegedClient.rootDriverManager.applyRootDriver(
                game.packageName,
                archive,
                selected.libraryName,
                config
            ).getOrElse { return@withContext Result.failure(it) }
            onProgress("Refreshing target process for Zygisk driver loading...", 0.90f)
            privilegedClient.forceStop(game.packageName).getOrElse { return@withContext Result.failure(it) }
            onProgress("Per-app driver staged. Zygisk will load it on the next app start.", 1.0f)
            Result.success(Unit)
        } catch (error: Exception) {
            Log.e(TAG, "Per-app Zygisk apply failed for ${game.packageName}", error)
            Result.failure(error)
        }
    }

    suspend fun unpatchGame(
        game: GameApp,
        onProgress: ((step: String, progress: Float) -> Unit)? = null
    ): Result<Unit> = withContext(Dispatchers.IO) {
        if (game.isRootActive && !game.isPatched) {
            return@withContext restoreStockRootMode(game, onProgress)
        }

        try {
            val workDir = getWorkDir()
            val stockBackup = File(workDir, "${game.packageName}-stock.apk")
            val apkToInstall: File

            if (stockBackup.exists()) {
                onProgress?.invoke("Restoring from pristine stock backup...", 0.25f)
                apkToInstall = stockBackup
            } else {
                onProgress?.invoke("Reversing injected bootstrap and restoring manifest...", 0.25f)
                val unpatchedApk = File(workDir, "${game.packageName}-unpatched.apk")
                val currentBaseApk = File(game.baseApkPath)
                if (!currentBaseApk.exists()) {
                    return@withContext Result.failure(IllegalStateException("Current base APK not found at ${game.baseApkPath}"))
                }
                val credentials = signingKeyManager.credentialsForPackage(game.packageName)
                patcherEngine.unpatchBaseApk(currentBaseApk, unpatchedApk, credentials)
                apkToInstall = unpatchedApk
            }

            val stockSplitsDir = File(workDir, "${game.packageName}-stock-splits")
            val splitsToRestore = if (stockSplitsDir.exists()) {
                stockSplitsDir.listFiles { _, name -> name.endsWith(".apk") }?.toList() ?: emptyList()
            } else {
                game.splitApkPaths.map { File(it) }.filter { it.exists() }
            }

            onProgress?.invoke("Installing restored stock APK via privileged installer...", 0.55f)
            val installResult = privilegedClient.installApk(
                game.packageName,
                apkToInstall,
                splitsToRestore,
                allowReinstallOnSignatureMismatch = true
            )
            if (installResult.isFailure) {
                return@withContext Result.failure(
                    installResult.exceptionOrNull() ?: RuntimeException("Stock installation failed")
                )
            }

            // Clean up staged driver files, signed splits, and patched artifact
            onProgress?.invoke("Cleaning up custom driver bundles and routing...", 0.85f)
            try {
                val patchedFile = File(workDir, "${game.packageName}-patched.apk")
                if (patchedFile.exists()) patchedFile.delete()
                val signedSplitsDir = File(workDir, "${game.packageName}-signed-splits")
                if (signedSplitsDir.exists()) signedSplitsDir.deleteRecursively()
                val stagedDriverDir = File("/sdcard/Android/data/${game.packageName}/files/nyawitersmbg")
                if (stagedDriverDir.exists()) stagedDriverDir.deleteRecursively()
                val tmpStagedDir = File("/data/local/tmp/nyawitersmbg/${game.packageName}")
                if (tmpStagedDir.exists()) tmpStagedDir.deleteRecursively()
                val configsDir = File(dev.nyawit.mbg.drivers.DriverStorage.getDriversDir(context), "configs")
                val localConfig = File(configsDir, "${game.packageName}.json")
                if (localConfig.exists()) localConfig.delete()
            } catch (ignored: Exception) {}

            privilegedClient.forceStop(game.packageName)
            onProgress?.invoke("Stock configuration restored successfully!", 1.0f)

            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to unpatch ${game.packageName}", e)
            Result.failure(e)
        }
    }

    suspend fun restoreStockRootMode(
        game: GameApp,
        onProgress: ((step: String, progress: Float) -> Unit)? = null
    ): Result<Unit> = withContext(Dispatchers.IO) {
        onProgress?.invoke("Removing Root driver opt-in and restoring stock Vulkan HAL...", 0.5f)
        val res = privilegedClient.rootDriverManager.removeRootDriver(game.packageName)
        if (res.isSuccess) {
            onProgress?.invoke("Stock driver restored for ${game.appName}!", 1.0f)
        }
        res
    }

    private suspend fun ensureDriverDownloaded(
        driver: DriverMetadata,
        onProgress: (step: String, progress: Float) -> Unit,
        baseProgress: Float,
        span: Float
    ): Result<DriverMetadata> {
        var driverToStage = driver
        val existing = resolveLocalDriverZip(driverToStage)
        if (existing != null && existing.exists()) {
            driverToStage.isInstalled = true
            driverToStage.localPath = existing.absolutePath
            return Result.success(driverToStage)
        }

        if (driverToStage.downloadUrl.isBlank()) {
            return Result.failure(IllegalStateException("Driver ${driverToStage.name} is not downloaded and has no download URL"))
        }

        var downloadError: Throwable? = null
        onProgress("Downloading ${driver.name} driver package...", baseProgress)
        driverDownloader.downloadDriver(driverToStage).collect { progress ->
            when (progress) {
                is dev.nyawit.mbg.drivers.DownloadProgress.Progress -> {
                    val p = baseProgress + span * (progress.percentage / 100f)
                    onProgress("Downloading ${driver.name} (${progress.percentage}%)...", p)
                }
                is dev.nyawit.mbg.drivers.DownloadProgress.Completed -> {
                    driverToStage = progress.metadata
                }
                is dev.nyawit.mbg.drivers.DownloadProgress.Failed -> {
                    downloadError = progress.error
                }
            }
        }
        downloadError?.let { return Result.failure(it) }
        return Result.success(driverToStage)
    }

    private fun resolveLocalDriverZip(driver: DriverMetadata): File? {
        return driver.localPath?.let { File(it) }?.takeIf { it.exists() }
            ?: File(dev.nyawit.mbg.drivers.DriverStorage.getDriversDir(context), driver.fileName).takeIf { it.exists() }
    }
}
