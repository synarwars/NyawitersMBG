package dev.nyawit.mbg.signing

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import dev.nyawit.mbg.patcher.ApkSignerUtil
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.X509Certificate
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

class SigningKeyManager(context: Context) {

    data class ImportedKey(
        val keyId: String,
        val alias: String,
        val format: String,
        val certificateSha256: String
    )

    private data class StoredKey(
        val metadata: ImportedKey,
        val keystoreBytes: ByteArray,
        val storePassword: CharArray,
        val keyPassword: CharArray
    )

    private data class VaultData(
        val keys: MutableList<StoredKey> = mutableListOf(),
        val packageMappings: MutableMap<String, String> = mutableMapOf()
    )

    private class WipingOutputStream : ByteArrayOutputStream() {
        fun wipe() {
            buf.fill(0)
            reset()
        }
    }

    private val appContext = context.applicationContext
    private val vaultDir = FileCompat.directory(appContext)
    private val vaultFile = java.io.File(vaultDir, "vault.enc")
    private val lock = Any()
    private val random = SecureRandom()

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val AES_ALIAS = "nyawitersmbg_signing_vault_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
        private const val VAULT_VERSION = 1
        private const val BACKUP_MAGIC = 0x4E594D42
        private const val BACKUP_VERSION = 1
        private const val PBKDF2_ITERATIONS = 310000
        private const val MIN_PBKDF2_ITERATIONS = 100000
        private const val MAX_PBKDF2_ITERATIONS = 1000000
        private const val MAX_VAULT_BYTES = 20 * 1024 * 1024
        private const val MAX_BACKUP_BYTES = 25 * 1024 * 1024
        private const val MAX_KEYSTORE_BYTES = 10 * 1024 * 1024
        private const val MAX_PASSWORD_BYTES = 8192
    }

    fun importKeystore(
        keystoreBytes: ByteArray,
        storePassword: CharArray,
        alias: String,
        keyPassword: CharArray,
        format: String
    ): ImportedKey = synchronized(lock) {
        require(keystoreBytes.isNotEmpty()) { "File keystore kosong" }
        require(keystoreBytes.size <= MAX_KEYSTORE_BYTES) {
            "File keystore terlalu besar"
        }
        require(storePassword.size <= 4096 && keyPassword.size <= 4096) {
            "Password terlalu panjang"
        }

        val normalizedFormat = format.trim().uppercase()
        val credentials = validateKeystore(
            keystoreBytes,
            storePassword,
            alias.trim(),
            keyPassword,
            normalizedFormat
        )

        val metadata = ImportedKey(
            keyId = java.util.UUID.randomUUID().toString(),
            alias = alias.trim(),
            format = normalizedFormat,
            certificateSha256 = certificateFingerprint(credentials)
        )

        val vault = loadVault()
        try {
            val stored = StoredKey(
                metadata,
                keystoreBytes.copyOf(),
                storePassword.copyOf(),
                keyPassword.copyOf()
            )

            vault.keys.add(stored)
            saveVault(vault)
            metadata
        } finally {
            destroyVault(vault)
        }
    }

    fun assignKeyToPackage(packageName: String, keyId: String) =
        synchronized(lock) {
            require(packageName.isNotBlank()) {
                "Package name kosong"
            }

            val vault = loadVault()
            try {
                require(vault.keys.any { it.metadata.keyId == keyId }) {
                    "Keystore tidak ditemukan"
                }

                val current = vault.packageMappings[packageName]
                require(current == null || current == keyId) {
                    "Package sudah menggunakan signer lain. Gunakan penggantian signer secara sadar."
                }

                vault.packageMappings[packageName] = keyId
                saveVault(vault)
            } finally {
                destroyVault(vault)
            }
        }

    fun replacePackageKey(packageName: String, newKeyId: String) =
        synchronized(lock) {
            require(packageName.isNotBlank()) {
                "Package name kosong"
            }

            val vault = loadVault()
            try {
                require(vault.keys.any { it.metadata.keyId == newKeyId }) {
                    "Keystore baru tidak ditemukan"
                }

                vault.packageMappings[packageName] = newKeyId
                saveVault(vault)
            } finally {
                destroyVault(vault)
            }
        }

    fun getKeyForPackage(packageName: String): ImportedKey? =
        synchronized(lock) {
            val vault = loadVault()
            try {
                val keyId = vault.packageMappings[packageName]
                    ?: return@synchronized null

                vault.keys.firstOrNull {
                    it.metadata.keyId == keyId
                }?.metadata
            } finally {
                destroyVault(vault)
            }
        }

    fun listImportedKeys(): List<ImportedKey> =
        synchronized(lock) {
            val vault = loadVault()
            try {
                vault.keys.map { it.metadata }
            } finally {
                destroyVault(vault)
            }
        }

    fun credentialsForPackage(
        packageName: String
    ): ApkSignerUtil.SignerCredentials = synchronized(lock) {
        val vault = loadVault()
        try {
            val keyId = vault.packageMappings[packageName]
                ?: throw IllegalStateException(
                    "Belum ada signer untuk $packageName"
                )

            val stored = vault.keys.firstOrNull {
                it.metadata.keyId == keyId
            } ?: throw IllegalStateException("Keystore tidak ditemukan")

            validateKeystore(
                stored.keystoreBytes,
                stored.storePassword,
                stored.metadata.alias,
                stored.keyPassword,
                stored.metadata.format
            )
        } finally {
            destroyVault(vault)
        }
    }

    fun validateKeystore(
        keystoreBytes: ByteArray,
        storePassword: CharArray,
        alias: String,
        keyPassword: CharArray,
        format: String
    ): ApkSignerUtil.SignerCredentials {
        require(format.equals("JKS", true) ||
                format.equals("PKCS12", true)) {
            "Format harus JKS atau PKCS12"
        }
        require(alias.isNotBlank()) { "Alias kosong" }

        val keyStore = KeyStore.getInstance(format.uppercase())
        ByteArrayInputStream(keystoreBytes).use {
            keyStore.load(it, storePassword)
        }

        require(keyStore.containsAlias(alias)) {
            "Alias tidak ditemukan"
        }

        val key = keyStore.getKey(alias, keyPassword)
        require(key is PrivateKey) {
            "Alias tidak memiliki private key"
        }

        val certificate = keyStore.getCertificate(alias)
        require(certificate is X509Certificate) {
            "Sertifikat X.509 tidak ditemukan"
        }

        val rawChain = keyStore.getCertificateChain(alias)
        val chain = if (rawChain == null) {
            listOf(certificate)
        } else {
            rawChain.map {
                it as? X509Certificate
                    ?: throw IllegalArgumentException(
                        "Certificate chain berisi sertifikat non-X.509"
                    )
            }
        }

        require(chain.isNotEmpty()) {
            "Certificate chain kosong"
        }
        require(
            MessageDigest.isEqual(
                chain.first().encoded,
                certificate.encoded
            )
        ) {
            "Sertifikat pertama tidak cocok dengan sertifikat alias"
        }

        val signatureAlgorithm = when (key.algorithm.uppercase()) {
            "RSA" -> "SHA256withRSA"
            "EC", "ECDSA" -> "SHA256withECDSA"
            "DSA" -> "SHA256withDSA"
            else -> throw IllegalArgumentException(
                "Algoritma private key tidak didukung: ${key.algorithm}"
            )
        }

        val challenge = ByteArray(32).also {
            SecureRandom().nextBytes(it)
        }
        var signed: ByteArray? = null

        try {
            val signer = Signature.getInstance(signatureAlgorithm)
            signer.initSign(key, SecureRandom())
            signer.update(challenge)
            val signatureBytes = signer.sign()
            signed = signatureBytes

            val verifier = Signature.getInstance(signatureAlgorithm)
            verifier.initVerify(certificate.publicKey)
            verifier.update(challenge)

            require(verifier.verify(signatureBytes)) {
                "Private key tidak cocok dengan sertifikat"
            }
        } finally {
            challenge.fill(0)
            signed?.fill(0)
        }

        return ApkSignerUtil.SignerCredentials(key, chain)
    }

    fun certificateFingerprint(
        credentials: ApkSignerUtil.SignerCredentials
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(credentials.certificates.first().encoded)

        return digest.joinToString("") {
            "%02X".format(it)
        }
    }

    /**
     * Menghasilkan cadangan terenkripsi.
     * Pengguna wajib menyimpan frasa sandi secara terpisah.
     */
    fun exportEncryptedBackup(passphrase: CharArray): ByteArray =
        synchronized(lock) {
            require(passphrase.size >= 12) {
                "Frasa sandi cadangan minimal 12 karakter"
            }

            val vault = loadVault()
            var plain: ByteArray? = null
            var derived: ByteArray? = null
            var encrypted: ByteArray? = null

            try {
                plain = serializeVault(vault)

                val salt = ByteArray(16).also(random::nextBytes)
                val iv = ByteArray(12).also(random::nextBytes)
                derived = deriveBackupKey(passphrase, salt)

                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(
                    Cipher.ENCRYPT_MODE,
                    SecretKeySpec(derived!!, "AES"),
                    GCMParameterSpec(GCM_TAG_BITS, iv)
                )
                encrypted = cipher.doFinal(plain)

                require(encrypted.size <= MAX_BACKUP_BYTES) {
                    "Cadangan terlalu besar"
                }

                ByteArrayOutputStream().use { output ->
                    DataOutputStream(output).use { data ->
                        data.writeInt(BACKUP_MAGIC)
                        data.writeInt(BACKUP_VERSION)
                        data.writeInt(PBKDF2_ITERATIONS)
                        data.writeInt(salt.size)
                        data.write(salt)
                        data.writeInt(iv.size)
                        data.write(iv)
                        data.writeInt(encrypted.size)
                        data.write(encrypted)
                    }
                    output.toByteArray()
                }
            } finally {
                plain?.fill(0)
                derived?.fill(0)
                encrypted?.fill(0)
                destroyVault(vault)
            }
        }

    /**
     * Impor hanya diperbolehkan jika vault lokal masih kosong.
     * Ini mencegah penimpaan identitas signer secara tidak sengaja.
     */
    fun importEncryptedBackup(
        backupBytes: ByteArray,
        passphrase: CharArray
    ) = synchronized(lock) {
        require(passphrase.size >= 12) {
            "Frasa sandi cadangan minimal 12 karakter"
        }
        require(backupBytes.size in 1..MAX_BACKUP_BYTES) {
            "Ukuran file cadangan tidak valid"
        }

        val current = loadVault()
        try {
            require(current.keys.isEmpty() &&
                    current.packageMappings.isEmpty()) {
                "Vault lokal sudah berisi data. Impor dibatalkan agar data tidak tertimpa."
            }
        } finally {
            destroyVault(current)
        }

        var plain: ByteArray? = null
        var imported: VaultData? = null

        try {
            plain = decryptBackup(backupBytes, passphrase)
            imported = parseVault(plain)
            saveVault(imported)
        } finally {
            plain?.fill(0)
            imported?.let { destroyVault(it) }
        }
    }

    private fun deriveBackupKey(
        passphrase: CharArray,
        salt: ByteArray,
        iterations: Int = PBKDF2_ITERATIONS
    ): ByteArray {
        val spec = PBEKeySpec(
            passphrase,
            salt,
            iterations,
            256
        )

        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(spec)
                .encoded
        } finally {
            spec.clearPassword()
        }
    }

    private fun decryptBackup(
        backupBytes: ByteArray,
        passphrase: CharArray
    ): ByteArray {
        var salt: ByteArray? = null
        var iv: ByteArray? = null
        var encrypted: ByteArray? = null
        var derived: ByteArray? = null

        try {
            DataInputStream(ByteArrayInputStream(backupBytes)).use { input ->
                require(input.readInt() == BACKUP_MAGIC) {
                    "Format file cadangan tidak dikenal"
                }
                require(input.readInt() == BACKUP_VERSION) {
                    "Versi cadangan tidak didukung"
                }

                val iterations = input.readInt()
                require(iterations in MIN_PBKDF2_ITERATIONS..MAX_PBKDF2_ITERATIONS) {
                    "Parameter derivasi kunci tidak valid"
                }

                val saltSize = input.readInt()
                require(saltSize == 16) { "Salt cadangan tidak valid" }
                salt = ByteArray(saltSize)
                input.readFully(salt!!)

                val ivSize = input.readInt()
                require(ivSize == 12) { "IV cadangan tidak valid" }
                iv = ByteArray(ivSize)
                input.readFully(iv!!)

                val encryptedSize = input.readInt()
                require(encryptedSize in 16..MAX_BACKUP_BYTES) {
                    "Ukuran data cadangan tidak valid"
                }

                encrypted = ByteArray(encryptedSize)
                input.readFully(encrypted!!)
                require(input.available() == 0) {
                    "Data tambahan dalam file cadangan"
                }

                derived = deriveBackupKey(passphrase, salt!!, iterations)
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(
                    Cipher.DECRYPT_MODE,
                    SecretKeySpec(derived!!, "AES"),
                    GCMParameterSpec(GCM_TAG_BITS, iv!!)
                )
                return cipher.doFinal(encrypted!!)
            }
        } finally {
            salt?.fill(0)
            iv?.fill(0)
            encrypted?.fill(0)
            derived?.fill(0)
        }
    }

    private fun serializeVault(vault: VaultData): ByteArray {
        val output = WipingOutputStream()
        try {
            DataOutputStream(output).use { data ->
                data.writeInt(VAULT_VERSION)
                data.writeInt(vault.keys.size)

                vault.keys.forEach { stored ->
                    data.writeUTF(stored.metadata.keyId)
                    data.writeUTF(stored.metadata.alias)
                    data.writeUTF(stored.metadata.format)
                    data.writeUTF(stored.metadata.certificateSha256)

                    writeByteArray(data, stored.keystoreBytes)
                    writeCharArray(data, stored.storePassword)
                    writeCharArray(data, stored.keyPassword)
                }

                data.writeInt(vault.packageMappings.size)
                vault.packageMappings.forEach { (pkg, keyId) ->
                    data.writeUTF(pkg)
                    data.writeUTF(keyId)
                }
                data.flush()
            }
            return output.toByteArray()
        } finally {
            output.wipe()
        }
    }

    private fun parseVault(plain: ByteArray): VaultData {
        val keys = mutableListOf<StoredKey>()

        try {
            DataInputStream(ByteArrayInputStream(plain)).use { input ->
                require(input.readInt() == VAULT_VERSION) {
                    "Format data vault tidak didukung"
                }

                val keyCount = input.readInt()
                require(keyCount in 0..100) {
                    "Jumlah keystore tidak valid"
                }

                repeat(keyCount) {
                    val metadata = ImportedKey(
                        keyId = input.readUTF(),
                        alias = input.readUTF(),
                        format = input.readUTF(),
                        certificateSha256 = input.readUTF()
                    )

                    var bytes: ByteArray? = null
                    var storePassword: CharArray? = null
                    var keyPassword: CharArray? = null

                    try {
                        bytes = readByteArray(input, MAX_KEYSTORE_BYTES)
                        storePassword = readCharArray(input)
                        keyPassword = readCharArray(input)

                        keys.add(
                            StoredKey(
                                metadata,
                                bytes,
                                storePassword,
                                keyPassword
                            )
                        )

                        // Kepemilikan array berpindah ke StoredKey.
                        bytes = null
                        storePassword = null
                        keyPassword = null
                    } finally {
                        bytes?.fill(0)
                        storePassword?.fill('\u0000')
                        keyPassword?.fill('\u0000')
                    }
                }

                val mappingCount = input.readInt()
                require(mappingCount in 0..1000) {
                    "Jumlah mapping package tidak valid"
                }

                val mappings = mutableMapOf<String, String>()
                repeat(mappingCount) {
                    val packageName = input.readUTF()
                    val keyId = input.readUTF()
                    require(packageName.isNotBlank()) {
                        "Package mapping tidak valid"
                    }
                    mappings[packageName] = keyId
                }

                require(input.available() == 0) {
                    "Data vault tidak valid"
                }
                require(keys.map { it.metadata.keyId }.toSet().size == keys.size) {
                    "ID keystore duplikat"
                }
                require(mappings.values.all { id ->
                    keys.any { it.metadata.keyId == id }
                }) {
                    "Mapping menunjuk ke keystore yang tidak ada"
                }

                return VaultData(keys, mappings)
            }
        } catch (error: Exception) {
            keys.forEach(::destroyKey)
            throw error
        }
    }

    private fun writeCharArray(
        output: DataOutputStream,
        chars: CharArray
    ) {
        val buffer = StandardCharsets.UTF_8
            .newEncoder()
            .encode(CharBuffer.wrap(chars))

        val bytes = ByteArray(buffer.remaining())
        try {
            buffer.get(bytes)
            writeByteArray(output, bytes)
        } finally {
            bytes.fill(0)
            if (buffer.hasArray()) buffer.array().fill(0)
        }
    }

    private fun readCharArray(input: DataInputStream): CharArray {
        val bytes = readByteArray(input, MAX_PASSWORD_BYTES)
        try {
            val buffer = StandardCharsets.UTF_8
                .newDecoder()
                .decode(ByteBuffer.wrap(bytes))

            return CharArray(buffer.remaining()).also { chars ->
                buffer.get(chars)
                if (buffer.hasArray()) buffer.array().fill('\u0000')
            }
        } finally {
            bytes.fill(0)
        }
    }

    private fun writeByteArray(
        output: DataOutputStream,
        bytes: ByteArray
    ) {
        output.writeInt(bytes.size)
        output.write(bytes)
    }

    private fun readByteArray(
        input: DataInputStream,
        maximum: Int
    ): ByteArray {
        val size = input.readInt()
        require(size in 0..maximum) {
            "Ukuran data tidak valid"
        }

        return ByteArray(size).also {
            input.readFully(it)
        }
    }

    private fun loadVault(): VaultData {
        if (!vaultFile.exists()) return VaultData()

        require(vaultFile.length() in 1..MAX_VAULT_BYTES.toLong()) {
            "Ukuran file vault tidak valid"
        }

        val encrypted = vaultFile.readBytes()
        var plain: ByteArray? = null

        try {
            plain = decryptLocal(encrypted)
            return parseVault(plain)
        } finally {
            encrypted.fill(0)
            plain?.fill(0)
        }
    }

    private fun saveVault(vault: VaultData) {
        require(vault.keys.size <= 100) {
            "Terlalu banyak keystore"
        }
        require(vault.packageMappings.size <= 1000) {
            "Terlalu banyak mapping package"
        }

        var plain: ByteArray? = null
        var encrypted: ByteArray? = null

        try {
            plain = serializeVault(vault)
            encrypted = encryptLocal(plain)

            require(encrypted.size <= MAX_VAULT_BYTES) {
                "Vault melebihi batas ukuran"
            }

            if (!vaultDir.exists()) {
                check(vaultDir.mkdirs()) {
                    "Gagal membuat direktori vault"
                }
            }

            val atomicFile = AtomicFile(vaultFile)
            val stream = atomicFile.startWrite()

            try {
                stream.write(encrypted)
                atomicFile.finishWrite(stream)
            } catch (error: Exception) {
                atomicFile.failWrite(stream)
                throw error
            }
        } finally {
            plain?.fill(0)
            encrypted?.fill(0)
        }
    }

    private fun encryptLocal(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(
            Cipher.ENCRYPT_MODE,
            getOrCreateEncryptionKey()
        )

        val iv = cipher.iv
        val encrypted = cipher.doFinal(plain)

        return try {
            ByteArrayOutputStream().use { output ->
                DataOutputStream(output).use { data ->
                    data.writeInt(VAULT_VERSION)
                    data.writeInt(iv.size)
                    data.write(iv)
                    data.writeInt(encrypted.size)
                    data.write(encrypted)
                }
                output.toByteArray()
            }
        } finally {
            encrypted.fill(0)
        }
    }

    private fun decryptLocal(data: ByteArray): ByteArray {
        var iv: ByteArray? = null
        var encrypted: ByteArray? = null

        try {
            DataInputStream(ByteArrayInputStream(data)).use { input ->
                require(input.readInt() == VAULT_VERSION) {
                    "Versi vault tidak didukung"
                }

                val ivSize = input.readInt()
                require(ivSize == 12) { "IV vault tidak valid" }

                iv = ByteArray(ivSize)
                input.readFully(iv!!)

                val encryptedSize = input.readInt()
                require(encryptedSize in 16..MAX_VAULT_BYTES) {
                    "Ukuran data vault tidak valid"
                }

                encrypted = ByteArray(encryptedSize)
                input.readFully(encrypted!!)

                require(input.available() == 0) {
                    "Data tambahan tidak dikenal dalam vault"
                }

                val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE)
                keyStore.load(null)

                check(keyStore.containsAlias(AES_ALIAS)) {
                    "Kunci enkripsi vault hilang. Data tidak dapat dibuka."
                }

                val key = keyStore.getKey(AES_ALIAS, null) as SecretKey
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(
                    Cipher.DECRYPT_MODE,
                    key,
                    GCMParameterSpec(GCM_TAG_BITS, iv!!)
                )

                return cipher.doFinal(encrypted!!)
            }
        } finally {
            iv?.fill(0)
            encrypted?.fill(0)
        }
    }

    private fun getOrCreateEncryptionKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE)
        keyStore.load(null)

        if (keyStore.containsAlias(AES_ALIAS)) {
            return keyStore.getKey(AES_ALIAS, null) as SecretKey
        }

        val generator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            ANDROID_KEYSTORE
        )

        generator.init(
            KeyGenParameterSpec.Builder(
                AES_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or
                    KeyProperties.PURPOSE_DECRYPT
            )
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(
                    KeyProperties.ENCRYPTION_PADDING_NONE
                )
                .setRandomizedEncryptionRequired(true)
                .build()
        )

        return generator.generateKey()
    }

    private fun destroyKey(stored: StoredKey) {
        stored.keystoreBytes.fill(0)
        stored.storePassword.fill('\u0000')
        stored.keyPassword.fill('\u0000')
    }

    private fun destroyVault(vault: VaultData) {
        vault.keys.forEach(::destroyKey)
        vault.keys.clear()
        vault.packageMappings.clear()
    }
}

private object FileCompat {
    fun directory(context: Context): java.io.File =
        java.io.File(context.noBackupFilesDir, "signing-vault")
}
