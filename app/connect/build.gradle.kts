// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
}

group = "bid.shlf"
version = "1.0.0"

dependencies {
    api(libs.coroutines.core)
    testImplementation(libs.junit)
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_11
        allWarningsAsErrors = true
        freeCompilerArgs.add("-Xjdk-release=11")
    }
}

java {
    targetCompatibility = JavaVersion.VERSION_11
}
