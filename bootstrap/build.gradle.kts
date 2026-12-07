import java.util.zip.ZipFile
import java.util.zip.ZipEntry
import java.io.InputStream
import java.io.OutputStream
import org.gradle.api.tasks.compile.JavaCompile

plugins {
    id("com.android.library")
}

android {
    namespace = "dev.nyawit.mbg.bootstrap"
    compileSdk = 36

    defaultConfig {
        minSdk = 28
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
}

dependencies {
    implementation("com.bytedance:bytehook:1.1.1")
    implementation("com.bytedance.android:shadowhook:1.1.1")
}

tasks.register("generateBootstrapDex") {
    val compileJava = tasks.named<JavaCompile>("compileReleaseJavaWithJavac")
    dependsOn(compileJava)

    val sdkDir = System.getenv("ANDROID_SDK_ROOT")
        ?: System.getenv("ANDROID_HOME")
        ?: throw GradleException("ANDROID_SDK_ROOT atau ANDROID_HOME belum ditentukan")
    val buildToolsDir = "$sdkDir/build-tools/36.0.0"
    val d8Path = "$buildToolsDir/d8"
    val androidJar = "$sdkDir/platforms/android-36/android.jar"
    val classesDir = compileJava.flatMap { it.destinationDirectory }
    val outputDir = layout.buildDirectory.dir("outputs/dex")
    val patcherResourcesDir = file("${project.rootDir}/patcher/src/main/resources")

    doLast {
        val d8File = File(d8Path)
        val androidJarFile = File(androidJar)

        if (!d8File.isFile || !d8File.canExecute()) {
            throw GradleException("D8 tidak ditemukan atau tidak dapat dijalankan: ${d8File.absolutePath}")
        }
        if (!androidJarFile.isFile) {
            throw GradleException("Android platform JAR tidak ditemukan: ${androidJarFile.absolutePath}")
        }

        val outDex = outputDir.get().asFile
        outDex.mkdirs()

        val classFiles = fileTree(classesDir.get().asFile).matching {
            include("**/*.class")
        }.files.map { it.absolutePath }

        if (classFiles.isEmpty()) {
            throw GradleException("No class files found in ${classesDir.get().asFile}")
        }

        val extractedJarDir = File(outDex, "extracted-jars")
        extractedJarDir.mkdirs()

        val depJars = mutableListOf<String>()
        configurations.getByName("releaseRuntimeClasspath").files.forEach { file ->
            when (file.extension) {
                "jar" -> {
                    // Include runtime JAR dependencies in the bootstrap DEX.
                    depJars.add(file.absolutePath)
                }
                "aar" -> {
                    val zip = ZipFile(file)
                    val entry: ZipEntry? = zip.getEntry("classes.jar")
                    if (entry != null) {
                        val targetJar = File(extractedJarDir, "${file.nameWithoutExtension}-classes.jar")
                        val input: InputStream = zip.getInputStream(entry)
                        val output: OutputStream = targetJar.outputStream()
                        input.use { inStream ->
                            output.use { outStream ->
                                inStream.copyTo(outStream)
                            }
                        }
                        depJars.add(targetJar.absolutePath)
                        logger.lifecycle("Extracted classes.jar from ${file.name} to ${targetJar.name}")
                    }
                    zip.close()
                }
            }
        }

        val args = mutableListOf(
            d8Path,
            "--release",
            "--min-api", "28",
            "--lib", androidJar,
            "--output", outDex.absolutePath
        )
        args.addAll(classFiles)
        args.addAll(depJars)

        // Remove stale DEX outputs from previous builds before running D8.
        outDex.listFiles { _, name -> name.matches(Regex("classes\\d*\\.dex")) }
            ?.forEach { dex ->
                if (!dex.delete()) {
                    throw GradleException("Gagal menghapus DEX lama: ${dex.absolutePath}")
                }
            }

        logger.lifecycle("Running d8 with inputs: ${classFiles.size} classes, ${depJars.size} jars")
        val process = ProcessBuilder(args).inheritIO().start()
        val exitCode = process.waitFor()
        if (exitCode != 0) {
            throw GradleException("D8 failed with exit code $exitCode")
        }

        // Bootstrap injection currently supports exactly one DEX file.
        val generatedDexFiles = outDex.listFiles { _, name ->
            name.matches(Regex("classes\\d*\\.dex"))
        }?.toList().orEmpty()

        if (generatedDexFiles.size != 1 || generatedDexFiles.singleOrNull()?.name != "classes.dex") {
            throw GradleException(
                "Bootstrap harus menghasilkan tepat satu classes.dex, ditemukan: " +
                    generatedDexFiles.joinToString { it.name }
            )
        }

        // Copy generated classes.dex to patcher resources as bootstrap.dex
        val generatedDex = File(outDex, "classes.dex")
        if (!generatedDex.isFile || generatedDex.length() == 0L) {
            throw GradleException("D8 selesai tetapi classes.dex tidak ditemukan atau kosong: ${generatedDex.absolutePath}")
        }

        patcherResourcesDir.mkdirs()
        val targetDex = File(patcherResourcesDir, "bootstrap.dex")
        generatedDex.copyTo(targetDex, overwrite = true)

        if (!targetDex.isFile || targetDex.length() == 0L) {
            throw GradleException("Bootstrap DEX gagal disalin atau hasilnya kosong: ${targetDex.absolutePath}")
        }

        logger.lifecycle("Bootstrap DEX copied to ${targetDex.absolutePath} (${targetDex.length()} bytes)")
    }
}
