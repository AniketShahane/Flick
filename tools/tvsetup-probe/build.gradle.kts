// Runs the phone's own adb client (sender/.../tvsetup) from a computer against a real TV, so the
// protocol can be proven on real hardware without installing a phone build. Never part of an APK.
plugins {
    kotlin("jvm") version "2.3.21"
    application
}

kotlin {
    jvmToolchain(21)
    sourceSets.main {
        kotlin.srcDir("../../sender/src/main/java")
        // Only the pure-JVM half of the adb client: the Android TLS and NSD adapters stay behind.
        kotlin.include(
            "com/flick/sender/tvsetup/Adb*.kt",
            "com/flick/sender/tvsetup/Spake2.kt",
            "com/flick/sender/tvsetup/TvSetupApi.kt",
            "com/flick/sender/tvsetup/TvSetupCommands.kt",
            "com/flick/sender/tvsetupprobe/**",
        )
    }
}

dependencies {
    implementation("org.bouncycastle:bctls-jdk18on:1.87")
}

application {
    mainClass.set("com.flick.sender.tvsetupprobe.ProbeKt")
}

tasks.named<JavaExec>("run") {
    standardInput = System.`in`
}
