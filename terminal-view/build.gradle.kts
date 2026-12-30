// termux-app terminal-view v0.118.3 (GPLv3, commit 5b657c6adf4304e5198951ce815fe0205dcac29c),
// vendored verbatim from https://github.com/termux/termux-app/tree/v0.118.3/terminal-view.
// See UPSTREAM.md for provenance and verification notes.
plugins {
    id("com.android.library")
}

android {
    namespace = "com.termux.view"
    compileSdk = 36
    buildToolsVersion = "36.0.0"

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(libs.androidx.annotation)
    api(project(":terminal-emulator"))
    testImplementation(libs.junit)
}
