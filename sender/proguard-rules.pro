# R8 rules for the phone app. The release build runs R8 in full mode, so anything
# reached by name rather than by a static reference has to be named here.
#
# Bias: keep too much rather than too little. A release APK a few hundred
# kilobytes larger is not a defect; one that crashes when the user opens the
# scanner or starts the server is.

# Readable failure diagnostics. FlickLog records `e.javaClass.simpleName` and the
# in-app Diagnostics sheet shows those lines to the user, so obfuscated exception
# names would silently gut a shipped feature.
-keepnames class * extends java.lang.Throwable
-keepattributes SourceFile,LineNumberTable,Signature,Exceptions,InnerClasses,EnclosingMethod
-renamesourcefileattribute SourceFile

# Ktor 3 (CIO server, CIO client, client websockets). Kept whole on purpose. The
# rules Ktor itself ships (ktor-utils-jvm 3.4.4, META-INF/proguard/ktor.pro) cover only
# its AtomicFU volatile fields and the ServiceLoader-found client engines, Ktor
# publishes no R8 guidance beyond them, and ktor-server-core lists a config loader
# (HoconConfigLoader) in META-INF/services whose library is not on this classpath.
# Every path through here — the media server's range GETs, the control WebSocket, the
# TV library link, OpenSubtitles — is the app; a narrower rule waits for a release
# build smoke-tested end to end on a device.
-keep class io.ktor.** { *; }
-dontwarn io.ktor.**
-dontwarn kotlinx.io.**

# kotlinx-coroutines needs nothing here: kotlinx-coroutines-core-jvm and
# kotlinx-coroutines-android ship their own R8 rules (the AtomicFU volatile fields, and
# the main-dispatcher ServiceLoader shortcut that a blanket keep would defeat).
-dontwarn kotlinx.coroutines.**

# slf4j-simple is Ktor's logging backend. slf4j-api finds it only through
# META-INF/services/org.slf4j.spi.SLF4JServiceProvider; R8 keeps service files and
# their implementations, and this names the one class anyway because the lookup passes
# a class loader R8 may not be able to rewrite. Everything else in slf4j is reached by reference.
# A miss would not crash — slf4j falls back to a no-op logger — but it would silence
# Ktor's own failure logs.
-keep class org.slf4j.simple.SimpleServiceProvider { public <init>(); }
-dontwarn org.slf4j.**

# ML Kit barcode scanning, bundled-model variant. Its AARs ship most of what the
# runtime needs (read in the 17.3.0 / 18.11.0 / firebase-components 16.1.0 artifacts):
# the fields the barhopper native library reads through JNI carry @UsedByNative, kept
# by mlkit:common's rule; native method names and the bundled protobuf messages' fields
# are kept by barcode-scanning's own. The one gap is the component registrars, which
# ML Kit instantiates by name from manifest metadata through their no-argument
# constructor: firebase-components ships `-keep class * implements ComponentRegistrar`
# with no member list, and in full mode that keeps the class but not its constructor.
# The pairing QR scan is the release smoke test that proves it.
-keep class * implements com.google.firebase.components.ComponentRegistrar { <init>(); }
-dontwarn com.google.mlkit.**
-dontwarn com.google.android.gms.**

# Media3 session/common for the phone's media notification. The library ships consumer
# rules for its own reflective lookups; these cover the classpath references to the
# ExoPlayer and decoder-extension siblings that this module deliberately does not depend
# on at all, and the Guava internals Media3 drags in with them.
#
# Named sibling by sibling rather than as androidx.media3.**: the wide form also covers
# media3-common and media3-session, which ARE on this classpath, so a genuinely missing
# class inside the session's own graph would be silenced instead of reported.
-dontwarn androidx.media3.exoplayer.**
-dontwarn androidx.media3.extractor.**
-dontwarn androidx.media3.decoder.**
-dontwarn androidx.media3.container.**
-dontwarn androidx.media3.datasource.**
-dontwarn com.google.common.**

# No kotlinx-serialization rules: this module applies no serialization plugin and
# every wire format is hand-rolled on org.json. Should that change, the runtime ships
# its own rules (kotlinx-serialization-core-jvm, META-INF/com.android.tools/r8/).
-keepattributes RuntimeVisibleAnnotations,AnnotationDefault
-dontwarn kotlinx.serialization.**

# Annotation-only and JVM-only classpath references pulled in transitively by
# Guava, CameraX, Coil/OkHttp and ML Kit. None exist on Android, and R8 fails the
# build on missing classes unless they are named.
-dontwarn java.lang.ClassValue
-dontwarn java.lang.instrument.**
-dontwarn java.lang.management.**
-dontwarn javax.annotation.**
-dontwarn javax.lang.model.**
-dontwarn javax.naming.**
-dontwarn sun.misc.**
-dontwarn org.checkerframework.**
-dontwarn afu.org.checkerframework.**
-dontwarn com.google.errorprone.annotations.**
-dontwarn com.google.j2objc.annotations.**
-dontwarn org.jspecify.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn org.ietf.jgss.**
