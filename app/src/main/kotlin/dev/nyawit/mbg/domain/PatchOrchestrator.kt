package dev.nyawit.mbg.domain

import android.content.Context
import android.util.Log
import dev.nyawit.mbg.drivers.DriverManager
import dev.nyawit.mbg.drivers.DriverMetadata
import dev.nyawit.mbg.privileged.PrivilegedClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Applies custom Vulkan drivers through the Root/Zygisk per-app path.
 *
 * The target APK is never modified, re-signed, or reinstalled. Shizuku remains
 * available elsewhere in the app for supported privileged operations, but it
 * cannot inject a native library into another process without a root module.
 */
class PatchOrchestrator(
    private val context: Context,
    private val privilegedClient: PrivilegedClient,
    private val driverManager: DriverManager,
    private val driverDownloader: dev.nyawit.mbg.drivers.DriverDownloader
) {
    companion object {
        private const val TAG = "NyawitersMBG-Orchestrator"
    }

    suspend fun patchAndInstallGame(
        game: GameApp,
        driver: DriverMetadata,
        onProgress: (step: String, progress: Float) -> Unit
    ): Result<Unit> = withContext(Dispatchers.IO) {
        if (game.isDenylisted) {
            return@withContext Result.failure(
                SecurityException("Cannot apply a driver to ${game.appName}: ${game.denylistReason}")
            )
        }
        if (!privilegedClient.hasRootExecutionAvailable()) {
            return@withContext Result.failure(
                IllegalStateException("Root access with an active Zygisk-capable manager is required for per-app driver injection. Shizuku remains available for diagnostics and supported file operations.")
            )
        }
        if (game.isPatched) {
            return@withContext Result.failure(
                IllegalStateException("This app has an older APK-based patch. Restore its original APK before using the zero-APK Root/Zygisk method.")
            )
        }
        applyDriverRootMode(game, driver, onProgress)
    }

    suspend fun applyDriverRootMode(
        game: GameApp,
        driver: DriverMetadata,
        onProgress: (step: String, progress: Float) -> Unit
    ): Result<Unit> = withContext(Dispatchers.IO) {
        if (!privilegedClient.hasRootExecutionAvailable()) {
            return@withContext Result.failure(IllegalStateException("Root/Zygisk mode is not active."))
        }
        try {
            onProgress("Preparing driver archive...", 0.12f)
            val selected = ensureDriverDownloaded(driver, onProgress, 0.15f, 0.35f)
                .getOrElse { return@withContext Result.failure(it) }
            val archive = resolveLocalDriverZip(selected)
                ?: return@withContext Result.failure(IllegalStateException("Selected driver archive is unavailable."))

            val config = driverManager.buildConfigJson(game.packageName, selected, mode = "root")
            onProgress("Installing or verifying Zygisk module and staging per-app driver...", 0.62f)
            privilegedClient.rootDriverManager.applyRootDriver(
                game.packageName,
                archive,
                selected.libraryName,
                config
            ).getOrElse { return@withContext Result.failure(it) }

            onProgress("Restarting target process...", 0.90f)
            privilegedClient.forceStop(game.packageName).getOrElse { return@withContext Result.failure(it) }
            onProgress("Driver staged for the next app start. Target APK and app data were not changed.", 1.0f)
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
        if (!privilegedClient.hasRootExecutionAvailable()) {
            return@withContext Result.failure(IllegalStateException("Root access is required to remove a Zygisk driver configuration."))
        }
        onProgress?.invoke("Removing per-app driver configuration...", 0.5f)
        val result = privilegedClient.rootDriverManager.removeRootDriver(game.packageName)
        if (result.isSuccess) {
            privilegedClient.forceStop(game.packageName)
            onProgress?.invoke("Per-app driver configuration removed. Stock Android graphics components remain unchanged.", 1.0f)
        }
        result
    }

    private suspend fun ensureDriverDownloaded(
        driver: DriverMetadata,
        onProgress: (step: String, progress: Float) -> Unit,
        baseProgress: Float,
        span: Float
    ): Result<DriverMetadata> {
        var selected = driver
        val existing = resolveLocalDriverZip(selected)
        if (existing != null && existing.isFile && existing.length() > 0L) {
            selected.isInstalled = true
            selected.localPath = existing.absolutePath
            return Result.success(selected)
        }
        if (selected.downloadUrl.isBlank()) {
            return Result.failure(IllegalStateException("Driver ${selected.name} is not downloaded and has no download URL."))
        }

        var failure: Throwable? = null
        onProgress("Downloading ${selected.name}...", baseProgress)
        driverDownloader.downloadDriver(selected).collect { progress ->
            when (progress) {
                is dev.nyawit.mbg.drivers.DownloadProgress.Progress -> {
                    onProgress("Downloading ${selected.name} (${progress.percentage}%)...", baseProgress + span * progress.percentage / 100f)
                }
                is dev.nyawit.mbg.drivers.DownloadProgress.Completed -> selected = progress.metadata
                is dev.nyawit.mbg.drivers.DownloadProgress.Failed -> failure = progress.error
            }
        }
        failure?.let { return Result.failure(it) }
        return if (resolveLocalDriverZip(selected)?.let { it.isFile && it.length() > 0L } == true) {
            Result.success(selected)
        } else {
            Result.failure(IllegalStateException("Driver download completed but the archive is missing or empty."))
        }
    }

    private fun resolveLocalDriverZip(driver: DriverMetadata): File? =
        driver.localPath?.let(::File)?.takeIf { it.isFile }
            ?: File(dev.nyawit.mbg.drivers.DriverStorage.getDriversDir(context), driver.fileName)
                .takeIf { it.isFile }
}
