plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.xry.assistant"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.xry.assistant"
        minSdk = 26
        targetSdk = 36
        versionCode = 4
        versionName = "4.0"
        // Phones are ARM; -Pemulator adds the desktop emulator.
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") + if (project.hasProperty("emulator")) listOf("x86_64") else emptyList() }
    }
    buildTypes {
        release {
            // Signed with the debug key so the APK installs directly; use a real key before publishing.
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging {
        // Compress code inside the APK to keep the download small.
        dex.useLegacyPackaging = true
        jniLibs.useLegacyPackaging = true
        resources.excludes += setOf("META-INF/DEPENDENCIES", "META-INF/LICENSE*", "META-INF/NOTICE*", "META-INF/INDEX.LIST")
    }
}

kotlin { jvmToolchain(21); compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

dependencies {
    implementation("com.anthropic:anthropic-java:3.27.0")
    implementation("com.caverock:androidsvg-aar:1.4")
    // Both run on the phone and ship inside the app.
    implementation("com.google.mlkit:face-detection:16.1.7")
    implementation("com.google.mlkit:segmentation-selfie:16.0.0-beta6")
    // Cuts out any subject, not only people. Google Play services downloads its model on first use.
    implementation("com.google.android.gms:play-services-mlkit-subject-segmentation:16.0.0-beta1")
    testImplementation("junit:junit:4.13.2")
}
