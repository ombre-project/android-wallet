// SPDX-License-Identifier: BSD-3-Clause
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
}

// Android 9 has little more than the class library of Java 8. With that one, the compiler refuses what is newer.
java {
    sourceCompatibility = JavaVersion.VERSION_1_8
    targetCompatibility = JavaVersion.VERSION_1_8
}

kotlin {
    explicitApi()
    compilerOptions {
        jvmTarget = JvmTarget.JVM_1_8
        freeCompilerArgs.addAll("-Xjdk-release=1.8", "-Wextra")
        allWarningsAsErrors = true
        progressiveMode = true
    }
}

// Gradle builds the Kotlin side only. For the C++ side, see tools/build_bridge.py.
dependencies {
    api(project(":logic"))
    testImplementation(libs.kotlin.test.junit)
    testImplementation(libs.serialization.json)
}
