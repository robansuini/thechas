plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "app.chas.cleaner"
    compileSdk = 36

    defaultConfig {
        applicationId = "app.chas.cleaner"
        minSdk = 30          // Android 11+
        targetSdk = 36
        val run = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
        versionCode = 100 + run
        versionName = "2.0.$run"
    }

    // Official releases are signed in GitHub Actions with a key stored in the repository's
    // secrets. Without those secrets (forks, local builds) the debug key is used: fine for
    // testing, but it can't update an official install.
    val ksFile = System.getenv("CHAS_KEYSTORE_PATH")?.let { file(it) }
    signingConfigs {
        if (ksFile != null && ksFile.exists()) {
            create("official") {
                storeFile = ksFile
                storePassword = System.getenv("CHAS_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("CHAS_KEY_ALIAS")
                keyPassword = System.getenv("CHAS_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.findByName("official") ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}
