// SPDX-License-Identifier: BSD-3-Clause
buildscript {
    dependencies {
        // The Android plugin brings an older Kotlin along. This makes it use the one of the version catalog.
        classpath(libs.kotlin.gradle.plugin)
    }
}

plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
}
