plugins {
    // No version: AGP is already on the build classpath through the root project's
    // `alias(libs.plugins.android.application) apply false`, and `com.android.test` ships in
    // that same AGP jar. Requesting it *with* a version fails plugin resolution
    // ("already on the classpath with an unknown version").
    id("com.android.test")
}

android {
    namespace = "app.pi.benchmark"

    // Mirrors :app's AGP 9 structured compileSdk DSL (Android 17 minor release 37.1) so the
    // harness compiles against the same platform as the app it measures.
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        // Same floor as :app (minSdk 26); macrobenchmark itself only needs 23.
        minSdk = 26
        testApplicationId = "app.pi.benchmark"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // The module measures :app. The self-instrumenting flag makes this APK its own
    // instrumentation target, which is what the macrobenchmark library expects when the
    // harness lives outside the app module.
    targetProjectPath = ":app"
    experimentalProperties["android.experimental.self-instrumenting"] = true
}

dependencies {
    implementation(libs.androidx.test.ext.junit)
    implementation(libs.androidx.test.espresso.core)
    implementation(libs.androidx.test.uiautomator)
    implementation(libs.benchmark.macro.junit4)
}
