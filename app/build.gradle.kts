import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

// Optional release signing (the Google Play UPLOAD key). Never committed. Two ways to provide it:
//  1) keystore.properties in the repo root (git-ignored): storeFile, storePassword, keyAlias, keyPassword
//  2) environment variables SMI_STORE_FILE, SMI_STORE_PASSWORD, SMI_KEY_ALIAS, SMI_KEY_PASSWORD (for a build machine / CI secret store)
// With neither, release builds are produced UNSIGNED (sign them afterwards, see docs/GOOGLE_PLAY_RELEASE.md).
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
fun signingValue(prop: String, env: String): String? = keystoreProps.getProperty(prop) ?: System.getenv(env)

// EDITIONS. Default = DIRECT edition (offline license system, unchanged). `-Pedition=play` builds the Google Play SUBSCRIPTION edition:
// separate source set (src/play), separate string resources, Play Billing (:billing) and its own package/product configuration.
val playEdition = (findProperty("edition") as String?) == "play"
// Public address of the activation Worker (not a secret). Play edition has its own backend and never uses this.
val defaultActivationUrl: String = (findProperty("activationUrl") as String?) ?: System.getenv("SMI_ACTIVATION_URL") ?: "https://smartmanager-activation.smartmanagers.workers.dev"
val releaseActivationUrl: String = if (playEdition || findProperty("noActivation") != null) "" else defaultActivationUrl
// Play edition only: lets a customer who already owns a SmartManager license (bought on the website / direct version) restore it with an e-mail code.
// Nothing else in the Play edition uses the activation backend (no trial, no registration) until the customer chooses to restore.
val releaseRestoreUrl: String = if (!playEdition || findProperty("noActivation") != null) "" else defaultActivationUrl
// Non-secret Play edition settings (backend URL, product id, Google web client id, Play public key) can be committed in app/play.properties.
val playProps = Properties().apply { val f = file("play.properties"); if (f.exists()) f.inputStream().use { load(it) } }
fun buildValue(prop: String, env: String): String = (findProperty(prop) as String?) ?: System.getenv(env) ?: playProps.getProperty(prop) ?: ""
fun quoted(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

android {
    namespace = "com.smartmanager.installments"
    compileSdk = 36

    defaultConfig {
        // The directly distributed APK keeps this id. The Google Play bundle is built with -PappId=com.smartmanager.installments.app
        // (the Play Console entry for the original id was taken by mistake), so the two channels are separate apps.
        applicationId = (findProperty("appId") as String?) ?: System.getenv("SMI_APP_ID") ?: "com.smartmanager.installments"
        minSdk = 26
        targetSdk = 36 // Google Play: new apps and updates must target Android 16 (API 36) from 31 Aug 2026
        // versionCode must increase with every upload to Google Play. Override with -PversionCode=N or VERSION_CODE=N;
        // otherwise it is 100 + the CI run number (monotonic), or 100 for local builds.
        versionCode = (findProperty("versionCode") as String? ?: System.getenv("VERSION_CODE"))?.toIntOrNull()
            ?: (100 + (System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 0))
        versionName = (findProperty("versionName") as String? ?: System.getenv("VERSION_NAME"))?.takeIf { it.isNotBlank() } ?: "1.0.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("boolean", "PLAY_EDITION", "$playEdition")
        // Play edition settings (empty in the direct edition). Subscription id, verification backend and the Play public key come from the build.
        buildConfigField("String", "PLAY_PRODUCT_ID", quoted(buildValue("playProductId", "SMI_PLAY_PRODUCT_ID").ifEmpty { "smartmanager_pro" }))
        buildConfigField("String", "PLAY_BACKEND_URL", quoted(buildValue("playBackendUrl", "SMI_PLAY_BACKEND_URL")))
        buildConfigField("String", "GOOGLE_WEB_CLIENT_ID", quoted(buildValue("googleWebClientId", "SMI_GOOGLE_WEB_CLIENT_ID")))
        buildConfigField("String", "PLAY_LICENSE_KEY", quoted(buildValue("playLicenseKey", "SMI_PLAY_LICENSE_KEY")))
        // Optional account / trial / payment backend for the DIRECT edition (sm-backend). Blank = feature off, legacy licensing only, no INTERNET permission.
        buildConfigField("String", "ACTIVATION_URL", quoted(buildValue("activationUrl", "SMI_ACTIVATION_URL"))) // debug/test builds: off unless given explicitly
        buildConfigField("String", "UPDATE_FEED_URL", "\"\"") // release builds below point at the owner-approved release feed
        buildConfigField("String", "RESTORE_URL", "\"\"")
        buildConfigField("String", "ACTIVATION_PRODUCT_ID", quoted(buildValue("activationProductId", "SMI_ACTIVATION_PRODUCT_ID").ifEmpty { "smartmanager.installments" }))
    }

    // Only Arabic, French and English resources are shipped (smaller APK, no stray translations from libraries).
    androidResources { localeFilters += listOf("ar", "fr", "en") }

    signingConfigs {
        // Debug builds are always signed with the SAME committed (public, debug-only) key, so every CI/debug APK can be installed
        // as an update over the previous one. Never used for customers; release signing uses keystore.properties below.
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
        val releaseStore = signingValue("storeFile", "SMI_STORE_FILE")
        if (releaseStore != null) {
            create("release") {
                storeFile = rootProject.file(releaseStore)
                storePassword = signingValue("storePassword", "SMI_STORE_PASSWORD")
                keyAlias = signingValue("keyAlias", "SMI_KEY_ALIAS")
                keyPassword = signingValue("keyPassword", "SMI_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
            buildConfigField("boolean", "ALLOW_TEST_LICENSE_KEY", "true")
            buildConfigField("boolean", "DEMO_DATA_ENABLED", "true")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            buildConfigField("boolean", "ALLOW_TEST_LICENSE_KEY", "false")
            buildConfigField("boolean", "DEMO_DATA_ENABLED", "false")
            // Customer (release) builds use the deployed activation backend (server trial, sign-in, upgrade). Disable with -PnoActivation.
            buildConfigField("String", "ACTIVATION_URL", quoted(releaseActivationUrl))
            buildConfigField("String", "RESTORE_URL", quoted(releaseRestoreUrl))
            buildConfigField("String", "UPDATE_FEED_URL", quoted(if (playEdition || findProperty("noUpdates") != null) "" else "https://github.com/SmartManagerCRM/Installments/raw/ci-release/latest.json"))
            signingConfig = signingConfigs.findByName("release")
            ndk { debugSymbolLevel = "SYMBOL_TABLE" } // native symbols for Play Console crash reports (tiny: only AndroidX libraries ship .so files)
        }
    }

    // Android App Bundle (.aab) for Google Play: ./gradlew :app:bundleRelease
    bundle {
        // The app has its own in-app language switcher (Arabic / French / English), so every language must always be installed:
        // with language splits Play would strip the languages that are not the phone's system language.
        language { enableSplit = false }
    }

    sourceSets {
        getByName("main") {
            if (playEdition) {
                java.srcDir("src/play/java")
                res.srcDir("src/play/res")
            } else {
                java.srcDir("src/direct/java")
            }
        }
        if (playEdition) getByName("test") { java.srcDir("src/testPlay/java") }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    packaging { resources.excludes += "/META-INF/{AL2.0,LGPL2.1}" }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            all { it.systemProperty("roborazzi.test.record", "true") }
            all {
                it.testLogging {
                    events("started", "passed", "failed", "skipped")
                    exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
                    showCauses = true
                    showStackTraces = true
                }
            }
        }
    }

    lint { abortOnError = false }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
    arg("room.incremental", "true")
}

dependencies {
    if (releaseActivationUrl.isNotBlank()) releaseImplementation(project(":netperm")) // INTERNET only in builds that use the activation backend
    if (buildValue("activationUrl", "SMI_ACTIVATION_URL").isNotBlank()) debugImplementation(project(":netperm"))
    implementation(project(":core"))
    if (playEdition) {
        implementation(project(":billing"))  // Google Play Billing + entitlement (adds the INTERNET permission for the verification backend)
        implementation(project(":accounts")) // optional Google sign-in + SmartManager accounts
    }
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime)
    implementation(libs.androidx.lifecycle.viewmodel)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.datastore)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material3.wsc)
    implementation(libs.androidx.compose.material.icons)
    debugImplementation(libs.androidx.compose.ui.tooling)

    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    implementation(libs.androidx.work.runtime)
    implementation(libs.androidx.documentfile)
    implementation(libs.androidx.room.paging)
    ksp(libs.androidx.room.compiler)
    implementation(libs.androidx.paging.compose)

    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.compose.ui.test)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    testImplementation(libs.roborazzi)
    testImplementation(libs.roborazzi.compose)
    testImplementation(libs.junit4)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.androidx.test.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.androidx.room.testing)
}

// ---- Licensing safety nets -------------------------------------------------------------------
// The PRODUCTION public key is app/src/main/res/raw/license_public_key.pem (generated by the owner with the license
// generator). Release builds refuse to run with the placeholder, and the test key must never ship in a release.
val verifyProductionKey by tasks.registering {
    val keyFile = layout.projectDirectory.file("src/main/res/raw/license_public_key.pem")
    val testKey = rootProject.layout.projectDirectory.file("license-generator/test-keys/TEST_ONLY_public_key.pem")
    inputs.file(keyFile)
    doLast {
        val text = keyFile.asFile.readText()
        val body = text.lines().filterNot { it.startsWith("-----") }.joinToString("").trim()
        if (text.contains("PLACEHOLDER") || body.isEmpty()) {
            throw GradleException(
                "Release build blocked: app/src/main/res/raw/license_public_key.pem is still the placeholder.\n" +
                    "Create your signing key with the license generator (`python -m smilicgen init-keys`), export the public key " +
                    "(`python -m smilicgen export-public --out app/src/main/res/raw/license_public_key.pem`) and rebuild."
            )
        }
        val test = testKey.asFile.readText().lines().filterNot { it.startsWith("-----") }.joinToString("").trim()
        if (body == test) throw GradleException("Release build blocked: the TEST public key must not be used for release builds.")
    }
}
// The production LICENSE key only matters for the direct (offline license) edition; the Play edition does not use licenses at all.
if (!playEdition) tasks.matching { it.name == "preReleaseBuild" }.configureEach { dependsOn(verifyProductionKey) }
