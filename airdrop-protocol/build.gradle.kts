// :airdrop-protocol — what an iPhone and a sender say to each other after a tap:
// the NFC handshake, the mDNS lookup, and QUIC + HTTP/3. Like :core-protocol it has
// no `android.*` imports, so all of it runs in JVM tests.
//
// It is Java because most of it is adapted from namedrop-re-public (MIT, see
// LICENSE-namedrop-re-public); staying close to that code keeps its fixes easy to
// carry over.

plugins {
    `java-library`
    // 8.3.x: Shadow 9 needs a newer Gradle than this project uses.
    id("com.gradleup.shadow") version "8.3.11"
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(17))
    }
}

dependencies {
    // QUIC and TLS 1.3 in pure Java (LGPL-3.0). DatagramSocketFactory is part of our API.
    api(libs.kwik)
    implementation(libs.agent15)
    implementation(libs.qpack)
    // Apple's binary property lists (MIT).
    implementation(libs.dd.plist)

    testImplementation(libs.junit.jupiter.api)
    testImplementation(libs.truth)
    testRuntimeOnly(libs.junit.jupiter.engine)
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    testLogging {
        events("passed", "skipped", "failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

// The app also contains DapTap, which brings older, patched copies of the same libraries. The jar the app gets
// (configuration "shadow") therefore carries ours under other package names.
tasks.shadowJar {
    listOf(
        "tech.kwik" to "kwik",
        "at.favre.lib" to "favre",
        "io.whitfin" to "whitfin",
        "com.dd.plist" to "plist",
    ).forEach { (original, short) -> relocate(original, "dev.bluehouse.bada.airdrop.shaded.$short") }
    // Agent15's own key exchange does not run on Android; the app's resources name ours instead.
    exclude("META-INF/services/**", "META-INF/maven/**", "META-INF/versions/**")
}
