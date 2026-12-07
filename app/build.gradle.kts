plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "app.voicemorph"
    compileSdk = 35

    defaultConfig {
        applicationId = "app.voicemorph"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"

        // Two ABIs keep the APK small and cover every current phone.
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
        externalNativeBuild {
            cmake { arguments += listOf("-DANDROID_STL=c++_shared") }
        }
    }

    // lite   = DSP voices only, tiny APK.
    // neural = same app plus ONNX Runtime so voice packs can ship a neural model.
    flavorDimensions += "engine"
    productFlavors {
        create("lite") { dimension = "engine" }
        create("neural") {
            dimension = "engine"
            applicationIdSuffix = ".neural"
            versionNameSuffix = "-neural"
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    buildFeatures { prefab = true }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Signed with the debug key so the APK installs straight from GitHub Actions.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
}

dependencies {
    implementation("com.google.oboe:oboe:1.9.0")
    add("neuralImplementation", "com.microsoft.onnxruntime:onnxruntime-android:1.19.2")
}
