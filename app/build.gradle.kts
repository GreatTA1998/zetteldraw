import java.util.Properties

plugins {
    id("com.android.application")
}

// Upload key for Play. Never commit the keystore or these secrets.
// Resolution order for each value: -P property, repo-root keystore.properties, environment variable.
// Paths are relative to the repo root unless absolute. Leave all four unset to build an unsigned AAB.
val keystoreProperties = Properties()
val keystorePropertiesFile = rootProject.file("keystore.properties")
if (keystorePropertiesFile.isFile) {
    keystorePropertiesFile.inputStream().use { keystoreProperties.load(it) }
}

fun signingValue(propertyName: String, envName: String): String? {
    val fromGradle = project.findProperty(propertyName) as String?
    val fromFile = keystoreProperties.getProperty(propertyName)
    val fromEnv = System.getenv(envName)
    return listOf(fromGradle, fromFile, fromEnv)
        .firstNotNullOfOrNull { raw -> raw?.trim()?.takeIf { it.isNotEmpty() } }
}

val uploadStoreFile = signingValue("zetteldraw.storeFile", "ZETTELDRAW_STORE_FILE")
val uploadStorePassword = signingValue("zetteldraw.storePassword", "ZETTELDRAW_STORE_PASSWORD")
val uploadKeyAlias = signingValue("zetteldraw.keyAlias", "ZETTELDRAW_KEY_ALIAS")
val uploadKeyPassword = signingValue("zetteldraw.keyPassword", "ZETTELDRAW_KEY_PASSWORD")
val uploadSigningValues = listOf(uploadStoreFile, uploadStorePassword, uploadKeyAlias, uploadKeyPassword)
val uploadSigningReady = uploadSigningValues.all { it != null }
if (uploadSigningValues.count { it != null } in 1..3) {
    throw GradleException(
        "Release signing is incomplete. Set all of zetteldraw.storeFile, zetteldraw.storePassword, " +
            "zetteldraw.keyAlias, and zetteldraw.keyPassword (keystore.properties, -P, or " +
            "ZETTELDRAW_STORE_FILE / ZETTELDRAW_STORE_PASSWORD / ZETTELDRAW_KEY_ALIAS / " +
            "ZETTELDRAW_KEY_PASSWORD), or set none of them to produce an unsigned release bundle.",
    )
}

android {
    namespace = "com.zetteldraw.penpoc"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.zetteldraw.penpoc"
        minSdk = 26
        targetSdk = 36
        // Unified tip branch — bump versionCode on every tip ship.
        versionCode = 278
        versionName = "5.57"
        ndk {
            // -Pzetteldraw.emulator: an x86_64 build without the arm64-only Onyx libraries, for launch and data tests.
            // Play bundles must stay arm64-v8a. Do not pass zetteldraw.emulator for a store build.
            abiFilters += if (project.hasProperty("zetteldraw.emulator")) "x86_64" else "arm64-v8a"
        }
        // Sync URL + Web OAuth client id are public; tip/Play must bake them even when -P is omitted.
        // Override with -Pzetteldraw.syncUrl / -Pzetteldraw.googleWebClientId for LAN/dev. Never bake SYNC_TOKEN.
        // The release build type overrides SYNC_TOKEN to empty even if -Pzetteldraw.syncToken is set.
        val syncUrl = (project.findProperty("zetteldraw.syncUrl") as String?)?.trim().orEmpty()
            .ifEmpty { "https://zetteldraw-sync.eltonlin1998.workers.dev" }
        val googleWebClientId = (project.findProperty("zetteldraw.googleWebClientId") as String?)?.trim().orEmpty()
            .ifEmpty { "569157136940-m8s278j4qdpu1cuo93hkunvu41b588mv.apps.googleusercontent.com" }
        buildConfigField("String", "SYNC_URL", "\"$syncUrl\"")
        buildConfigField("String", "SYNC_TOKEN", "\"${project.findProperty("zetteldraw.syncToken") ?: ""}\"")
        // Web OAuth client ID (serverClientId) for Google ID tokens. Android OAuth clients are
        // Console registration only (package + signing SHA-1); the ID token audience is this web client.
        buildConfigField("String", "GOOGLE_WEB_CLIENT_ID", "\"$googleWebClientId\"")
        javaCompileOptions {
            annotationProcessorOptions {
                arguments["room.schemaLocation"] = "$projectDir/schemas"
            }
        }
    }

    buildFeatures {
        buildConfig = true
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            all {
                it.systemProperty("zd.repoRoot", rootProject.projectDir.absolutePath)
                // Device-sized heap for scripts/repro-library-open.sh (Boox: 192m).
                System.getenv("ZD_TEST_HEAP")?.let { heap -> it.maxHeapSize = heap }
            }
        }
    }

    signingConfigs {
        // Committed so every machine signs debug builds identically and installs over each other.
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
        if (uploadSigningReady) {
            create("release") {
                storeFile = rootProject.file(uploadStoreFile!!)
                storePassword = uploadStorePassword
                keyAlias = uploadKeyAlias
                keyPassword = uploadKeyPassword
            }
        }
    }

    buildTypes {
        getByName("debug") {
            signingConfig = signingConfigs.getByName("debug")
            isMinifyEnabled = false
        }
        getByName("release") {
            if (uploadSigningReady) {
                signingConfig = signingConfigs.getByName("release")
            }
            // Play and sideload releases authenticate with Google, not a baked device token.
            buildConfigField("String", "SYNC_TOKEN", "\"\"")
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        jniLibs {
            pickFirsts += "lib/*/libc++_shared.so"
            excludes += "lib/*/libc++.so"
        }
        resources {
            excludes += setOf(
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE",
                "META-INF/LICENSE.txt",
                "META-INF/NOTICE",
                "META-INF/NOTICE.txt",
            )
        }
    }

    lint {
        abortOnError = false
    }
}

if (uploadSigningReady && !rootProject.file(uploadStoreFile!!).isFile) {
    throw GradleException(
        "Upload keystore not found: ${rootProject.file(uploadStoreFile).absolutePath}. " +
            "zetteldraw.storeFile is relative to the repo root unless it is absolute.",
    )
}

gradle.taskGraph.whenReady {
    val buildingRelease = allTasks.any { it.project == project && it.name.endsWith("Release") }
    val token = (project.findProperty("zetteldraw.syncToken") as String?)?.trim().orEmpty()
    if (buildingRelease && token.isNotEmpty()) {
        logger.warn(
            "Release builds ignore -Pzetteldraw.syncToken. SYNC_TOKEN is empty in the release BuildConfig.",
        )
    }
}

dependencies {
    implementation("com.onyx.android.sdk:onyxsdk-pen:1.5.5")
    implementation("com.onyx.android.sdk:onyxsdk-device:1.3.6")
    implementation("org.lsposed.hiddenapibypass:hiddenapibypass:6.1")
    implementation("androidx.core:core:1.13.1")
    implementation("androidx.room:room-runtime:2.6.1")
    annotationProcessor("androidx.room:room-compiler:2.6.1")
    implementation("androidx.work:work-runtime:2.9.1")
    implementation("androidx.credentials:credentials:1.3.0")
    implementation("androidx.credentials:credentials-play-services-auth:1.3.0")
    implementation("com.google.android.libraries.identity.googleid:googleid:1.1.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.13")
    testImplementation("androidx.test:core:1.6.1")
    testImplementation("org.json:json:20240303")
}
