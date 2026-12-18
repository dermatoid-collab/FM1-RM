import java.net.URI
import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// The build number from GitHub Actions (1 for a local build): each APK installs over the last.
val buildNumber = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()

android {
    namespace = "it.fm1rm"
    compileSdk = 35
    ndkVersion = "27.2.12479018"

    defaultConfig {
        applicationId = "it.fm1rm"
        minSdk = 26          // AAudio
        targetSdk = 35
        versionCode = buildNumber
        versionName = "0.3.0-b$buildNumber"
        ndk { abiFilters += "arm64-v8a" }
    }

    signingConfigs {
        // A key kept in the repository on purpose: it is not a secret (the APK is not published
        // on a store), it only makes every build install as an update of the previous one.
        create("fixed") {
            storeFile = file("fm1rm.keystore")
            storePassword = "fm1rm-public"
            keyAlias = "fm1rm"
            keyPassword = "fm1rm-public"
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("fixed")
        }
        getByName("debug") {
            signingConfig = signingConfigs.getByName("fixed")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    packaging { jniLibs { useLegacyPackaging = false } }
}

// ---------------------------------------------------------------- the native emulator (Rust)

val nativeDir = rootProject.file("native")
val jniLibsDir = file("src/main/jniLibs")

val buildRust by tasks.registering(Exec::class) {
    description = "Builds the emulator (native/, Rust) into jniLibs with cargo-ndk"
    workingDir = nativeDir
    inputs.dir(nativeDir.resolve("src"))
    inputs.file(nativeDir.resolve("Cargo.toml"))
    inputs.file(nativeDir.resolve("Cargo.lock"))
    outputs.dir(jniLibsDir)
    val ndk = android.sdkDirectory.resolve("ndk/27.2.12479018")
    environment("ANDROID_NDK_HOME", ndk.absolutePath)
    commandLine("cargo", "ndk", "-t", "arm64-v8a", "-P", "26", "-o", jniLibsDir.absolutePath, "build", "--release", "--lib")
}

// ---------------------------------------------------------------- the bundled stock firmware

// M-VAVE's FM-1 firmware V15, the recovery image M-VAVE publishes under Apache-2.0 in its FM1 Open
// SDK: the one firmware the app carries; every other one comes from the library or a file.
val v15Url = "https://raw.githubusercontent.com/m-vave/fm1_open/4c7496daac04a95ff10d1afdcc8f9ead2dbabc41/sdk/firmware/FM-1_015.fwsc"
val v15Sha = "db1642b2b6fa5c2cccb11ffd13878068bb28601678d3644049f99dc40e7edb8a"
val v15File = file("src/main/assets/firmware/FM-1_015.fwsc")

val fetchStock by tasks.registering {
    description = "Downloads M-VAVE's V15 package (Apache-2.0) and checks its hash"
    outputs.file(v15File)
    doLast {
        fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
        if (v15File.exists() && sha(v15File.readBytes()) == v15Sha) return@doLast
        val bytes = URI(v15Url).toURL().openStream().use { it.readBytes() }
        check(sha(bytes) == v15Sha) { "FM-1_015.fwsc: unexpected SHA-256" }
        v15File.parentFile.mkdirs()
        v15File.writeBytes(bytes)
    }
}

// ---------------------------------------------------------------- the bundled community firmwares

// app/bundled.json: the firmwares the APK carries, each downloaded from its maker's own release or
// site and checked against the SHA-256 the FM-1 Firmware Hub lists for it.
val bundledList = file("bundled.json")
val bundledDir = file("src/main/assets/bundled")

val fetchBundled by tasks.registering {
    description = "Downloads the bundled community firmwares and checks their hashes"
    inputs.file(bundledList)
    outputs.dir(bundledDir)
    doLast {
        fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
        @Suppress("UNCHECKED_CAST")
        val list = (groovy.json.JsonSlurper().parse(bundledList) as Map<String, Any>)["firmwares"] as List<Map<String, Any>>
        bundledDir.mkdirs()
        for (fw in list) {
            val out = File(bundledDir, "${fw["id"]}.fwsc")
            val want = fw["sha256"] as String
            if (out.exists() && sha(out.readBytes()) == want) continue
            var bytes: ByteArray? = null
            for (attempt in 1..4) {
                try {
                    val c = URI(fw["url"] as String).toURL().openConnection()
                    c.setRequestProperty("User-Agent", "FM1-RM build")
                    bytes = c.getInputStream().use { it.readBytes() }
                    break
                } catch (e: Exception) {
                    if (attempt == 4) throw e
                    Thread.sleep(2000L * attempt)
                }
            }
            check(sha(bytes!!) == want) { "${fw["id"]}: unexpected SHA-256 from ${fw["url"]}" }
            out.writeBytes(bytes)
        }
        bundledList.copyTo(File(bundledDir, "bundled.json"), overwrite = true)
    }
}

tasks.named("preBuild") { dependsOn(buildRust, fetchStock, fetchBundled) }

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.webkit:webkit:1.12.1")
}
