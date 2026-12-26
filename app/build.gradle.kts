plugins {
    id("com.android.application")
}

android {
    namespace = "io.github.cheldanya.testcast"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.cheldanya.testcast"
        minSdk = 23
        targetSdk = 36
        versionCode = 44
        versionName = "0.7.7"
        testInstrumentationRunner = "android.test.InstrumentationTestRunner"
    }

    buildTypes {
        getByName("debug") {
            // CI debug APKs use ephemeral signing certificates. Install the preview
            // alongside the stable package rather than requiring users to uninstall
            // a previously signed receiver and lose its imported credentials.
            applicationIdSuffix = ".preview"
            versionNameSuffix = "-preview"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation("androidx.activity:activity:1.10.1")
    implementation("androidx.media3:media3-exoplayer:1.11.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.11.1")
    implementation("androidx.media3:media3-exoplayer-dash:1.11.1")
    implementation("androidx.media3:media3-exoplayer-smoothstreaming:1.11.1")
    implementation("androidx.media3:media3-ui:1.11.1")
    implementation("androidx.media3:media3-datasource-okhttp:1.11.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("androidx.webkit:webkit:1.15.0")
    implementation("com.google.android.material:material:1.13.0")

    implementation("org.bouncycastle:bcprov-jdk18on:1.80")
    implementation("org.bouncycastle:bcpkix-jdk18on:1.80")

    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
}
