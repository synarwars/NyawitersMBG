package dev.nyawit.mbg.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import dev.nyawit.mbg.NyawitersMBGApplication
import dev.nyawit.mbg.domain.GameApp
import dev.nyawit.mbg.domain.GameScanner
import dev.nyawit.mbg.domain.PatchOrchestrator
import dev.nyawit.mbg.drivers.DownloadProgress
import dev.nyawit.mbg.drivers.DriverCatalogRepository
import dev.nyawit.mbg.drivers.DriverMetadata
import dev.nyawit.mbg.drivers.GpuDetector
import dev.nyawit.mbg.privileged.OperatingMode
import dev.nyawit.mbg.ui.components.ProgressModal
import dev.nyawit.mbg.ui.screens.CatalogScreen
import dev.nyawit.mbg.ui.screens.DiagnosticsScreen
import dev.nyawit.mbg.ui.screens.GameDetailSheet
import dev.nyawit.mbg.ui.screens.GamesScreen
import dev.nyawit.mbg.ui.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class Screen(
    val title: String,
    val shortTitle: String,
    val icon: androidx.compose.ui.graphics.vector.ImageVector
) {
    GAMES("Games", "M", Icons.Default.SportsEsports),
    CATALOG("Catalog", "B", Icons.Default.Download),
    DIAGNOSTICS("Diagnostics", "G", Icons.Default.Info)
}

class MainActivity : ComponentActivity() {

    private val app by lazy { NyawitersMBGApplication.instance }
    private val scanner by lazy { GameScanner(this) { app.privilegedClient.rootDriverManager.getStagedRootPackages() } }
    private val orchestrator by lazy {
        PatchOrchestrator(
            this,
            app.privilegedClient,
            app.driverManager,
            app.driverDownloader
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContent {
            NyawitersMBGTheme {
                MainContent()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        lifecycleScope.launch {
            app.privilegedClient.refreshCapabilities()
        }
    }

    @Composable
    private fun MainContent() {
        var currentScreen by rememberSaveable { mutableStateOf(Screen.GAMES) }

        val shizukuState by app.privilegedClient.shizukuState.collectAsState()
        val rootStatus by app.privilegedClient.rootStatus.collectAsState()
        val operatingMode by app.privilegedClient.operatingMode.collectAsState()
        val modePreference by app.privilegedClient.modePreference.collectAsState()

        var detectedGpu by remember { mutableStateOf(GpuDetector.detect()) }

        var games by remember { mutableStateOf<List<GameApp>>(emptyList()) }
        var isGamesLoading by remember { mutableStateOf(false) }

        var catalogDrivers by remember { mutableStateOf<List<DriverMetadata>>(emptyList()) }
        var isCatalogLoading by remember { mutableStateOf(false) }
        val downloadingMap = remember { mutableStateMapOf<String, Int>() }

        var selectedGamePackage by rememberSaveable { mutableStateOf<String?>(null) }
        val selectedGame = remember(games, selectedGamePackage) {
            selectedGamePackage?.let { pkg ->
                games.find { it.packageName == pkg }
            }
        }

        var patchProgressStep by remember { mutableStateOf<String?>(null) }
        var patchProgressPercent by remember { mutableFloatStateOf(0f) }

        val storageLauncher = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.StartActivityForResult()
        ) {}

        fun requestStoragePermission() {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION
                    ).apply {
                        data = Uri.parse("package:$packageName")
                    }
                    storageLauncher.launch(intent)
                } catch (e: Exception) {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION
                    )
                    storageLauncher.launch(intent)
                }
            }
        }

        var includeSystemApps by rememberSaveable { mutableStateOf(false) }

        fun loadGames(includeSystem: Boolean = includeSystemApps) {
            lifecycleScope.launch {
                isGamesLoading = true
                games = scanner.scanGames(includeAllApps = includeSystem)
                isGamesLoading = false
            }
        }

        fun loadCatalog() {
            lifecycleScope.launch {
                isCatalogLoading = true
                catalogDrivers = app.catalogRepository.fetchAllSources()
                isCatalogLoading = false
            }
        }

        LaunchedEffect(Unit) {
            withContext(Dispatchers.IO) {
                detectedGpu = GpuDetector.detect()
            }
            app.privilegedClient.refreshCapabilities()
            loadGames()
            loadCatalog()
        }

        Scaffold(
            containerColor = BgDark
        ) { outerPadding ->

            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(outerPadding)
            ) {

                // LEFT VERTICAL BRANDING AND NAVIGATION
                Column(
                    modifier = Modifier
                        .width(76.dp)
                        .fillMaxHeight()
                        .background(SurfaceDark)
                        .padding(vertical = 12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {

                    // Connected-style MBG monogram
                    Text(
                        text = "MBG",
                        fontSize = 25.sp,
                        fontWeight = FontWeight.Black,
                        letterSpacing = (-2.5).sp,
                        color = PrimaryNeon,
                        maxLines = 1
                    )

                    Spacer(modifier = Modifier.height(8.dp))

                    Text(
                        text = "NyawitersMBG",
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Bold,
                        color = TextPrimary,
                        textAlign = TextAlign.Center,
                        lineHeight = 11.sp
                    )

                    Text(
                        text = "Created by",
                        fontSize = 8.sp,
                        color = TextSecondary
                    )

                    Text(
                        text = "@synarwar",
                        fontSize = 8.sp,
                        color = PrimaryNeon
                    )

                    Spacer(modifier = Modifier.height(28.dp))

                    HorizontalDivider(
                        modifier = Modifier.width(42.dp),
                        color = TraySilver.copy(alpha = 0.45f)
                    )

                    Spacer(modifier = Modifier.height(18.dp))

                    Screen.entries.forEach { screen ->
                        val selected = currentScreen == screen

                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 7.dp, vertical = 5.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(
                                    if (selected) SurfaceVariantDark
                                    else Color.Transparent
                                )
                                .clickable {
                                    currentScreen = screen
                                }
                                .padding(vertical = 12.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Icon(
                                imageVector = screen.icon,
                                contentDescription = screen.title,
                                tint = if (selected) PrimaryNeon else TextSecondary,
                                modifier = Modifier.size(21.dp)
                            )

                            Spacer(modifier = Modifier.height(5.dp))

                            Text(
                                text = screen.shortTitle,
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (selected) TextPrimary else TextSecondary
                            )

                        }
                    }

                    Spacer(modifier = Modifier.weight(1f))

                    val uriHandler = LocalUriHandler.current

                    Text(
                        text = "Donate me",
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Bold,
                        color = PrimaryNeon,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .clickable {
                                uriHandler.openUri("https://saweria.co/synarwars")
                            }
                            .padding(5.dp)
                    )

                }

                // MAIN SCREEN CONTENT
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                ) {
                    when (currentScreen) {
                        Screen.GAMES -> GamesScreen(
                            games = games,
                            isLoading = isGamesLoading,
                            detectedGpu = detectedGpu,
                            operatingMode = operatingMode,
                            rootStatus = rootStatus,
                            shizukuState = shizukuState,
                            modePreference = modePreference,
                            onChangeModePreference = { pref ->
                                app.privilegedClient.setModePreference(pref)
                            },
                            includeSystemApps = includeSystemApps,
                            onToggleSystemApps = {
                                includeSystemApps = it
                                loadGames(it)
                            },
                            onRefresh = {
                                lifecycleScope.launch {
                                    app.privilegedClient.refreshCapabilities()
                                    loadGames(includeSystemApps)
                                }
                            },
                            onRequestShizuku = {
                                lifecycleScope.launch {
                                    if (app.privilegedClient.checkStatus() == dev.nyawit.mbg.privileged.ShizukuState.UNAVAILABLE) {
                                        val shizukuIntent = packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
                                        if (shizukuIntent != null) {
                                            startActivity(shizukuIntent)
                                        } else {
                                            Toast.makeText(
                                                this@MainActivity,
                                                "Install and start Shizuku, then return here and grant NyawitersMBG permission.",
                                                Toast.LENGTH_LONG
                                            ).show()
                                        }
                                    } else {
                                        val granted = app.privilegedClient.requestPermission()
                                        app.privilegedClient.refreshCapabilities()
                                        if (!granted) {
                                            Toast.makeText(
                                                this@MainActivity,
                                                "Shizuku permission was not granted. Authorize NyawitersMBG in Shizuku and refresh.",
                                                Toast.LENGTH_LONG
                                            ).show()
                                        }
                                    }
                                }
                            },
                            onRequestStorage = {
                                requestStoragePermission()
                            },
                            onSelectGame = {
                                selectedGamePackage = it.packageName
                            }
                        )

                        Screen.CATALOG -> CatalogScreen(
                            drivers = catalogDrivers,
                            sources = DriverCatalogRepository.DEFAULT_SOURCES,
                            detectedGpu = detectedGpu,
                            isLoading = isCatalogLoading,
                            downloadingMap = downloadingMap,
                            onRefresh = {
                                loadCatalog()
                            },
                            onDownloadDriver = { driver ->
                                lifecycleScope.launch {
                                    app.driverDownloader.downloadDriver(driver).collect { progress ->
                                        when (progress) {
                                            is DownloadProgress.Progress -> {
                                                downloadingMap[driver.id] = progress.percentage
                                            }

                                            is DownloadProgress.Completed -> {
                                                downloadingMap.remove(driver.id)
                                                Toast.makeText(
                                                    this@MainActivity,
                                                    "Downloaded ${driver.name}",
                                                    Toast.LENGTH_SHORT
                                                ).show()
                                                loadCatalog()
                                            }

                                            is DownloadProgress.Failed -> {
                                                downloadingMap.remove(driver.id)
                                                Toast.makeText(
                                                    this@MainActivity,
                                                    "Download failed: ${progress.error.message}",
                                                    Toast.LENGTH_LONG
                                                ).show()
                                            }
                                        }
                                    }
                                }
                            },
                            onImportZip = { uri ->
                                lifecycleScope.launch {
                                    val displayName = contentResolver.query(
                                        uri,
                                        arrayOf(OpenableColumns.DISPLAY_NAME),
                                        null,
                                        null,
                                        null
                                    )?.use { cursor ->
                                        if (cursor.moveToFirst()) cursor.getString(0) else null
                                    } ?: "driver.zip"
                                    val safeName = java.io.File(displayName).name
                                    val importName = "custom_${System.currentTimeMillis()}_$safeName"
                                    val res = app.driverManager.importDriverFromUri(uri, importName)

                                    if (res.isSuccess) {
                                        Toast.makeText(
                                            this@MainActivity,
                                            "Custom driver imported!",
                                            Toast.LENGTH_SHORT
                                        ).show()
                                        loadCatalog()
                                    } else {
                                        Toast.makeText(
                                            this@MainActivity,
                                            "Failed: ${res.exceptionOrNull()?.message}",
                                            Toast.LENGTH_LONG
                                        ).show()
                                    }
                                }
                            }
                        )

                        Screen.DIAGNOSTICS -> DiagnosticsScreen(
                            detectedGpu = detectedGpu,
                            operatingMode = operatingMode,
                            rootStatus = rootStatus,
                            shizukuState = shizukuState,
                            modePreference = modePreference,
                            onChangeModePreference = { pref ->
                                app.privilegedClient.setModePreference(pref)
                            },
                            privilegedClient = app.privilegedClient
                        )
                    }

                    // Persistent watermark
                    Text(
                        text = "@synarwars",
                        maxLines = 1,
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .graphicsLayer {
                                rotationZ = -90f
                            }
                            .padding(end = 2.dp)
                    )

                    // Game detail sheet
                    selectedGame?.let { game ->
                        GameDetailSheet(
                            game = game,
                            availableDrivers = catalogDrivers,
                            detectedGpu = detectedGpu,
                            isRootMode = rootStatus.isRootAvailable,
                            privilegedClient = app.privilegedClient,
                            onDismiss = {
                                selectedGamePackage = null
                            },
                            onPatchGame = { targetGame, driver ->
                                selectedGamePackage = null
                                lifecycleScope.launch {
                                    patchProgressStep = "Applying per-app Vulkan driver..."
                                    patchProgressPercent = 0.05f
                                    val res = orchestrator.patchAndInstallGame(targetGame, driver) { step, progress ->
                                        patchProgressStep = step
                                        patchProgressPercent = progress
                                    }
                                    patchProgressStep = null
                                    if (res.isSuccess) {
                                        Toast.makeText(
                                            this@MainActivity,
                                            "Driver staged for ${targetGame.appName}. Restart the game to initialize Zygisk Vulkan loading.",
                                            Toast.LENGTH_LONG
                                        ).show()
                                        app.privilegedClient.refreshCapabilities()
                                        loadGames()
                                    } else {
                                        Toast.makeText(
                                            this@MainActivity,
                                            "Driver apply failed: ${res.exceptionOrNull()?.message}",
                                            Toast.LENGTH_LONG
                                        ).show()
                                    }
                                }
                            },
                            onUnpatchGame = { targetGame ->
                                selectedGamePackage = null

                                lifecycleScope.launch {
                                    patchProgressStep = "Restoring stock configuration..."
                                    patchProgressPercent = 0.1f

                                    val res = orchestrator.unpatchGame(targetGame) { step, progress ->
                                        patchProgressStep = step
                                        patchProgressPercent = progress
                                    }

                                    patchProgressStep = null

                                    if (res.isSuccess) {
                                        Toast.makeText(
                                            this@MainActivity,
                                            "Restored stock configuration for ${targetGame.appName}",
                                            Toast.LENGTH_SHORT
                                        ).show()

                                        app.privilegedClient.refreshCapabilities()
                                        loadGames()
                                        loadCatalog()
                                    } else {
                                        Toast.makeText(
                                            this@MainActivity,
                                            "Restore failed: ${res.exceptionOrNull()?.message}",
                                            Toast.LENGTH_LONG
                                        ).show()
                                    }
                                }
                            }
                        )
                    }

                    // Progress modal
                    patchProgressStep?.let { step ->
                        ProgressModal(
                            step = step,
                            progress = patchProgressPercent,
                            onDismiss = {}
                        )
                    }
                }
            }
        }
    }
}
