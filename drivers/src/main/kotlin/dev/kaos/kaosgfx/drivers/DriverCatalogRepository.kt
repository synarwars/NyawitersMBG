package dev.nyawit.mbg.drivers

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import okhttp3.Cache
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

class DriverCatalogRepository(private val context: Context) {

    companion object {
        private const val TAG = "NyawitersMBG-Catalog"
        private const val USER_AGENT = "NyawitersMBG-DriverCatalog/1.0"

        val DEFAULT_SOURCES = listOf(
            DriverSource("banners", "Banners Turnip", "The412Banner", "Banners-Turnip"),
            DriverSource("k11mch1", "K11MCH1 Drivers", "K11MCH1", "AdrenoToolsDrivers"),
            DriverSource("whitebelyash", "Whitebelyash Turnip", "whitebelyash", "AdrenoToolsDrivers"),
            DriverSource("stevenmxz", "StevenMXZ Drivers", "StevenMXZ", "Adreno-Tools-Drivers"),
            DriverSource("mrpurple", "MrPurple Turnip", "MrPurple666", "purple-turnip")
        )
    }

    private val cacheDir = File(context.cacheDir, "catalog_http_cache").apply { mkdirs() }
    private val client = OkHttpClient.Builder()
        .cache(Cache(cacheDir, 20L * 1024 * 1024))
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val storageDir get() = DriverStorage.getDriversDir(context)

    private fun getCatalogCacheFile(): File {
        val sharedDir = DriverStorage.getDriversDir(context)
        return File(sharedDir, "catalog_cache.json")
    }

    private fun loadPersistentCatalogCache(): MutableList<DriverMetadata> {
        val file = getCatalogCacheFile()
        if (file.exists() && file.canRead()) {
            try {
                val text = file.readText()
                val rawList = json.decodeFromString<List<DriverMetadata>>(text)
                // Re-enrich any legacy cached entries that predate GpuSupport metadata
                val siblingGroups = rawList.groupBy { "${it.sourceRepo}_${it.version}" }
                return rawList.map { item ->
                    if (item.gpuSupport.confidence == SupportConfidence.UNVERIFIED) {
                        val siblings = siblingGroups["${item.sourceRepo}_${item.version}"]
                            ?.map { it.fileName }
                            .orEmpty()
                        val parsedSupport = GpuSupportParser.parse(
                            assetName = item.fileName,
                            releaseName = item.name,
                            tagName = item.version,
                            bodyText = item.description,
                            sourceRepo = item.sourceRepo,
                            siblingAssetNames = siblings
                        )
                        val parsedType = GpuSupportParser.inferDriverType(
                            assetName = item.fileName,
                            releaseName = item.name,
                            bodyText = item.description,
                            libraryName = item.libraryName
                        )
                        item.copy(gpuSupport = parsedSupport, driverType = parsedType)
                    } else {
                        item
                    }
                }.toMutableList()
            } catch (e: Exception) {
                Log.w(TAG, "Failed reading catalog cache: ${e.message}")
            }
        }
        return mutableListOf()
    }

    private fun savePersistentCatalogCache(drivers: List<DriverMetadata>) {
        try {
            val file = getCatalogCacheFile()
            val text = json.encodeToString(drivers)
            file.writeText(text)
        } catch (e: Exception) {
            Log.w(TAG, "Failed saving catalog cache: ${e.message}")
        }
    }

    suspend fun fetchAllSources(sources: List<DriverSource> = DEFAULT_SOURCES): List<DriverMetadata> = withContext(Dispatchers.IO) {
        val allDrivers = mutableListOf<DriverMetadata>()
        val cachedCatalog = loadPersistentCatalogCache()
        val builtin = getBuiltinCatalog()

        for (source in sources) {
            if (!source.isEnabled) continue
            try {
                val drivers = fetchReleasesForSource(source)
                if (drivers.isNotEmpty()) {
                    allDrivers.addAll(drivers)
                } else {
                    // Fall back to cached drivers for this source if rate limited or network failure
                    val cachedForSource = cachedCatalog.filter {
                        it.sourceRepo.equals("${source.repoOwner}/${source.repoName}", ignoreCase = true) ||
                        it.id.startsWith(source.id, ignoreCase = true)
                    }
                    if (cachedForSource.isNotEmpty()) {
                        allDrivers.addAll(cachedForSource)
                    } else {
                        val builtinForSource = builtin.filter {
                            it.sourceRepo.equals("${source.repoOwner}/${source.repoName}", ignoreCase = true) ||
                            it.id.startsWith(source.id, ignoreCase = true)
                        }
                        allDrivers.addAll(builtinForSource)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to fetch from ${source.name} (${source.repoOwner}/${source.repoName})", e)
                val fallbackForSource = cachedCatalog.filter {
                    it.sourceRepo.equals("${source.repoOwner}/${source.repoName}", ignoreCase = true) ||
                    it.id.startsWith(source.id, ignoreCase = true)
                }.ifEmpty {
                    builtin.filter {
                        it.sourceRepo.equals("${source.repoOwner}/${source.repoName}", ignoreCase = true) ||
                        it.id.startsWith(source.id, ignoreCase = true)
                    }
                }
                allDrivers.addAll(fallbackForSource)
            }
        }

        // Add built-in fallback/cached entries if list is empty
        if (allDrivers.isEmpty()) {
            allDrivers.addAll(cachedCatalog.ifEmpty { builtin })
        }

        // Deduplicate by ID
        val distinctDrivers = allDrivers.distinctBy { it.id }.toMutableList()

        // ALWAYS include all locally installed/downloaded drivers from storageDir
        val localInstalled = getInstalledDrivers()
        for (local in localInstalled) {
            if (distinctDrivers.none { it.fileName.equals(local.fileName, ignoreCase = true) }) {
                distinctDrivers.add(local)
            }
        }

        // Save updated cache
        savePersistentCatalogCache(distinctDrivers)

        // Mark installed status
        markInstalledDrivers(distinctDrivers)
        distinctDrivers
    }

    suspend fun fetchReleasesForSource(source: DriverSource): List<DriverMetadata> = withContext(Dispatchers.IO) {
        val baseUrl = "https://api.github.com/repos/${source.repoOwner}/${source.repoName}/releases"
        val drivers = mutableListOf<DriverMetadata>()
        var page = 1
        while (page <= 3) {
            val request = Request.Builder()
                .url("$baseUrl?per_page=100&page=$page")
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/vnd.github.v3+json")
                .build()
            val response = client.newCall(request).execute()
            if (!response.isSuccessful) {
                Log.w(TAG, "GitHub API returned ${response.code} for ${source.repoName} page $page")
                response.close()
                if (page == 1) return@withContext emptyList()
                break
            }
            val bodyString = response.body?.string()
            response.close()
            if (bodyString.isNullOrBlank()) break
            val releasesArray = json.parseToJsonElement(bodyString).jsonArray
            if (releasesArray.isEmpty()) break

            for (releaseElement in releasesArray) {
                val releaseObj = releaseElement.jsonObject
                val releaseName = releaseObj["name"]?.jsonPrimitive?.contentOrNull
                    ?: releaseObj["tag_name"]?.jsonPrimitive?.content ?: "Release"
                val tagName = releaseObj["tag_name"]?.jsonPrimitive?.content ?: ""
                val bodyText = releaseObj["body"]?.jsonPrimitive?.contentOrNull ?: ""
                val publishedAt = releaseObj["published_at"]?.jsonPrimitive?.contentOrNull ?: ""
                val assetsArray = releaseObj["assets"]?.jsonArray ?: continue
                val acceptedArchive = { name: String ->
                    listOf(".zip", ".adpkg", ".apk").any { name.endsWith(it, ignoreCase = true) }
                }
                val siblingAssetNames = assetsArray.mapNotNull { element ->
                    element.jsonObject["name"]?.jsonPrimitive?.contentOrNull?.takeIf(acceptedArchive)
                }
                for (assetElement in assetsArray) {
                    val assetObj = assetElement.jsonObject
                    val fileName = assetObj["name"]?.jsonPrimitive?.content ?: continue
                    if (!acceptedArchive(fileName)) continue
                    val downloadUrl = assetObj["browser_download_url"]?.jsonPrimitive?.content ?: continue
                    val size = assetObj["size"]?.jsonPrimitive?.longOrNull ?: 0L
                    val id = "${source.id}_${tagName}_${fileName.substringBeforeLast(".")}"
                        .replace("[^a-zA-Z0-9._-]".toRegex(), "_")
                    val inferredLibName = if (
                        fileName.contains("adreno", ignoreCase = true) &&
                        !fileName.contains("turnip", ignoreCase = true)
                    ) "vkgsl.so" else "libvulkan_freedreno.so"
                    val gpuSupport = GpuSupportParser.parse(
                        assetName = fileName,
                        releaseName = releaseName,
                        tagName = tagName,
                        bodyText = bodyText,
                        sourceRepo = "${source.repoOwner}/${source.repoName}",
                        siblingAssetNames = siblingAssetNames
                    )
                    val driverType = GpuSupportParser.inferDriverType(
                        assetName = fileName,
                        releaseName = releaseName,
                        bodyText = bodyText,
                        libraryName = inferredLibName
                    )
                    drivers += DriverMetadata(
                        id = id,
                        name = "$releaseName - $fileName",
                        version = tagName,
                        author = source.repoOwner,
                        description = bodyText.take(240),
                        downloadUrl = downloadUrl,
                        fileName = fileName,
                        fileSize = size,
                        libraryName = inferredLibName,
                        sourceRepo = "${source.repoOwner}/${source.repoName}",
                        releaseDate = publishedAt,
                        gpuSupport = gpuSupport,
                        driverType = driverType
                    )
                }
            }
            if (releasesArray.size < 100) break
            page++
        }
        drivers
    }

    fun markInstalledDrivers(drivers: List<DriverMetadata>) {
        val dir = storageDir
        val installedFiles = dir.listFiles { _, name -> listOf(".zip", ".adpkg", ".apk").any { name.endsWith(it, ignoreCase = true) } } ?: emptyArray()
        val installedMap = installedFiles.associateBy { it.name.lowercase() }

        for (driver in drivers) {
            val localZip = installedMap[driver.fileName.lowercase()]
                ?: installedFiles.firstOrNull { file ->
                    file.name.equals(driver.fileName, ignoreCase = true) ||
                    file.name.contains(driver.id, ignoreCase = true) ||
                    (driver.fileName.isNotBlank() && file.name.contains(driver.fileName.substringBeforeLast("."), ignoreCase = true))
                }

            if (localZip != null && localZip.exists()) {
                driver.isInstalled = true
                driver.localPath = localZip.absolutePath
                driver.artifactInventory = DriverArtifactScanner.scan(localZip)
                val discoveredLibrary = driver.artifactInventory.metadataFields.entries
                    .firstOrNull { it.key.substringAfterLast(':').substringAfterLast('.').equals("libraryName", true) }
                    ?.value?.trim()
                if (!discoveredLibrary.isNullOrBlank()) driver.libraryName = discoveredLibrary
                driver.gpuSupport = GpuSupportParser.parse(
                    assetName = driver.fileName,
                    releaseName = driver.name,
                    tagName = driver.version,
                    bodyText = driver.description + " " + driver.artifactInventory.metadataFields.values.joinToString(" ") + " " + driver.artifactInventory.textContents.values.joinToString(" "),
                    sourceRepo = driver.sourceRepo
                )
            } else {
                driver.isInstalled = false
                driver.localPath = null
            }
        }
    }

    fun getInstalledDrivers(): List<DriverMetadata> {
        val list = mutableListOf<DriverMetadata>()
        val files = storageDir.listFiles { _, name -> listOf(".zip", ".adpkg", ".apk").any { name.endsWith(it, ignoreCase = true) } } ?: return emptyList()
        for (file in files) {
            val id = file.nameWithoutExtension
            var metaName = file.name
            var metaDesc = ""
            var metaVersion = "local"
            var metaAuthor = "Custom / Installed"
            var metaLib = "libvulkan_freedreno.so"
            try {
                java.util.zip.ZipFile(file).use { zip ->
                    val entry = zip.getEntry("meta.json")
                    if (entry != null) {
                        val metaStr = zip.getInputStream(entry).bufferedReader().readText()
                        val obj = json.parseToJsonElement(metaStr).jsonObject
                        obj["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let { metaName = it }
                        obj["description"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let { metaDesc = it }
                        obj["driverVersion"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let { metaVersion = it }
                        obj["author"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let { metaAuthor = it }
                        obj["libraryName"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let { metaLib = it }
                    }
                }
            } catch (_: Exception) {
            }
            val inventory = DriverArtifactScanner.scan(file)
            fun metadataValue(field: String): String? = inventory.metadataFields.entries
                .asSequence()
                .filter { it.key.substringAfterLast(':').substringAfterLast('.').equals(field, true) }
                .sortedBy { if (it.key.startsWith("meta.json:", true)) 0 else 1 }
                .map { it.value.trim() }
                .firstOrNull { it.isNotBlank() }

            metadataValue("name")?.let { metaName = it }
            metadataValue("description")?.let { metaDesc = it }
            metadataValue("driverVersion")?.let { metaVersion = it }
            metadataValue("author")?.let { metaAuthor = it }
            metadataValue("libraryName")?.let { metaLib = it }
            val support = GpuSupportParser.parse(
                assetName = file.name,
                releaseName = metaName,
                tagName = metaVersion,
                bodyText = metaDesc + " " + inventory.metadataFields.values.joinToString(" ") + " " + inventory.textContents.values.joinToString(" ")
            )
            val driverType = GpuSupportParser.inferDriverType(
                assetName = file.name,
                releaseName = metaName,
                bodyText = metaDesc,
                libraryName = metaLib
            )
            list.add(
                DriverMetadata(
                    id = id,
                    name = metaName,
                    version = metaVersion,
                    author = metaAuthor,
                    description = metaDesc,
                    downloadUrl = "",
                    fileName = file.name,
                    fileSize = file.length(),
                    libraryName = metaLib,
                    gpuSupport = support,
                    driverType = driverType,
                    isInstalled = true,
                    localPath = file.absolutePath,
                    artifactInventory = inventory
                )
            )
        }
        return list
    }

    private fun getBuiltinCatalog(): List<DriverMetadata> {
        return listOf(
            DriverMetadata(
                id = "stevenmxz_v27.0.0-R1_Turnip_Gen8_V38",
                name = "Mesa Turnip driver v27.0.0-R1 (Gen 8 V38) - Turnip_Gen8_V38.zip",
                version = "v27.0.0-R1",
                author = "StevenMXZ",
                description = "Turnip driver built from latest mesa commit for A8xx GPUs (a840, a830, a829, a825, 810).",
                downloadUrl = "https://github.com/StevenMXZ/Adreno-Tools-Drivers/releases/download/v27.0.0-R1/Turnip_Gen8_V38.zip",
                fileName = "Turnip_Gen8_V38.zip",
                fileSize = 2784405L,
                libraryName = "libvulkan_freedreno.so",
                sourceRepo = "StevenMXZ/Adreno-Tools-Drivers",
                gpuSupport = GpuSupport(
                    supportedGens = setOf(AdrenoGen.A8XX),
                    specificModels = setOf(810, 825, 829, 830, 840),
                    confidence = SupportConfidence.EXPLICIT,
                    note = "Adreno 8xx (Gen 8) Turnip build"
                ),
                driverType = DriverType.TURNIP
            ),
            DriverMetadata(
                id = "banners_turnip_25.0.0_r12",
                name = "Turnip Mesa 25.0.0 (Banners R12)",
                version = "v25.0.0-r12",
                author = "The412Banner",
                description = "Optimized Mesa Turnip driver for Adreno 7xx/6xx with Android 15/16 support.",
                downloadUrl = "https://github.com/The412Banner/Banners-Turnip/releases/download/v25.0.0-r12/turnip_25.0.0_r12.zip",
                fileName = "turnip_25.0.0_r12.zip",
                fileSize = 14500000L,
                libraryName = "libvulkan_freedreno.so",
                sourceRepo = "The412Banner/Banners-Turnip",
                gpuSupport = GpuSupport(
                    supportedGens = setOf(AdrenoGen.A6XX, AdrenoGen.A7XX),
                    confidence = SupportConfidence.EXPLICIT,
                    note = "Adreno 6xx & 7xx build"
                ),
                driverType = DriverType.TURNIP
            ),
            DriverMetadata(
                id = "k11mch1_turnip_v24.3.0",
                name = "Turnip v24.3.0-devel (K11MCH1)",
                version = "v24.3.0",
                author = "K11MCH1",
                description = "Turnip Vulkan driver compiled with aggressive performance optimizations.",
                downloadUrl = "https://github.com/K11MCH1/AdrenoToolsDrivers/releases/download/v24.3.0/turnip-v24.3.0.zip",
                fileName = "turnip-v24.3.0.zip",
                fileSize = 13800000L,
                libraryName = "libvulkan_freedreno.so",
                sourceRepo = "K11MCH1/AdrenoToolsDrivers",
                gpuSupport = GpuSupport(
                    supportedGens = setOf(AdrenoGen.A6XX, AdrenoGen.A7XX),
                    confidence = SupportConfidence.TENTATIVE,
                    note = "Pre-Gen8 Turnip build (A6xx/A7xx)"
                ),
                driverType = DriverType.TURNIP
            ),
            DriverMetadata(
                id = "whitebelyash_turnip_mesa_24.2",
                name = "Turnip Mesa 24.2.0 (Whitebelyash)",
                version = "v24.2.0",
                author = "whitebelyash",
                description = "Turnip driver with Adreno 750 / Snapdragon 8 Gen 3 pipeline bug fixes.",
                downloadUrl = "https://github.com/whitebelyash/AdrenoToolsDrivers/releases/download/v24.2.0/turnip-mesa-24.2.0.zip",
                fileName = "turnip-mesa-24.2.0.zip",
                fileSize = 14200000L,
                libraryName = "libvulkan_freedreno.so",
                sourceRepo = "whitebelyash/AdrenoToolsDrivers",
                gpuSupport = GpuSupport(
                    supportedGens = setOf(AdrenoGen.A7XX),
                    confidence = SupportConfidence.EXPLICIT,
                    note = "Adreno 7xx build"
                ),
                driverType = DriverType.TURNIP
            ),
            DriverMetadata(
                id = "mrpurple_vturnip_mrpurple_T30-toasted.adpkg_turnip_mrpurple_T30-toasted.adpkg",
                name = "turnip_mrpurple_T30-toasted.adpkg - turnip_mrpurple_T30-toasted.adpkg.zip",
                version = "vturnip_mrpurple_T30-toasted.adpkg",
                author = "MrPurple666",
                description = "Unified: A6XX, A7XX, A8XX. Turnip Mesa T30 driver with optimized pipeline support.",
                downloadUrl = "https://github.com/MrPurple666/purple-turnip/releases/download/vturnip_mrpurple_T30-toasted.adpkg/turnip_mrpurple_T30-toasted.adpkg.zip",
                fileName = "turnip_mrpurple_T30-toasted.adpkg.zip",
                fileSize = 3713730L,
                libraryName = "libvulkan_freedreno.so",
                sourceRepo = "MrPurple666/purple-turnip",
                gpuSupport = GpuSupport(
                    supportedGens = setOf(AdrenoGen.A6XX, AdrenoGen.A7XX, AdrenoGen.A8XX),
                    confidence = SupportConfidence.EXPLICIT,
                    note = "Unified A6xx, A7xx, A8xx build"
                ),
                driverType = DriverType.TURNIP
            ),
            DriverMetadata(
                id = "mrpurple_vturnip_mrpurple_T29-toasted.adpkg_turnip_mrpurple_T29-toasted.adpkg",
                name = "turnip_mrpurple_T29-toasted.adpkg - turnip_mrpurple_T29-toasted.adpkg.zip",
                version = "vturnip_mrpurple_T29-toasted.adpkg",
                author = "MrPurple666",
                description = "Unified: A6XX, A7XX, A8XX. Turnip Mesa T29 driver with optimized pipeline support.",
                downloadUrl = "https://github.com/MrPurple666/purple-turnip/releases/download/vturnip_mrpurple_T29-toasted.adpkg/turnip_mrpurple_T29-toasted.adpkg.zip",
                fileName = "turnip_mrpurple_T29-toasted.adpkg.zip",
                fileSize = 3680000L,
                libraryName = "libvulkan_freedreno.so",
                sourceRepo = "MrPurple666/purple-turnip",
                gpuSupport = GpuSupport(
                    supportedGens = setOf(AdrenoGen.A6XX, AdrenoGen.A7XX, AdrenoGen.A8XX),
                    confidence = SupportConfidence.EXPLICIT,
                    note = "Unified A6xx, A7xx, A8xx build"
                ),
                driverType = DriverType.TURNIP
            ),
            DriverMetadata(
                id = "mrpurple_vturnip_mrpurple_T28-toasted.adpkg_turnip_mrpurple_T28-toasted.adpkg",
                name = "turnip_mrpurple_T28-toasted.adpkg - turnip_mrpurple_T28-toasted.adpkg.zip",
                version = "vturnip_mrpurple_T28-toasted.adpkg",
                author = "MrPurple666",
                description = "Unified: A6XX, A7XX, A8XX. Turnip Mesa T28 driver with optimized pipeline support.",
                downloadUrl = "https://github.com/MrPurple666/purple-turnip/releases/download/vturnip_mrpurple_T28-toasted.adpkg/turnip_mrpurple_T28-toasted.adpkg.zip",
                fileName = "turnip_mrpurple_T28-toasted.adpkg.zip",
                fileSize = 3650000L,
                libraryName = "libvulkan_freedreno.so",
                sourceRepo = "MrPurple666/purple-turnip",
                gpuSupport = GpuSupport(
                    supportedGens = setOf(AdrenoGen.A6XX, AdrenoGen.A7XX, AdrenoGen.A8XX),
                    confidence = SupportConfidence.EXPLICIT,
                    note = "Unified A6xx, A7xx, A8xx build"
                ),
                driverType = DriverType.TURNIP
            ),
            DriverMetadata(
                id = "k11mch1_v840_Qualcomm_840_adpkg",
                name = "Qualcomm Driver v840 - Qualcomm_840_adpkg.zip",
                version = "v840",
                author = "K11MCH1",
                description = "Stock Qualcomm Proprietary Adreno Driver v840 package.",
                downloadUrl = "https://github.com/K11MCH1/AdrenoToolsDrivers/releases/download/v840/Qualcomm_840_adpkg.zip",
                fileName = "Qualcomm_840_adpkg.zip",
                fileSize = 17385120L,
                libraryName = "vkgsl.so",
                sourceRepo = "K11MCH1/AdrenoToolsDrivers",
                gpuSupport = GpuSupport(
                    supportedGens = setOf(AdrenoGen.A7XX, AdrenoGen.A8XX),
                    confidence = SupportConfidence.TENTATIVE,
                    note = "Qualcomm v840 blob"
                ),
                driverType = DriverType.QUALCOMM_BLOB
            ),
            DriverMetadata(
                id = "k11mch1_v837_Qualcomm_837_adpkg",
                name = "Qualcomm Driver v837 - Qualcomm_837_adpkg.zip",
                version = "v837",
                author = "K11MCH1",
                description = "Stock Qualcomm Proprietary Adreno Driver v837 package.",
                downloadUrl = "https://github.com/K11MCH1/AdrenoToolsDrivers/releases/download/v837/Qualcomm_837_adpkg.zip",
                fileName = "Qualcomm_837_adpkg.zip",
                fileSize = 17200000L,
                libraryName = "vkgsl.so",
                sourceRepo = "K11MCH1/AdrenoToolsDrivers",
                gpuSupport = GpuSupport(
                    supportedGens = setOf(AdrenoGen.A7XX, AdrenoGen.A8XX),
                    confidence = SupportConfidence.TENTATIVE,
                    note = "Qualcomm v837 blob"
                ),
                driverType = DriverType.QUALCOMM_BLOB
            )
        )
    }
}
