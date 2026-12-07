package dev.nyawit.mbg

import android.app.Application
import dev.nyawit.mbg.drivers.DriverCatalogRepository
import dev.nyawit.mbg.drivers.DriverDownloader
import dev.nyawit.mbg.drivers.DriverManager
import dev.nyawit.mbg.patcher.ApkPatcherEngine
import dev.nyawit.mbg.signing.SigningKeyManager
import dev.nyawit.mbg.privileged.PrivilegedClient

class NyawitersMBGApplication : Application() {

    lateinit var catalogRepository: DriverCatalogRepository
        private set
    lateinit var driverDownloader: DriverDownloader
        private set
    lateinit var driverManager: DriverManager
        private set
    lateinit var privilegedClient: PrivilegedClient
        private set
    lateinit var patcherEngine: ApkPatcherEngine
        private set
    lateinit var signingKeyManager: SigningKeyManager
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this

        catalogRepository = DriverCatalogRepository(this)
        driverDownloader = DriverDownloader(this)
        driverManager = DriverManager(this)
        privilegedClient = PrivilegedClient(this)
        patcherEngine = ApkPatcherEngine()
        signingKeyManager = SigningKeyManager(this)
    }

    companion object {
        lateinit var instance: NyawitersMBGApplication
            private set
    }
}
