plugins {
    id("com.android.application")
}

android {
    namespace = "com.havenmab.lumison.tflitebench"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }
    ndkVersion = "27.1.12297006"
    defaultConfig {
        applicationId = "com.havenmab.lumison.tflitebench"
        minSdk = 31
        targetSdk = 37
        versionCode = 4
        versionName = "0.4"
        ndk {
            abiFilters += "arm64-v8a"
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
}

dependencies {
    implementation("com.google.ai.edge.litert:litert:2.5.0")
}
