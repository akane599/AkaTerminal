// termux-app terminal-emulator v0.118.0 (GPLv3), vendored from
// https://github.com/termux/termux-app/tree/v0.118.0/terminal-emulator.
// Pure Java: upstream's JNI pty and subprocess are gone. Local changes:
// TerminalSession.java (runs over a TerminalTransport such as SSH or Mosh; resizes coalesced by
// PtySizeCoalescer.java),
// TerminalEmulator.java (CSI < / CSI = consumed, not printed),
// TerminalBuffer.java (the word at a tap spans wrapped rows in the transcript, in
// linear time) and
// TerminalColorScheme.java (default text, background and cursor are the app's tokens).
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
