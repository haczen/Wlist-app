plugins {
    alias(libs.plugins.android.application)
}


android {
    namespace = "com.wlist.mobile"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.wlist.mobile"
        minSdk = 24
        targetSdk = 35
        versionCode = 18
        versionName = "1.11.5"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            optimization {
                enable = true
                packageScope = setOf("androidx.**", "kotlin.**", "kotlinx.**")
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.core.ktx)
    implementation(libs.material)
    // sherpa-onnx AAR is not on Maven Central/JitPack at a stable coordinate; fetch it into app/libs/
    // (see app/libs/README.md). vosk and jna come from Maven Central.
    implementation(libs.vosk.android)
    // JNA's POM publishes both aar and jar variants; new AGP resolves both and
    // trips "duplicate class" at checkDebugDuplicateClasses. Pin the aar variant
    // with the @aar classifier so only the Android artifact is used.
    implementation("net.java.dev.jna:jna:${libs.versions.jna.get()}@aar")
    implementation(files("libs/sherpa-onnx.aar"))
    implementation("org.jetbrains.kotlin:kotlin-stdlib:2.3.21")
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
}
