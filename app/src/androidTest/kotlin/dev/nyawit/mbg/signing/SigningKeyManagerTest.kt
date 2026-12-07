package dev.nyawit.mbg.signing

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.util.Date

@RunWith(AndroidJUnit4::class)
class SigningKeyManagerTest {

    private lateinit var manager: SigningKeyManager
    private lateinit var keystoreBytes: ByteArray
    private lateinit var storePassword: CharArray
    private lateinit var keyPassword: CharArray
    private lateinit var alias: String

    @Before
    fun setUp() {
        manager = SigningKeyManager(
            InstrumentationRegistry.getInstrumentation().targetContext
        )

        val bcProvider = BouncyCastleProvider()
        alias = "instrumentation-test"
        storePassword = "test-store-password".toCharArray()
        keyPassword = storePassword.copyOf()

        val keyPair = KeyPairGenerator.getInstance("RSA")
            .apply { initialize(2048) }
            .generateKeyPair()

        val certificate = createCertificate(
            keyPair.public,
            keyPair.private,
            "SigningKeyManager PKCS12 Test",
            bcProvider
        )

        val keyStore = KeyStore.getInstance("PKCS12")
        keyStore.load(null, storePassword)
        keyStore.setKeyEntry(
            alias,
            keyPair.private,
            keyPassword,
            arrayOf(certificate)
        )

        val output = ByteArrayOutputStream()
        keyStore.store(output, storePassword)
        keystoreBytes = output.toByteArray()
    }

    @After
    fun tearDown() {
        if (::keystoreBytes.isInitialized) keystoreBytes.fill(0)
        if (::storePassword.isInitialized) storePassword.fill('\u0000')
        if (::keyPassword.isInitialized) keyPassword.fill('\u0000')
    }

    @Test
    fun acceptsValidJks() {
        val bcProvider = BouncyCastleProvider()
        val keyPair = KeyPairGenerator.getInstance("RSA")
            .apply { initialize(2048) }
            .generateKeyPair()

        val certificate = createCertificate(
            keyPair.public,
            keyPair.private,
            "SigningKeyManager JKS Test",
            bcProvider
        )

        val jksPassword = "jks-test-password".toCharArray()
        val jksBytes = try {
            val jks = KeyStore.getInstance("JKS")
            jks.load(null, jksPassword)
            jks.setKeyEntry(
                alias,
                keyPair.private,
                jksPassword,
                arrayOf(certificate)
            )
            ByteArrayOutputStream().also {
                jks.store(it, jksPassword)
            }.toByteArray()
        } finally {
            jksPassword.fill('\u0000')
        }

        val validationPassword = "jks-test-password".toCharArray()
        val validationKeyPassword = validationPassword.copyOf()
        try {
            val credentials = manager.validateKeystore(
                jksBytes,
                validationPassword,
                alias,
                validationKeyPassword,
                "JKS"
            )
            assertEquals("RSA", credentials.privateKey.algorithm)
            assertEquals(1, credentials.certificates.size)
        } finally {
            jksBytes.fill(0)
            validationPassword.fill('\u0000')
            validationKeyPassword.fill('\u0000')
        }
    }

    @Test
    fun acceptsValidPkcs12AndRejectsInvalidCredentials() {
        val credentials = manager.validateKeystore(
            keystoreBytes,
            storePassword,
            alias,
            keyPassword,
            "PKCS12"
        )

        assertEquals("RSA", credentials.privateKey.algorithm)
        assertEquals(1, credentials.certificates.size)
        assertTrue(
            credentials.certificates.first().publicKey.algorithm == "RSA"
        )

        val wrongStorePassword = "wrong-store-password".toCharArray()
        try {
            assertThrows(Exception::class.java) {
                manager.validateKeystore(
                    keystoreBytes,
                    wrongStorePassword,
                    alias,
                    keyPassword,
                    "PKCS12"
                )
            }
        } finally {
            wrongStorePassword.fill('\u0000')
        }

        assertThrows(IllegalArgumentException::class.java) {
            manager.validateKeystore(
                keystoreBytes,
                storePassword,
                "missing-alias",
                keyPassword,
                "PKCS12"
            )
        }
    }

    private fun createCertificate(
        publicKey: java.security.PublicKey,
        privateKey: java.security.PrivateKey,
        commonName: String,
        provider: BouncyCastleProvider
    ): java.security.cert.X509Certificate {
        val now = Date()
        val subject = X500Name("CN=$commonName")
        val holder = JcaX509v3CertificateBuilder(
            subject,
            BigInteger.valueOf(System.nanoTime().let { if (it >= 0) it else -it }),
            now,
            Date(now.time + 365L * 24 * 60 * 60 * 1000),
            subject,
            publicKey
        ).build(
            JcaContentSignerBuilder("SHA256withRSA")
                .setProvider(provider)
                .build(privateKey)
        )

        return JcaX509CertificateConverter()
            .setProvider(provider)
            .getCertificate(holder)
    }
}
