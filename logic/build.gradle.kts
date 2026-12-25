// SPDX-License-Identifier: BSD-3-Clause
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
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

dependencies {
    api(project(":core"))
    implementation(libs.serialization.json)
    testImplementation(libs.kotlin.test.junit)
}
