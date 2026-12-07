package dev.nyawit.mbg.patcher

import com.android.apksig.ApkSigner
import java.io.File
import java.security.PrivateKey
import java.security.cert.X509Certificate

object ApkSignerUtil {

    data class SignerCredentials(
        val privateKey: PrivateKey,
        val certificates: List<X509Certificate>
    )

    fun signApk(
        inputApk: File,
        outputApk: File,
        credentials: SignerCredentials,
        minSdkVersion: Int = 28,
        signerName: String = "NyawitersMBG"
    ) {
        require(credentials.certificates.isNotEmpty()) {
            "Signing certificate chain is empty"
        }

        val signerConfig = ApkSigner.SignerConfig.Builder(
            signerName,
            credentials.privateKey,
            credentials.certificates
        ).setMinSdkVersion(minSdkVersion).build()

        val builder = ApkSigner.Builder(listOf(signerConfig))
            .setInputApk(inputApk)
            .setOutputApk(outputApk)
            .setMinSdkVersion(minSdkVersion)
            .setV1SigningEnabled(true)
            .setV2SigningEnabled(true)
            .setV3SigningEnabled(true)
            .setV4SigningEnabled(false)
            .setLibraryPageAlignmentBytes(16384)

        builder.build().sign()
    }
}
