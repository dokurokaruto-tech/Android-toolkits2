import java.net.HttpURLConnection
import java.net.URI

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.example.kennys_dokidoki_wallpaper"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.example.kennys_dokidoki_wallpaper"
        minSdk = 26
        targetSdk = 35
        versionCode = 18
        versionName = "1.0.17"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    sourceSets {
        getByName("main") {
            jniLibs.directories.add(layout.buildDirectory.dir("generated/cloudflaredJniLibs").get().asFile.absolutePath)
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    androidResources {
        // 容量節約のため喜多郁代のアセットフォルダをAPKから除外
        ignoreAssetsPattern = "!.svn:!.git:!.ds_store:!*.scc:.*:!CVS:!thumbs.db:!picasa.ini:!*~:kita"
    }

    signingConfigs {
        create("debugConfig") {
            storeFile = file("${rootDir}/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debugConfig")
        }
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName("debugConfig")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}

val downloadCloudflaredArm64 = tasks.register("downloadCloudflaredArm64") {
    val outFileProvider = layout.buildDirectory.file("generated/cloudflaredJniLibs/arm64-v8a/libcloudflared.so")
    outputs.file(outFileProvider)

    doLast {
        val outFile = outFileProvider.get().asFile
        if (outFile.exists() && outFile.length() > 5_000_000L) {
            logger.lifecycle("cloudflared already cached: ${outFile.absolutePath} (${outFile.length()} bytes)")
            return@doLast
        }
        outFile.parentFile.mkdirs()
        val tmpFile = outFile.parentFile.resolve("libcloudflared.so.tmp")
        var currentUrl = "https://github.com/cloudflare/cloudflared/releases/latest/download/cloudflared-linux-arm64"
        var hops = 0
        var downloaded = false

        while (hops < 10 && !downloaded) {
            val conn = URI(currentUrl).toURL().openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 30_000
            conn.readTimeout = 120_000
            conn.setRequestProperty("User-Agent", "LunarTerminal-Gradle-Build/1.0")
            try {
                val code = conn.responseCode
                if (code in listOf(301, 302, 303, 307, 308)) {
                    val loc = conn.getHeaderField("Location")
                        ?: error("Redirect without Location header from $currentUrl")
                    currentUrl = URI(currentUrl).resolve(loc).toString()
                    hops++
                } else if (code in 200..299) {
                    conn.inputStream.use { input ->
                        tmpFile.outputStream().use { output ->
                            input.copyTo(output, bufferSize = 64 * 1024)
                        }
                    }
                    downloaded = true
                } else {
                    error("Failed to download cloudflared-linux-arm64: HTTP $code from $currentUrl")
                }
            } finally {
                conn.disconnect()
            }
        }

        if (!downloaded || !tmpFile.exists() || tmpFile.length() < 5_000_000L) {
            tmpFile.delete()
            error("cloudflared-linux-arm64 download incomplete (${tmpFile.length()} bytes)")
        }
        if (outFile.exists()) outFile.delete()
        if (!tmpFile.renameTo(outFile)) {
            tmpFile.copyTo(outFile, overwrite = true)
            tmpFile.delete()
        }
        outFile.setExecutable(true, false)
        logger.lifecycle("Downloaded cloudflared-linux-arm64 -> ${outFile.absolutePath} (${outFile.length()} bytes)")
    }
}

tasks.matching { it.name == "preBuild" }.configureEach {
    dependsOn(downloadCloudflaredArm64)
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.activity)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.recyclerview)
    implementation(libs.androidx.biometric)
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.common)
    implementation(libs.androidx.media3.session)
    implementation("androidx.documentfile:documentfile:1.0.1")

    implementation(libs.glide)
    //noinspection KaptUsageDefinition
    annotationProcessor(libs.glide.compiler)

    implementation(libs.image.cropper)
    implementation("com.github.TeamNewPipe:NewPipeExtractor:v0.27.1")

    testImplementation(libs.junit)
    testImplementation("org.json:json:20240303")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test:core:1.6.1")
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}
