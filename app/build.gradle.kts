import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URI

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.secrets)
}

val sherpaOnnxVersion = "1.12.40"
val sherpaOnnxAarName = "sherpa-onnx-static-link-onnxruntime-$sherpaOnnxVersion.aar"
val sherpaOnnxAarUrl =
    "https://huggingface.co/csukuangfj2/sherpa-onnx-libs/resolve/main/android/aar/$sherpaOnnxVersion/$sherpaOnnxAarName"
val sherpaOnnxAarFile = layout.projectDirectory.file("libs/$sherpaOnnxAarName").asFile

val downloadSherpaOnnxAar by tasks.registering {
    val outFile = sherpaOnnxAarFile
    outputs.file(outFile)
    onlyIf { !outFile.isFile || outFile.length() < 10_000_000L }
    doLast {
        outFile.parentFile.mkdirs()
        val tmpFile = File(outFile.parentFile, "$sherpaOnnxAarName.part")
        tmpFile.delete()
        var currentUri = URI(sherpaOnnxAarUrl)
        var conn: HttpURLConnection? = null
        try {
            var code = 0
            for (hop in 0 until 8) {
                val c = (currentUri.toURL().openConnection() as HttpURLConnection).apply {
                    connectTimeout = 30_000
                    readTimeout = 60_000
                    instanceFollowRedirects = false
                }
                code = c.responseCode
                if (code in listOf(301, 302, 303, 307, 308)) {
                    val loc = c.getHeaderField("Location")
                    c.disconnect()
                    require(!loc.isNullOrBlank()) { "Redirect without Location for $currentUri" }
                    currentUri = currentUri.resolve(loc)
                } else {
                    conn = c
                    break
                }
            }
            val activeConn = conn ?: error("Too many redirects downloading $sherpaOnnxAarUrl")
            if (code != HttpURLConnection.HTTP_OK) {
                error("Failed to download $sherpaOnnxAarName (HTTP $code)")
            }
            activeConn.inputStream.use { input ->
                FileOutputStream(tmpFile).use { out ->
                    val buf = ByteArray(1 shl 16)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                    }
                }
            }
            require(tmpFile.length() > 10_000_000L) {
                "$sherpaOnnxAarName looks incomplete (${tmpFile.length()} bytes)"
            }
            if (!tmpFile.renameTo(outFile)) {
                tmpFile.copyTo(outFile, overwrite = true)
                tmpFile.delete()
            }
        } finally {
            conn?.disconnect()
        }
    }
}

android {
    namespace = "boostlyte.vydra"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.aistudio.filmcraft.kmqzvx"
        minSdk = 26
        targetSdk = 36
        versionCode = 2
        versionName = "0.1.1-beta"

        buildConfigField("String", "SUPABASE_URL", "\"https://rqnbumhburadomrdmzhp.supabase.co\"")
        buildConfigField("String", "SUPABASE_PUBLISHABLE_KEY", "\"sb_publishable_TuNGrwbWqxVwv8G6t6GxdA_H89LLk8G\"")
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
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        jniLibs {
            pickFirsts += "lib/*/libonnxruntime.so"
        }
    }
}

secrets {
    propertiesFileName = ".env"
    defaultPropertiesFileName = ".env.example"
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.material3)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.exifinterface)
    implementation(libs.onnxruntime.android)
    implementation(libs.commons.compress)
    implementation(files(sherpaOnnxAarFile) { builtBy(downloadSherpaOnnxAar) })
    testImplementation(libs.junit)
    testImplementation(libs.org.json)
}
