plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// GitHub Actions sets these from repo secrets so every build has the same signature (updates install over the old app).
val keystore: String? = System.getenv("KEYSTORE_FILE")

android {
    namespace = "com.bgwgames.netalarm"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.bgwgames.netalarm"
        minSdk = 27
        targetSdk = 35
        versionCode = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
        versionName = "1.$versionCode"
    }

    signingConfigs {
        create("release") {
            if (keystore != null) {
                storeFile = file(keystore)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = "netalarm"
                keyPassword = System.getenv("KEYSTORE_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName(if (keystore != null) "release" else "debug")
        }
    }

    sourceSets["main"].assets.srcDirs("../sounds") // the same sound files the server uses
    androidResources { noCompress += listOf("mp3", "ogg", "wav", "m4a") }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    lint { checkReleaseBuilds = false }
}

dependencies { testImplementation("junit:junit:4.13.2") }
