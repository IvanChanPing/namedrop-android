// :namedrop-ui — the iOS NameDrop animation from github.com/enkai-liu/namedrop-re-public (commit 4247c86,
// android/namedrop-card/ui), MIT, see LICENSE. The sources are unchanged.
plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.namedrop.ui"
    compileSdk = libs.versions.compileSdk.get().toInt()
    defaultConfig {
        // The animation itself needs Android 13. The app only shows it where an iPhone tap works, which is Android 17.
        minSdk = 26
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
