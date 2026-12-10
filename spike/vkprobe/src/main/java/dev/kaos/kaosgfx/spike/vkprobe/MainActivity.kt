package dev.nyawit.mbg.spike.vkprobe

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipInputStream

class MainActivity : Activity() {

    companion object {
        private const val TAG = "VKPROBE_UI"

        init {
            System.loadLibrary("vkprobe")
        }
    }

    private external fun runProbe(
        hookLibDir: String,
        customDriverDir: String,
        customDriverName: String
    ): String

    private external fun runStandardVulkanProbe(): String

    private lateinit var statusCard: LinearLayout
    private lateinit var driverTitleText: TextView
    private lateinit var driverDetailsText: TextView
    private lateinit var verdictBadge: TextView
    private lateinit var configDetailsText: TextView
    private lateinit var rawLogText: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#080B10"))
            setPadding(32, 48, 32, 48)
        }

        // Header
        val headerText = TextView(this).apply {
            text = "⚡ NyawitersMBG Vulkan Pipeline Probe"
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#00E5FF"))
        }
        root.addView(headerText)

        // Status Card
        statusCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#121824"))
            setPadding(28, 28, 28, 28)
            val params = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 24, 0, 24) }
            layoutParams = params
        }

        verdictBadge = TextView(this).apply {
            text = "Probing Vulkan Driver..."
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.YELLOW)
            setPadding(0, 0, 0, 12)
        }
        statusCard.addView(verdictBadge)

        driverTitleText = TextView(this).apply {
            text = "Device: Initializing..."
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
        }
        statusCard.addView(driverTitleText)

        driverDetailsText = TextView(this).apply {
            text = "Driver: Loading..."
            textSize = 13f
            setTextColor(Color.parseColor("#A0ABC0"))
            setPadding(0, 8, 0, 12)
        }
        statusCard.addView(driverDetailsText)

        configDetailsText = TextView(this).apply {
            text = "Staged Config: Checking..."
            textSize = 12f
            setTextColor(Color.parseColor("#718096"))
        }
        statusCard.addView(configDetailsText)

        root.addView(statusCard)

        // Action Buttons Row
        val buttonsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            val params = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, 24) }
            layoutParams = params
        }

        val refreshBtn = Button(this).apply {
            text = "🔄 Re-scan Active Driver"
            setBackgroundColor(Color.parseColor("#00E5FF"))
            setTextColor(Color.BLACK)
            setOnClickListener { runVulkanScan() }
        }
        buttonsRow.addView(refreshBtn)

        root.addView(buttonsRow)

        // Scrollable Log Output
        val scrollView = ScrollView(this).apply {
            val params = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            layoutParams = params
            setBackgroundColor(Color.parseColor("#0A0D14"))
        }

        rawLogText = TextView(this).apply {
            textSize = 11f
            setPadding(20, 20, 20, 20)
            setTextColor(Color.parseColor("#CBD5E0"))
            typeface = Typeface.MONOSPACE
            text = "Logcat output initialized...\n"
        }
        scrollView.addView(rawLogText)
        root.addView(scrollView)

        setContentView(root)

        // Initial scan
        runVulkanScan()
    }

    private fun runVulkanScan() {
        verdictBadge.text = "Running isolated custom-driver validation..."
        verdictBadge.setTextColor(Color.YELLOW)

        Thread {
            try {
                val config = readActiveConfig() ?: extractBundledDriver()
                val customResult = if (config == null) {
                    "SKIPPED: No staged custom-driver configuration was found."
                } else {
                    val driverDir = File(config.driverDir)
                    val driverFile = File(driverDir, config.driverName)
                    if (!driverDir.isDirectory || !driverFile.isFile || !driverFile.canRead()) {
                        "ERROR: Configured custom driver is missing or unreadable: ${driverFile.absolutePath}"
                    } else {
                        runProbe(
                            applicationInfo.nativeLibraryDir ?: filesDir.absolutePath,
                            driverDir.absolutePath,
                            config.driverName
                        )
                    }
                }

                // This second probe is the stock Android loader baseline. It is deliberately
                // separate from the custom loader probe and never changes the system driver.
                val stockResult = runStandardVulkanProbe()
                runOnUiThread {
                    updateUiWithProbeResult(config, customResult, stockResult)
                }
            } catch (e: Throwable) {
                Log.e(TAG, "Error running Vulkan validation", e)
                runOnUiThread {
                    verdictBadge.text = "Validation Error: ${e.message}"
                    verdictBadge.setTextColor(Color.RED)
                    rawLogText.append("\nException during validation: ${e.message}\n${Log.getStackTraceString(e)}")
                }
            }
        }.start()
    }

    private fun updateUiWithProbeResult(config: DriverConfig?, customResult: String, stockResult: String) {
        rawLogText.text = "=== CUSTOM DRIVER LOAD TEST ===\n$customResult\n\n=== STOCK ANDROID VULKAN BASELINE ===\n$stockResult\n"

        val customSucceeded = customResult.startsWith("SUCCESS")
        val customDevice = customResult.lineSequence()
            .firstOrNull { it.trim().startsWith("Device Name:") }
            ?.substringAfter("Device Name:")?.trim().orEmpty()
        val customDriver = customResult.lineSequence()
            .firstOrNull { it.trim().startsWith("Driver Name:") }
            ?.substringAfter("Driver Name:")?.trim().orEmpty()
        val customInfo = customResult.lineSequence()
            .firstOrNull { it.trim().startsWith("Driver Info:") }
            ?.substringAfter("Driver Info:")?.trim().orEmpty()
        val stockDevice = stockResult.lineSequence()
            .firstOrNull { it.trim().startsWith("Device [0]:") }
            ?.substringAfter("Device [0]:")?.trim().orEmpty()

        if (customSucceeded) {
            verdictBadge.text = "CUSTOM DRIVER LOAD AND VULKAN ENUMERATION PASSED"
            verdictBadge.setTextColor(Color.parseColor("#00E676"))
            driverTitleText.text = "Custom Driver Device: ${customDevice.ifBlank { "Detected" }}"
            driverDetailsText.text = "Custom Driver: ${customDriver.ifBlank { "Unknown" }} (${customInfo.ifBlank { "No driver details" }})\nStock baseline: ${stockDevice.ifBlank { "Unavailable" }}"
        } else {
            verdictBadge.text = "CUSTOM DRIVER TEST FAILED OR NOT CONFIGURED"
            verdictBadge.setTextColor(Color.RED)
            driverTitleText.text = "Stock Vulkan Device: ${stockDevice.ifBlank { "Unavailable" }}"
            driverDetailsText.text = customResult.lineSequence().firstOrNull()?.take(240)
                ?: "Custom driver validation did not complete."
        }

        if (config != null) {
            val title = config.driverTitle.ifBlank { config.driverId.ifBlank { "Staged Custom Driver" } }
            configDetailsText.text = "Configured Driver: $title\nTarget Binary: ${config.driverName}\nDriver Directory: ${config.driverDir}"
        } else {
            configDetailsText.text = "Custom Driver: Not configured. Stock baseline only."
        }
    }

    private fun readActiveConfig(): DriverConfig? {
        val candidateFiles = listOf(
            File("/data/local/tmp/nyawitersmbg/$packageName/nyawitersmbg_driver_config.json"),
            File("/sdcard/Android/data/$packageName/files/nyawitersmbg/nyawitersmbg_driver_config.json"),
            File(getExternalFilesDir("nyawitersmbg"), "nyawitersmbg_driver_config.json"),
            File(filesDir, "nyawitersmbg_driver_config.json")
        )

        for (file in candidateFiles) {
            if (file != null && file.exists() && file.canRead()) {
                try {
                    val jsonStr = file.readText()
                    val obj = JSONObject(jsonStr)
                    return DriverConfig(
                        driverDir = obj.optString("driverDir", ""),
                        driverName = obj.optString("driverName", ""),
                        driverId = obj.optString("driverId", ""),
                        driverTitle = obj.optString("driverTitle", "")
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "Config parse error: ${e.message}")
                }
            }
        }
        return null
    }

    private fun extractBundledDriver(): DriverConfig? {
        val targetDir = File(filesDir, "vkprobe-driver")
        if (!targetDir.exists() && !targetDir.mkdirs()) {
            Log.e(TAG, "Unable to create private probe driver directory")
            return null
        }

        val existingLibrary = targetDir.listFiles()
            ?.firstOrNull { it.isFile && it.name.endsWith(".so") && it.name.contains("vulkan", ignoreCase = true) }
        if (existingLibrary == null) {
            try {
                assets.open("turnip_driver.zip").use { asset ->
                    ZipInputStream(asset).use { zip ->
                        var entry = zip.nextEntry
                        while (entry != null) {
                            if (!entry.isDirectory) {
                                // Flatten archive paths into this private test directory; never
                                // allow archive-controlled paths to escape the directory.
                                val simpleName = entry.name.substringAfterLast('/')
                                if (simpleName.isNotBlank() && simpleName != "." && simpleName != "..") {
                                    val output = File(targetDir, simpleName)
                                    FileOutputStream(output).use { stream -> zip.copyTo(stream) }
                                }
                            }
                            zip.closeEntry()
                            entry = zip.nextEntry
                        }
                    }
                }
            } catch (error: Throwable) {
                Log.e(TAG, "Unable to extract bundled Vulkan test driver", error)
                return null
            }
        }

        val metaFile = File(targetDir, "meta.json")
        val metaLibrary = try {
            if (metaFile.isFile) JSONObject(metaFile.readText()).optString("libraryName") else ""
        } catch (_: Throwable) {
            ""
        }
        val library = if (metaLibrary.isNotBlank() && File(targetDir, metaLibrary).isFile) {
            File(targetDir, metaLibrary)
        } else {
            targetDir.listFiles()
                ?.firstOrNull { it.isFile && it.name.endsWith(".so") && it.name.contains("vulkan", ignoreCase = true) }
        } ?: run {
            Log.e(TAG, "Bundled archive contains no Vulkan driver library")
            return null
        }

        return DriverConfig(
            driverDir = targetDir.absolutePath,
            driverName = library.name,
            driverId = "bundled-turnip-probe",
            driverTitle = "Bundled Turnip Validation Driver"
        )
    }

    data class DriverConfig(
        val driverDir: String,
        val driverName: String,
        val driverId: String,
        val driverTitle: String
    )
}
