plugins {
    id("com.android.library")
}

android {
    namespace = "dev.nyawit.mbg.bridge"
    compileSdk = 36
    ndkVersion = "27.2.12479018"

    defaultConfig {
        minSdk = 28

        ndk {
            abiFilters.add("arm64-v8a")
        }

        externalNativeBuild {
            cmake {
                arguments("-DANDROID_STL=c++_static")
                cppFlags("-std=c++20")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.31.6"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    buildFeatures {
        prefab = true
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }
}

dependencies {
    implementation("com.bytedance:bytehook:1.1.1")
    implementation("com.bytedance.android:shadowhook:1.1.1")
}

tasks.register("packageNativeLibsToPatcherResources") {
    dependsOn("mergeReleaseNativeLibs", "stripReleaseDebugSymbols")

    val strippedLibsDir = layout.buildDirectory.dir("intermediates/stripped_native_libs/release/stripReleaseDebugSymbols/out/lib/arm64-v8a")
    val patcherArm64Dir = file("${project.rootDir}/patcher/src/main/resources/arm64-v8a")

    doLast {
        val srcDir = strippedLibsDir.get().asFile
        if (!srcDir.exists()) {
            throw GradleException("Native libs directory not found: ${srcDir.absolutePath}")
        }
        patcherArm64Dir.mkdirs()

        val libs = listOf(
            "libnyawitersmbg_bridge.so",
            "libbytehook.so",
            "libshadowhook.so",
            "libhook_impl.so",
            "libfile_redirect_hook.so",
            "libmain_hook.so",
            "libgsl_alloc_hook.so"
        )

        for (lib in libs) {
            val file = File(srcDir, lib)
            if (!file.isFile || file.length() == 0L) {
                throw GradleException("Required native library missing or empty: ${file.absolutePath}")
            }

            val dest = File(patcherArm64Dir, "$lib.bin")
            file.copyTo(dest, overwrite = true)

            if (!dest.isFile || dest.length() == 0L) {
                throw GradleException("Failed to package native library: ${dest.absolutePath}")
            }

            logger.lifecycle("Copied $lib (${dest.length()} bytes) to ${dest.absolutePath}")
        }
    }
}


tasks.register("packageZygiskModule") {
    dependsOn("mergeReleaseNativeLibs", "stripReleaseDebugSymbols")
    val stripped = layout.buildDirectory.dir("intermediates/stripped_native_libs/release/stripReleaseDebugSymbols/out/lib/arm64-v8a")
    val moduleDir = file("${project.rootDir}/zygisk/module")
    val outputZip = layout.buildDirectory.file("outputs/zygisk/nyawitersmbg-zygisk-payload.zip")
    doLast {
        val source = stripped.get().asFile
        val binary = File(source, "libnyawitersmbg_zygisk.so")
        if (!binary.isFile || binary.length() == 0L) {
            throw GradleException("Zygisk native module missing: ${binary.absolutePath}")
        }
        val stage = layout.buildDirectory.dir("tmp/zygisk-module").get().asFile
        delete(stage)
        stage.mkdirs()
        copy { from(moduleDir); into(stage) }
        val zygiskDir = File(stage, "zygisk")
        zygiskDir.mkdirs()
        binary.copyTo(File(zygiskDir, "arm64-v8a.so"), overwrite = true)
        val hookDir = File(zygiskDir, "lib")
        hookDir.mkdirs()
        listOf("libhook_impl.so", "libfile_redirect_hook.so", "libmain_hook.so", "libgsl_alloc_hook.so").forEach { name ->
            val hook = File(source, name)
            if (!hook.isFile || hook.length() == 0L) throw GradleException("Required Zygisk hook library missing: ${hook.absolutePath}")
            hook.copyTo(File(hookDir, name), overwrite = true)
        }
        val destination = outputZip.get().asFile
        destination.parentFile.mkdirs()
        ant.withGroovyBuilder {
            "zip"("destfile" to destination, "basedir" to stage)
        }
        if (!destination.isFile || destination.length() == 0L) {
            throw GradleException("Zygisk payload ZIP was not created")
        }
        logger.lifecycle("Created Zygisk payload: ${destination.absolutePath} (${destination.length()} bytes)")
    }
}
