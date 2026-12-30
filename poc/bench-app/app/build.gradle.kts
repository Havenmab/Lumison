plugins {
    id("com.android.application")
}

android {
    namespace = "com.havenmab.lumison.pocbench"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }
    defaultConfig {
        applicationId = "com.havenmab.lumison.pocbench"
        minSdk = 31
        targetSdk = 37
        versionCode = 2
        versionName = "0.2"
        ndk {
            abiFilters += "arm64-v8a"
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
}

dependencies {
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.31.0")
}
