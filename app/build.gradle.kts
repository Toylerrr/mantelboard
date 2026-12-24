plugins {
    alias(libs.plugins.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "org.mantelboard"
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }

    defaultConfig {
        applicationId = "org.mantelboard"
        minSdk = 24
        targetSdk = 36
        versionCode = 5
        versionName = "0.4.0"
    }

    // Set these in ~/.gradle/gradle.properties to sign your own releases.
    val keystore = providers.gradleProperty("mantelboard.keystore").orNull
    if (keystore != null) {
        signingConfigs.create("release") {
            storeFile = file(keystore)
            storePassword = providers.gradleProperty("mantelboard.keystorePassword").get()
            keyAlias = providers.gradleProperty("mantelboard.keyAlias").get()
            keyPassword = providers.gradleProperty("mantelboard.keyPassword").get()
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
        }
    }

    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    packaging.resources.excludes += setOf("META-INF/{AL2.0,LGPL2.1}", "META-INF/DEPENDENCIES")
    testOptions.unitTests {
        isIncludeAndroidResources = true
        all { test ->
            test.maxHeapSize = "3g"
            test.systemProperty("robolectric.graphicsMode", "NATIVE")
            test.systemProperty("robolectric.pixelCopyRenderMode", "hardware")
            // Robolectric fetches Android itself while the tests run, so it needs the mirror too.
            test.systemProperty("robolectric.dependency.repo.url", "https://maven-central.storage-download.googleapis.com/maven2")
            test.systemProperty("robolectric.dependency.repo.id", "central-mirror")
            System.getProperties().stringPropertyNames().filter { it.startsWith("robolectric.") || it.startsWith("mantelboard.") }
                .forEach { test.systemProperty(it, System.getProperty(it)) }
        }
    }
}

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.foundation)
    implementation(libs.activity.compose)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.rtsp)
    implementation(libs.media3.hls)
    implementation(libs.okhttp)
    implementation(libs.serialization)
    implementation(libs.coroutines)
    implementation(libs.nanohttpd)
    implementation(libs.zxing)
    implementation(libs.biweekly) {
        // Only needed for the jCal (JSON) format, which this app does not read.
        exclude(group = "com.fasterxml.jackson.core")
    }
    coreLibraryDesugaring(libs.desugar)

    testImplementation(libs.media3.test)
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.mockwebserver)
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.test)
    debugImplementation(platform(libs.compose.bom))
    debugImplementation(libs.compose.test.manifest)
}
