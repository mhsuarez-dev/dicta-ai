import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

val sherpaOnnxVersion = "2.0.3"
val sherpaOnnxUrl =
    "https://github.com/k2-fsa/sherpa-onnx/releases/download/v$sherpaOnnxVersion/sherpa-onnx-$sherpaOnnxVersion.aar"
val sherpaOnnxSha256 = "4c766e2e74c9d33d595338c21fe3b305c73ba45d47e96a235675c33142a2ec50"
val sherpaOnnxAarFile = layout.projectDirectory.file("libs/sherpa-onnx-$sherpaOnnxVersion.aar").asFile

fun sha256Hex(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(8192)
        while (true) {
            val read = input.read(buffer)
            if (read <= 0) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

fun ensureSherpaOnnxAar() {
    if (sherpaOnnxAarFile.isFile && sha256Hex(sherpaOnnxAarFile) == sherpaOnnxSha256) {
        return
    }
    val libsDir = sherpaOnnxAarFile.parentFile
    if (!libsDir.exists() && !libsDir.mkdirs()) {
        throw GradleException("No se pudo crear ${libsDir.absolutePath}")
    }
    val tmpFile = File(libsDir, "${sherpaOnnxAarFile.name}.tmp")
    if (tmpFile.exists()) tmpFile.delete()

    logger.lifecycle("Descargando sherpa-onnx-$sherpaOnnxVersion.aar...")
    var currentUrl = sherpaOnnxUrl
    var redirects = 0
    while (true) {
        val conn = (URI(currentUrl).toURL().openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            connectTimeout = 20_000
            readTimeout = 60_000
            requestMethod = "GET"
        }
        val code = conn.responseCode
        if (code in 300..399) {
            val location = conn.getHeaderField("Location")
                ?: throw GradleException("Redirección sin Location al descargar sherpa-onnx AAR")
            conn.disconnect()
            redirects++
            if (redirects > 8) {
                throw GradleException("Demasiadas redirecciones al descargar sherpa-onnx AAR")
            }
            val resolvedUri = URI(currentUrl).resolve(location)
            if (!resolvedUri.scheme.equals("https", ignoreCase = true)) {
                throw GradleException("Redirección no HTTPS al descargar sherpa-onnx AAR: $resolvedUri")
            }
            currentUrl = resolvedUri.toString()
            continue
        }
        if (code != HttpURLConnection.HTTP_OK) {
            conn.disconnect()
            throw GradleException("Error HTTP $code descargando sherpa-onnx AAR")
        }
        conn.inputStream.use { input ->
            tmpFile.outputStream().use { output ->
                input.copyTo(output)
            }
        }
        conn.disconnect()
        break
    }

    val actualHash = sha256Hex(tmpFile)
    if (actualHash != sherpaOnnxSha256) {
        tmpFile.delete()
        throw GradleException(
            "SHA-256 inválido para sherpa-onnx-$sherpaOnnxVersion.aar: esperado=$sherpaOnnxSha256 actual=$actualHash"
        )
    }
    Files.move(tmpFile.toPath(), sherpaOnnxAarFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
    logger.lifecycle("sherpa-onnx-$sherpaOnnxVersion.aar verificado por SHA-256.")
}

val ensureSherpaOnnxAarTask by tasks.registering {
    doLast {
        ensureSherpaOnnxAar()
    }
}

tasks.matching {
    it.name == "preBuild" ||
        (it.name.startsWith("compile") && it.name.endsWith("Kotlin"))
}.configureEach {
    dependsOn(ensureSherpaOnnxAarTask)
}

android {
    namespace = "dev.dictaai"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.dictaai"
        minSdk = 26
        targetSdk = 35
        versionCode = 2
        versionName = "0.2.0"

        ndk {
            abiFilters += "arm64-v8a"
        }

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    kotlin {
        jvmToolchain(21)
    }

    buildFeatures {
        compose = true
    }

    lint {
        abortOnError = true
        warningsAsErrors = false
    }
}

dependencies {
    implementation(project(":core"))
    implementation(files("libs/sherpa-onnx-$sherpaOnnxVersion.aar"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.apache.commons.compress)

    debugImplementation(libs.androidx.compose.ui.tooling)

    testImplementation(libs.junit4)
}
