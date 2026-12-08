// Top-level build file. Shared plugins are declared here with `apply false`
// so each module can apply them via `alias(libs.plugins.*)` in its own
// build.gradle.kts. Versions are centralized in gradle/libs.versions.toml.
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.compose) apply false
    // Gradle resolves a plugin marker and its whole classpath at configuration
    // time even under `apply false`, so these two put the com.android.test and
    // benchmark chains ahead of every invocation — `:sender:assembleDebug`
    // included. None of that chain ships in a stock Gradle cache, so the first
    // build on a machine must be online; CLAUDE.md lists the coordinates.
    alias(libs.plugins.android.test) apply false
    alias(libs.plugins.androidx.baselineprofile) apply false
}

/**
 * Both apps' `versionCode`: the commit count of HEAD (docs/design/update-channel.md §9). The
 * phone only offers the TV a build with a higher number, and Android refuses a lower one, so
 * the number has to grow along main; merge commits keep main's count above every branch merged
 * into it. A shallow clone counts only its own depth, which reads as older, never newer, so a
 * publishing build must check out full history. 5 is the last hand-set code, for a tree with
 * no git at all.
 */
val flickBuildNumber: Int by extra(
    runCatching {
        providers.exec { commandLine("git", "rev-list", "--count", "HEAD") }
            .standardOutput.asText.get().trim().toInt()
    }.getOrDefault(5),
)

/**
 * `-Pflick.store=play` makes a Google Play build: no carried TV build, no install permissions,
 * no `/update` route (update-channel.md §13). Play forbids apps that update themselves or carry
 * another APK.
 */
val flickPlayStore: Boolean by extra(providers.gradleProperty("flick.store").orNull == "play")
