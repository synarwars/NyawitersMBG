package dev.nyawit.mbg.ui.screens

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalContext
import dev.nyawit.mbg.domain.GameApp
import dev.nyawit.mbg.signing.SigningKeyManager
import dev.nyawit.mbg.ui.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.InputStream

private const val MAX_KEYSTORE_FILE = 10 * 1024 * 1024
private const val MAX_BACKUP_FILE = 25 * 1024 * 1024

private class WipingByteArrayOutputStream : ByteArrayOutputStream() {
    fun wipe() {
        buf.fill(0)
        reset()
    }
}

private fun readLimited(input: InputStream, maximum: Int): ByteArray {
    val output = WipingByteArrayOutputStream()
    val buffer = ByteArray(8192)
    var total = 0

    try {
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            require(total <= maximum) {
                "Ukuran file melebihi batas yang diizinkan"
            }
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    } finally {
        buffer.fill(0)
        output.wipe()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SigningScreen(
    games: List<GameApp>,
    signingKeyManager: SigningKeyManager,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var selectedUri by remember { mutableStateOf<Uri?>(null) }
    var selectedBackupUri by remember { mutableStateOf<Uri?>(null) }
    var alias by remember { mutableStateOf("") }
    var storePassword by remember { mutableStateOf("") }
    var keyPassword by remember { mutableStateOf("") }
    var backupPassword by remember { mutableStateOf("") }
    var format by remember { mutableStateOf("PKCS12") }
    var selectedKeyId by remember { mutableStateOf("") }
    var selectedPackage by remember { mutableStateOf("") }
    var keys by remember {
        mutableStateOf(
            runCatching { signingKeyManager.listImportedKeys() }
                .getOrDefault(emptyList())
        )
    }
    var currentKey by remember { mutableStateOf<SigningKeyManager.ImportedKey?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var isBusy by remember { mutableStateOf(false) }
    var showReplaceConfirmation by remember { mutableStateOf(false) }
    var pendingExportPassphrase by remember { mutableStateOf<CharArray?>(null) }
    var expanded by remember { mutableStateOf(false) }

    DisposableEffect(Unit) {
        onDispose {
            pendingExportPassphrase?.fill('\u0000')
            pendingExportPassphrase = null
        }
    }

    fun refreshKeys() {
        scope.launch {
            try {
                val refreshed = withContext(Dispatchers.IO) {
                    signingKeyManager.listImportedKeys()
                }
                keys = refreshed
                if (selectedKeyId !in refreshed.map { it.keyId }) {
                    selectedKeyId = refreshed.firstOrNull()?.keyId.orEmpty()
                }
            } catch (error: Exception) {
                message = "Gagal membaca vault: ${error.message}"
            }
        }
    }

    LaunchedEffect(selectedPackage, keys) {
        currentKey = if (selectedPackage.isBlank()) {
            null
        } else {
            runCatching {
                withContext(Dispatchers.IO) {
                    signingKeyManager.getKeyForPackage(selectedPackage)
                }
            }.getOrNull()
        }
    }

    val keystorePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        selectedUri = uri
        message = if (uri != null) "File keystore dipilih." else null
    }

    val backupPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        selectedBackupUri = uri
        message = if (uri != null) "File backup dipilih." else null
    }

    val exportPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        val passphrase = pendingExportPassphrase
        pendingExportPassphrase = null

        if (uri == null) {
            passphrase?.fill('\u0000')
            message = "Ekspor dibatalkan."
        } else if (passphrase != null) {
            isBusy = true
            scope.launch {
                var backup: ByteArray? = null
                try {
                    withContext(Dispatchers.IO) {
                        backup = signingKeyManager.exportEncryptedBackup(passphrase)
                        require(backup!!.size <= MAX_BACKUP_FILE) {
                            "Ukuran backup melebihi batas"
                        }
                        val output = context.contentResolver.openOutputStream(uri)
                            ?: error("Tidak dapat membuka lokasi penyimpanan")
                        output.use { it.write(backup!!) }
                    }
                    message = "Backup terenkripsi berhasil disimpan."
                } catch (error: Exception) {
                    message = "Ekspor gagal: ${error.message}"
                } finally {
                    backup?.fill(0)
                    passphrase.fill('\u0000')
                    isBusy = false
                }
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            "Signing Keys",
                            color = PrimaryNeon,
                            fontWeight = FontWeight.Bold,
                            fontSize = 20.sp
                        )
                        Text(
                            "Import, manage and back up APK signing identities",
                            color = TextSecondary,
                            fontSize = 12.sp
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = BgDark
                )
            )
        },
        containerColor = BgDark,
        modifier = modifier
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Card(
                colors = CardDefaults.cardColors(containerColor = SurfaceDark),
                shape = RoundedCornerShape(14.dp)
            ) {
                Column(
                    Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.VpnKey, null, tint = PrimaryNeon)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "Import Keystore",
                            color = TextPrimary,
                            fontWeight = FontWeight.Bold
                        )
                    }

                    Text(
                        "Pilih file JKS atau PKCS12 milik Anda. Password diproses di perangkat.",
                        color = TextSecondary,
                        fontSize = 12.sp
                    )

                    OutlinedButton(
                        onClick = {
                            keystorePicker.launch(
                                arrayOf(
                                    "application/octet-stream",
                                    "application/x-pkcs12",
                                    "*/*"
                                )
                            )
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(selectedUri?.lastPathSegment ?: "Choose keystore file")
                    }

                    OutlinedTextField(
                        value = format,
                        onValueChange = { format = it.uppercase() },
                        label = { Text("Format: JKS atau PKCS12") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )

                    OutlinedTextField(
                        value = alias,
                        onValueChange = { alias = it },
                        label = { Text("Key alias") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )

                    OutlinedTextField(
                        value = storePassword,
                        onValueChange = { storePassword = it },
                        label = { Text("Keystore password") },
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )

                    OutlinedTextField(
                        value = keyPassword,
                        onValueChange = { keyPassword = it },
                        label = { Text("Private key password") },
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )

                    Button(
                        onClick = {
                            val uri = selectedUri ?: return@Button
                            val storeChars = storePassword.toCharArray()
                            val keyChars = keyPassword.toCharArray()
                            val chosenAlias = alias.trim()
                            val chosenFormat = format.trim()
                            isBusy = true
                            message = null

                            scope.launch {
                                try {
                                    val imported = withContext(Dispatchers.IO) {
                                        val bytes = context.contentResolver
                                            .openInputStream(uri)
                                            ?.use { readLimited(it, MAX_KEYSTORE_FILE) }
                                            ?: error("File tidak dapat dibaca")
                                        try {
                                            signingKeyManager.importKeystore(
                                                bytes,
                                                storeChars,
                                                chosenAlias,
                                                keyChars,
                                                chosenFormat
                                            )
                                        } finally {
                                            bytes.fill(0)
                                        }
                                    }
                                    selectedKeyId = imported.keyId
                                    selectedUri = null
                                    message = "Keystore berhasil diimpor."
                                    refreshKeys()
                                } catch (error: Exception) {
                                    message = "Import gagal: ${error.message}"
                                } finally {
                                    storeChars.fill('\u0000')
                                    keyChars.fill('\u0000')
                                    storePassword = ""
                                    keyPassword = ""
                                    isBusy = false
                                }
                            }
                        },
                        enabled = !isBusy &&
                            selectedUri != null &&
                            alias.isNotBlank() &&
                            storePassword.isNotEmpty() &&
                            keyPassword.isNotEmpty() &&
                            (format == "JKS" || format == "PKCS12"),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Import Keystore")
                    }
                }
            }

            Card(
                colors = CardDefaults.cardColors(containerColor = SurfaceDark),
                shape = RoundedCornerShape(14.dp)
            ) {
                Column(
                    Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        "Imported Signing Keys",
                        color = PrimaryNeon,
                        fontWeight = FontWeight.Bold
                    )

                    if (keys.isEmpty()) {
                        Text(
                            "Belum ada keystore yang diimpor.",
                            color = TextSecondary
                        )
                    }

                    keys.forEach { key ->
                        Card(
                            colors = CardDefaults.cardColors(
                                containerColor = SurfaceVariantDark
                            )
                        ) {
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        key.alias,
                                        color = TextPrimary,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Text(
                                        "${key.format} • ${key.certificateSha256.take(24)}...",
                                        color = TextSecondary,
                                        fontSize = 11.sp
                                    )
                                }
                                RadioButton(
                                    selected = selectedKeyId == key.keyId,
                                    onClick = { selectedKeyId = key.keyId }
                                )
                            }
                        }
                    }
                }
            }

            Card(
                colors = CardDefaults.cardColors(containerColor = SurfaceDark),
                shape = RoundedCornerShape(14.dp)
            ) {
                Column(
                    Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        "Assign Signer to Game",
                        color = PrimaryNeon,
                        fontWeight = FontWeight.Bold
                    )

                    ExposedDropdownMenuBox(
                        expanded = expanded,
                        onExpandedChange = { expanded = !expanded }
                    ) {
                        OutlinedTextField(
                            value = games.firstOrNull {
                                it.packageName == selectedPackage
                            }?.appName ?: "Select target game",
                            onValueChange = {},
                            readOnly = true,
                            label = { Text("Target application") },
                            trailingIcon = {
                                ExposedDropdownMenuDefaults.TrailingIcon(expanded)
                            },
                            modifier = Modifier
                                .menuAnchor()
                                .fillMaxWidth()
                        )

                        ExposedDropdownMenu(
                            expanded = expanded,
                            onDismissRequest = { expanded = false }
                        ) {
                            games.forEach { game ->
                                DropdownMenuItem(
                                    text = {
                                        Column {
                                            Text(game.appName)
                                            Text(
                                                game.packageName,
                                                fontSize = 10.sp,
                                                color = TextSecondary
                                            )
                                        }
                                    },
                                    onClick = {
                                        selectedPackage = game.packageName
                                        expanded = false
                                    }
                                )
                            }
                        }
                    }

                    Text(
                        currentKey?.let {
                            "Current signer: ${it.alias} (${it.certificateSha256.take(16)}...)"
                        } ?: "Current signer: Not assigned",
                        color = TextSecondary,
                        fontSize = 12.sp
                    )

                    Button(
                        onClick = {
                            val packageName = selectedPackage
                            val keyId = selectedKeyId
                            if (packageName.isBlank() || keyId.isBlank()) return@Button

                            scope.launch {
                                try {
                                    val existing = withContext(Dispatchers.IO) {
                                        signingKeyManager.getKeyForPackage(packageName)
                                    }
                                    if (existing == null) {
                                        withContext(Dispatchers.IO) {
                                            signingKeyManager.assignKeyToPackage(
                                                packageName,
                                                keyId
                                            )
                                        }
                                        message = "Signer berhasil dikaitkan."
                                    } else {
                                        showReplaceConfirmation = true
                                    }
                                    refreshKeys()
                                } catch (error: Exception) {
                                    message = "Gagal: ${error.message}"
                                }
                            }
                        },
                        enabled = !isBusy &&
                            selectedPackage.isNotBlank() &&
                            selectedKeyId.isNotBlank(),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Assign Selected Signer")
                    }
                }
            }

            Card(
                colors = CardDefaults.cardColors(containerColor = SurfaceDark),
                shape = RoundedCornerShape(14.dp)
            ) {
                Column(
                    Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        "Encrypted Backup / Restore",
                        color = PrimaryNeon,
                        fontWeight = FontWeight.Bold
                    )

                    Text(
                        "Backup berisi keystore dan hubungan signer dengan package. " +
                            "Gunakan password minimal 12 karakter dan simpan secara terpisah.",
                        color = TextSecondary,
                        fontSize = 12.sp
                    )

                    OutlinedTextField(
                        value = backupPassword,
                        onValueChange = { backupPassword = it },
                        label = { Text("Backup password (minimal 12 karakter)") },
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )

                    Button(
                        onClick = {
                            val chars = backupPassword.toCharArray()
                            backupPassword = ""
                            pendingExportPassphrase = chars
                            try {
                                exportPicker.launch("NyawitersMBG-signing-backup.nmbak")
                            } catch (error: Exception) {
                                pendingExportPassphrase?.fill('\u0000')
                                pendingExportPassphrase = null
                                message = "Gagal membuka lokasi ekspor: ${error.message}"
                            }
                        },
                        enabled = !isBusy && keys.isNotEmpty() &&
                            backupPassword.length >= 12,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Export Encrypted Backup")
                    }

                    Divider(color = TextSecondary.copy(alpha = 0.25f))

                    OutlinedButton(
                        onClick = {
                            backupPicker.launch(
                                arrayOf(
                                    "application/octet-stream",
                                    "*/*"
                                )
                            )
                        },
                        enabled = !isBusy,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            selectedBackupUri?.lastPathSegment
                                ?: "Choose encrypted backup file"
                        )
                    }

                    Button(
                        onClick = {
                            val uri = selectedBackupUri ?: return@Button
                            val chars = backupPassword.toCharArray()
                            backupPassword = ""
                            isBusy = true
                            message = null

                            scope.launch {
                                try {
                                    withContext(Dispatchers.IO) {
                                        val bytes = context.contentResolver
                                            .openInputStream(uri)
                                            ?.use { readLimited(it, MAX_BACKUP_FILE) }
                                            ?: error("File backup tidak dapat dibaca")
                                        try {
                                            signingKeyManager.importEncryptedBackup(
                                                bytes,
                                                chars
                                            )
                                        } finally {
                                            bytes.fill(0)
                                        }
                                    }
                                    selectedBackupUri = null
                                    selectedKeyId = ""
                                    message = "Backup berhasil dipulihkan."
                                    refreshKeys()
                                } catch (error: Exception) {
                                    message = "Pemulihan gagal: ${error.message}"
                                } finally {
                                    chars.fill('\u0000')
                                    isBusy = false
                                }
                            }
                        },
                        enabled = !isBusy &&
                            selectedBackupUri != null &&
                            backupPassword.length >= 12,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Restore Encrypted Backup")
                    }

                    Text(
                        "Restore hanya dapat dilakukan jika vault perangkat ini masih kosong. " +
                            "Data yang sudah ada tidak akan ditimpa.",
                        color = TextSecondary,
                        fontSize = 11.sp
                    )
                }
            }

            message?.let {
                Text(it, color = PrimaryNeon, fontSize = 12.sp)
            }
        }
    }

    if (showReplaceConfirmation) {
        AlertDialog(
            onDismissRequest = { showReplaceConfirmation = false },
            title = { Text("Replace signer?") },
            text = {
                Text(
                    "Mengganti sertifikat signer dapat membuat Android menolak " +
                        "pembaruan APK yang sudah terpasang. Lanjutkan hanya jika " +
                        "Anda memahami konsekuensinya."
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val packageName = selectedPackage
                        val keyId = selectedKeyId
                        showReplaceConfirmation = false
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) {
                                    signingKeyManager.replacePackageKey(
                                        packageName,
                                        keyId
                                    )
                                }
                                message = "Signer berhasil diganti."
                                refreshKeys()
                            } catch (error: Exception) {
                                message = "Gagal: ${error.message}"
                            }
                        }
                    }
                ) {
                    Text("Replace")
                }
            },
            dismissButton = {
                TextButton(onClick = { showReplaceConfirmation = false }) {
                    Text("Cancel")
                }
            }
        )
    }
}
