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
        // Fixed here so anyone (F-Droid included) builds the same version from a tag.
        // To release: bump both, commit, then push a tag named v<versionName>.
        versionCode = 220
        versionName = "2.2.0"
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

    // Lint runs on its own in CI (lintDebug) and fails the build on errors; release builds
    // also run the quick "vital" check.
    lint {
        checkReleaseBuilds = true
        abortOnError = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    // Unit tests only: nothing here goes into the APK, which only carries Kotlin's standard library.
    testImplementation("junit:junit:4.13.2")
}
