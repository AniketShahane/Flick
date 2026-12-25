plugins {
    alias(libs.plugins.android.test)
}

// The release-gate journeys. They drive the installed RELEASE builds of both apps as a person
// would, so nothing here may reference app classes: R8 renames them, and the only stable
// surface is the accessibility tree.
android {
    namespace = "com.flick.e2e"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        minSdk = 28
        targetSdk = libs.versions.targetSdk.get().toInt()
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    enableKotlin = true

    // A com.android.test module must name a target, but this one instruments itself: the same
    // APK runs against the phone app on one emulator and the TV app on the other, neither of
    // which it could be bound to as an instrumentation target.
    targetProjectPath = ":sender"
    experimentalProperties["android.experimental.self-instrumenting"] = true
}

dependencies {
    implementation("junit:junit:4.13.2")
    implementation("androidx.test.ext:junit:1.2.1")
    implementation("androidx.test:runner:1.6.2")
    implementation("androidx.test.uiautomator:uiautomator:2.4.0")
}
