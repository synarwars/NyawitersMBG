package dev.nyawit.mbg.domain

import android.content.Context
import android.os.Environment
import android.util.Log
import dev.nyawit.mbg.drivers.DriverManager
import dev.nyawit.mbg.drivers.DriverMetadata
import dev.nyawit.mbg.patcher.ApkPatcherEngine
import dev.nyawit.mbg.signing.SigningKeyManager
import dev.nyawit.mbg.privileged.AngleDriverType
import dev.nyawit.mbg.privileged.PrivilegedClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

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

    suspend fun patchAndInstallGame(
        game: GameApp,
        driver: DriverMetadata,
        enableAngle: Boolean,
        onProgress: (step: String, progress: Float) -> Unit
    ): Result<Unit> = withContext(Dispatchers.IO) {
        if (privilegedClient.isRootModeActive() && !game.isPatched) {
            return@withContext applyDriverRootMode(game, driver, enableAngle, onProgress)
        }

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
                allowReinstallOnSignatureMismatch = true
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
            val configJson = driverManager.buildConfigJson(game.packageName, driverToStage, enableAngle, mode = "patch")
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

            // Step 5: Configure ANGLE GLES driver selection
            onProgress("Configuring graphics driver routing...", 0.9f)
            val angleType = if (enableAngle) AngleDriverType.ANGLE else AngleDriverType.DEFAULT
            privilegedClient.setAngleDriver(game.packageName, angleType)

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
        enableAngle: Boolean,
        onProgress: (step: String, progress: Float) -> Unit
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            onProgress("Preparing ${driver.name} for Root zero-patch injection...", 0.15f)
            val readyDriver = ensureDriverDownloaded(driver, onProgress, baseProgress = 0.2f, span = 0.35f)
                .getOrElse { return@withContext Result.failure(it) }

            val driverZip = resolveLocalDriverZip(readyDriver)
                ?: return@withContext Result.failure(IllegalStateException("Driver archive not found on disk: ${readyDriver.fileName}"))

            onProgress("Resolving system GraphicsEnvironment carrier...", 0.6f)
            val carrier = privilegedClient.rootDriverManager.resolveCarrierPackage()
                .getOrElse { return@withContext Result.failure(it) }

            val configJson = driverManager.buildConfigJson(
                targetPackage = game.packageName,
                driver = readyDriver,
                enableAngle = enableAngle,
                mode = "root",
                carrierPackage = carrier.packageName
            )

            onProgress("Staging Vulkan HAL into ${carrier.packageName} & opting in ${game.appName} (Zero APK Patch)...", 0.8f)
            val applyRes = privilegedClient.rootDriverManager.applyRootDriver(
                packageName = game.packageName,
                driverZip = driverZip,
                libraryNameHint = readyDriver.libraryName,
                configJson = configJson,
                enableAngle = enableAngle
            )
            if (applyRes.isFailure) {
                return@withContext Result.failure(
                    applyRes.exceptionOrNull() ?: RuntimeException("Root driver injection failed")
                )
            }

            onProgress("Root driver active for ${game.appName} (original APK untouched)!", 1.0f)
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to apply root driver for ${game.packageName}", e)
            Result.failure(e)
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

            privilegedClient.setAngleDriver(game.packageName, AngleDriverType.DEFAULT)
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
