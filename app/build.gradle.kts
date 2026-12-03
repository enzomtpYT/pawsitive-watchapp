import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

val keyPropertiesFile = rootProject.file("key.properties")
val keyProperties = Properties().apply {
    if (keyPropertiesFile.isFile) {
        keyPropertiesFile.inputStream().use { load(it) }
    }
}

val releaseStoreFilePath = (keyProperties.getProperty("storeFile")
    ?: System.getenv("PAWSITIVE_KEYSTORE_PATH"))?.trim().orEmpty()
val releaseStorePassword = (keyProperties.getProperty("storePassword")
    ?: System.getenv("PAWSITIVE_KEYSTORE_PASSWORD"))?.trim().orEmpty()
val releaseKeyAlias = (keyProperties.getProperty("keyAlias")
    ?: System.getenv("PAWSITIVE_KEY_ALIAS"))?.trim().orEmpty()
val releaseKeyPassword = (keyProperties.getProperty("keyPassword")
    ?: System.getenv("PAWSITIVE_KEY_PASSWORD"))?.trim().orEmpty()

val hasReleaseSigningConfig = releaseStoreFilePath.isNotEmpty() &&
    releaseStorePassword.isNotEmpty() &&
    releaseKeyAlias.isNotEmpty() &&
    releaseKeyPassword.isNotEmpty()

android {
    namespace = "party.enzomtp.pawsitive.watch"
    compileSdk = 35

    defaultConfig {
        // MUST match Phone App's applicationId AND signing keystore so Google Play Services
        // Wear OS Data Layer (DataClient / MessageClient) can deliver messages over Bluetooth.
        applicationId = "com.enzomtp.pawsitive"
        minSdk = 30
        targetSdk = 35
        versionCode = 2
        versionName = "1.3.0"
    }

    signingConfigs {
        if (hasReleaseSigningConfig) {
            create("release") {
                storeFile = rootProject.file(releaseStoreFilePath)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (hasReleaseSigningConfig) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "/META-INF/*.kotlin_module"
            excludes += "/META-INF/versions/**"
            excludes += "DebugProbesKt.bin"
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2025.05.00")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")

    // Wear OS Compose Material 3, Ambient Mode, Tiles, Complications, Ongoing Activity & Health Services
    implementation("androidx.wear:wear:1.3.0")
    implementation("androidx.wear:wear-ongoing:1.1.0")
    implementation("androidx.fragment:fragment:1.8.5")
    implementation("androidx.wear.compose:compose-material3:1.5.0")
    implementation("androidx.wear.compose:compose-foundation:1.5.0")
    implementation("androidx.wear.tiles:tiles:1.4.1")
    implementation("androidx.wear.protolayout:protolayout:1.2.1")
    implementation("androidx.wear.protolayout:protolayout-material:1.2.1")
    implementation("androidx.wear.watchface:watchface-complications-data-source-ktx:1.2.1")
    implementation("androidx.health:health-services-client:1.0.0-rc02")
    implementation("com.google.android.gms:play-services-wearable:19.0.0")
    implementation("com.google.guava:listenablefuture:1.0")
    implementation("androidx.concurrent:concurrent-futures:1.2.0")

    // Networking & Coroutines
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.9.0")

    // Unit Testing
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("org.json:json:20231013")
}

gradle.taskGraph.whenReady {
    val buildingRelease = allTasks.any { task ->
        task.name.contains("Release", ignoreCase = true) &&
            (task.name.startsWith("assemble") || task.name.startsWith("bundle") || task.name.startsWith("package"))
    }
    if (buildingRelease && !hasReleaseSigningConfig) {
        throw GradleException(
            "Release signing config is missing. Provide WatchApp/key.properties " +
                "(storeFile, storePassword, keyAlias, keyPassword) or set " +
                "PAWSITIVE_KEYSTORE_PATH, PAWSITIVE_KEYSTORE_PASSWORD, " +
                "PAWSITIVE_KEY_ALIAS, and PAWSITIVE_KEY_PASSWORD."
        )
    }
}
