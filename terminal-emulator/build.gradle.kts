// termux-app terminal-emulator v0.118.3 (GPLv3, commit 5b657c6adf4304e5198951ce815fe0205dcac29c),
// vendored from https://github.com/termux/termux-app/tree/v0.118.3/terminal-emulator.
// Pure Java: upstream's JNI pty and subprocess are removed; see UPSTREAM.md for provenance and
// the full list of AkaSSH and security/correctness patches maintained on top.
plugins {
    id("com.android.library")
}

android {
    namespace = "com.termux.terminal"
    compileSdk = 36
    buildToolsVersion = "36.0.0"

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests {
            isReturnDefaultValues = true
        }
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}
