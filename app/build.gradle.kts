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
        versionCode = 1
        versionName = "1.0"
        // Real phones only; pass -Pabi=x86_64 to build for an emulator.
        ndk { abiFilters += (findProperty("abi") as String?)?.split(',') ?: listOf("arm64-v8a", "armeabi-v7a") }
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
    implementation("com.google.mlkit:translate:17.0.3")
    implementation("com.google.mlkit:language-id:17.0.6")
    implementation("com.google.mlkit:text-recognition:16.0.1")
    implementation("com.anthropic:anthropic-java:3.27.0")
    testImplementation("junit:junit:4.13.2")
}
