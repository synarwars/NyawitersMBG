package dev.nyawit.mbg.patcher

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Test

class ApkPatcherEngineTest {
    @Test
    fun verifySignedApkRejectsEmptyFile() {
        val emptyApk = File.createTempFile("nyawiters-empty-", ".apk")
        try {
            val errors = ApkPatcherEngine().verifySignedApk(emptyApk)
            assertFalse("An empty file must never pass APK verification.", errors.isEmpty())
        } finally {
            emptyApk.delete()
        }
    }

    @Test
    fun verifySignedApkRejectsMissingFile() {
        val missingApk = File.createTempFile("nyawiters-missing-", ".apk")
        missingApk.delete()
        val errors = ApkPatcherEngine().verifySignedApk(missingApk)
        assertFalse("A missing APK must never pass verification.", errors.isEmpty())
    }
}
