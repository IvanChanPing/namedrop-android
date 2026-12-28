// :daptap — DapTap (github.com/CodingGenius0001/namedrop-android, commit e2a2c8e) as a library.
// TEMPORARY, for testing: DapTap has no license, so this module must not go into Bada or Super Drop themselves. See NOTICE.md.
// Dependency versions are DapTap's own.
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "com.keshav.daptap"
    compileSdk = libs.versions.compileSdk.get().toInt()
    defaultConfig {
        minSdk = 26
        buildConfigField("String", "WEB_BASE", "\"https://ivanchanping.github.io/namedrop-android/\"")
        // Public ntfy servers run by volunteers: ntfy.sh itself refuses messages from web pages. Same list as in the web card page.
        buildConfigField("String", "RELAY_BASE", "\"https://ntfy.adminforge.de/ https://ntfy.envs.net/ https://ntfy.tedomum.fr/\"")
        buildConfigField("String", "VERSION_NAME", "\"1.0.47-bada\"")
        // Higher than any DapTap release, so its updater never offers to install the separate app.
        buildConfigField("int", "VERSION_CODE", "1000000")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        buildConfig = true
    }
    testOptions { unitTests.isReturnDefaultValues = true }
}

kotlin { jvmToolchain(17) }

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation(libs.kotlinx.coroutines.android)
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.6.3")
    implementation(files("libs/kwik-0.10.3-daptap.jar"))
    implementation("tech.kwik:agent15:3.1")
    implementation("at.favre.lib:hkdf:2.0.0")
    implementation("com.io7m.repackage.io.whitfin:io.whitfin.siphash:2.0.1")
    implementation("tech.kwik:qpack:2.0")
    implementation("com.googlecode.plist:dd-plist:1.28")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}
