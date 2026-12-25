// SPDX-License-Identifier: BSD-3-Clause
plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

// The Android that Robolectric runs the tests with, on the computer. Gradle downloads it like every other library.
val robolectricAndroid = configurations.create("robolectricAndroid") { isTransitive = false }
val androidForTests = layout.buildDirectory.dir("android-for-tests")
val copyAndroidForTests = tasks.register<Copy>("copyAndroidForTests") {
    from(robolectricAndroid)
    into(androidForTests)
}

android {
    namespace = "cash.ombre.wallet"
    compileSdk {
        version = release(libs.versions.compileSdk.get().toInt()) {
            minorApiLevel = libs.versions.compileSdkMinor.get().toInt()
        }
    }
    buildToolsVersion = libs.versions.buildTools.get()

    defaultConfig {
        applicationId = "cash.ombre.wallet"   // for good: with another one, Android would take the app for another app
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        versionCode = 1
        versionName = "0.1.0"
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"   // so that it can be installed next to a release
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            vcsInfo.include = false   // a build from a folder without Git has to give the same file
        }
    }

    buildFeatures {
        buildConfig = true
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // A list of all libraries, encrypted for Google. Nobody else could check what is in it.
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    // Some libraries bring native code that is ready to use. Gradle would strip it, but only where an NDK is installed,
    // and so the file would depend on the computer.
    packaging.jniLibs.keepDebugSymbols.add("**/*.so")

    lint {
        warningsAsErrors = true
        abortOnError = true
        // These only ask whether there is something newer by now. A build that was good has to stay good.
        disable += setOf("AndroidGradlePluginVersion", "GradleDependency", "NewerVersionAvailable", "OldTargetApi")
    }

    testOptions.unitTests {
        isIncludeAndroidResources = true
        all {
            it.maxHeapSize = "2g"
            // Robolectric would download Android by itself, and nobody would compare the checksum.
            it.systemProperty("robolectric.offline", "true")
            it.systemProperty("robolectric.dependency.dir", androidForTests.get().asFile.path)
            it.systemProperty("robolectric.sqliteMode", "LEGACY")   // the other mode is native code; the app has no database
            it.dependsOn(copyAndroidForTests)
        }
    }
}

// It would help to read crash reports. The app sends none.
composeCompiler {
    includeComposeMappingFile = false
}

kotlin {
    compilerOptions {
        freeCompilerArgs.add("-Wextra")
        allWarningsAsErrors = true
        progressiveMode = true
    }
}

dependencies {
    implementation(project(":logic"))
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.material3)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.navigation3.ui)
    implementation(libs.coroutines.android)

    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test.junit4)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.kotlin.test.junit)
    testImplementation(libs.robolectric) {
        exclude("org.robolectric", "nativeruntime-dist-compat")   // about 100 MB of ready-made native code, not needed here
    }
    robolectricAndroid(libs.robolectric.android)
}
