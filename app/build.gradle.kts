// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

import groovy.json.JsonSlurper
import java.net.URI
import java.security.MessageDigest
import javax.inject.Inject

// The Android plugin and lint bring versions with known vulnerabilities.
buildscript {
    dependencies {
        constraints {
            libs.bundles.build.tools.get().forEach { classpath(it) }
        }
    }
}

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

val catalogueRelease = "catalogue-2026-12-23"
val catalogueManifestSha256 =
    "2952b68e23c991a318c166fa8d120479117a8167baf2b30bd2c9bdffccb2d75c"
val catalogueFormat = 2
val cmakeVersion = "3.31.6"
val bundledPacks = "(de|en|es|pt|zh)-(core|ranks)-.*"
val appLocales = file("src/main/res").list().orEmpty()
    .filter { it.matches(Regex("values-[a-z]{2,3}(-r[A-Z]{2})?")) }
    .map { it.removePrefix("values-") }
    .plus("en")
    .sorted()

data class Distribution(
    val catalogue: Boolean,
    val scanModel: Boolean,
    val updater: Boolean,
)

val distributions = mapOf(
    "github" to Distribution(catalogue = true, scanModel = true, updater = true),
    "update" to Distribution(catalogue = false, scanModel = false, updater = true),
    "fdroid" to Distribution(catalogue = false, scanModel = true, updater = false),
)

android {
    namespace = "dev.tn3w.shelf"
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }

    ndkVersion = "30.0.16248370"

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = cmakeVersion
        }
    }

    defaultConfig {
        applicationId = "dev.tn3w.shelf"
        minSdk = 26
        targetSdk = 37
        versionCode = 21
        versionName = "1.9.0"
        val runner = providers.gradleProperty("runner").getOrElse("Screenshots")
        testInstrumentationRunner = "dev.tn3w.shelf.$runner"
        buildConfigField("int", "CATALOGUE_FORMAT", "$catalogueFormat")
        externalNativeBuild {
            cmake {
                abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
            }
        }
    }

    flavorDimensions += "distribution"
    productFlavors {
        distributions.forEach { (name, distribution) ->
            create(name) {
                dimension = "distribution"
                buildConfigField("boolean", "BUNDLED_CATALOGUE", "${distribution.catalogue}")
                buildConfigField("boolean", "BUNDLED_SCAN_MODEL", "${distribution.scanModel}")
                buildConfigField("boolean", "UPDATER", "${distribution.updater}")
            }
        }
    }

    signingConfigs {
        create("release") {
            val keystore = System.getenv("KEYSTORE_FILE")
            if (keystore != null) {
                storeFile = file(keystore)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            optimization {
                enable = true
            }
            if (System.getenv("KEYSTORE_FILE") != null) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    androidResources {
        noCompress += "bin"
        generateLocaleConfig = true
        localeFilters += appLocales
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
            keepDebugSymbols += "**/*.so"
        }
        resources {
            excludes += listOf(
                "org/apache/commons/codec/**",
                "kotlin/**",
                "DebugProbesKt.bin",
                "META-INF/*.version",
                "META-INF/version-control-info.textproto",
            )
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
}

abstract class DownloadCatalogue : DefaultTask() {
    @get:Input
    abstract val release: Property<String>

    @get:Input
    abstract val manifestSha256: Property<String>

    @get:Input
    abstract val format: Property<Int>

    @get:Input
    abstract val filter: Property<String>

    @get:OutputDirectory
    abstract val output: DirectoryProperty

    @TaskAction
    fun download() {
        val base = "https://dl.shlf.bid/${release.get()}"
        val manifestBytes = fetch("$base/manifest.json")
        check(digest(manifestBytes) == manifestSha256.get()) {
            "manifest checksum mismatch"
        }
        val manifest = JsonSlurper().parse(manifestBytes) as Map<*, *>
        check(manifest["format"] == format.get()) {
            "catalogue format ${manifest["format"]} is not supported"
        }
        val directory = output.get().asFile
        directory.deleteRecursively()
        directory.mkdirs()
        directory.resolve("manifest.json").writeBytes(manifestBytes)
        val segments = (manifest["segments"] as List<*>).map { it as Map<*, *> }
        val wanted = Regex(filter.get())
        for (segment in segments.filter { wanted.matches(it["id"] as String) }) {
            val id = segment["id"]
            val bytes = fetch(segment["url"] as String)
            check(digest(bytes) == segment["sha256"]) { "checksum mismatch for $id" }
            directory.resolve("$id.bin").writeBytes(bytes)
        }
    }

    private fun fetch(url: String) = URI(url).toURL().readBytes()

    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256")
        .digest(bytes)
        .joinToString("") { "%02x".format(it) }
}

fun catalogueTask(taskName: String, packs: String) =
    tasks.register<DownloadCatalogue>(taskName) {
        release = catalogueRelease
        manifestSha256 = catalogueManifestSha256
        format = catalogueFormat
        filter = packs
        output = layout.buildDirectory.dir("generated/$taskName")
    }

val catalogueAssets = catalogueTask("downloadCatalogue", bundledPacks)
val manifestAssets = catalogueTask("downloadManifest", "")

abstract class BuildNative : DefaultTask() {
    @get:Inject
    abstract val exec: ExecOperations

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val source: DirectoryProperty

    @get:Internal
    abstract val ndk: DirectoryProperty

    @get:Input
    abstract val ndkVersion: Property<String>

    @get:Input
    abstract val minSdk: Property<Int>

    @get:Internal
    abstract val cmake: DirectoryProperty

    /** Rust targets by ABI. Empty builds for this computer. */
    @get:Input
    abstract val targets: MapProperty<String, String>

    @get:Internal
    abstract val cache: DirectoryProperty

    @get:OutputDirectory
    abstract val output: DirectoryProperty

    @TaskAction
    fun build() {
        val abis = targets.get()
        if (abis.isEmpty()) return copy(cargo(emptyMap()).resolve("debug"), "host")
        val options = abis.values.flatMap { listOf("--target", it) }
        val variables = abis.values.map(::toolchain).reduce { all, next -> all + next }
        val built = cargo(variables, "--release", *options.toTypedArray())
        abis.forEach { (abi, target) -> copy(built.resolve("$target/release"), abi) }
    }

    private fun toolchain(target: String): Map<String, String> {
        val system = target.replace("armv7", "armv7a") + minSdk.get()
        val compiler = "${tools()}/bin/$system-clang"
        val name = target.replace('-', '_')
        return mapOf(
            "CARGO_TARGET_${name.uppercase()}_LINKER" to compiler,
            "CC_$name" to compiler,
            "CXX_$name" to "$compiler++",
            "AR_$name" to "${tools()}/bin/llvm-ar",
            "BORING_BSSL_RUST_CPPLIB_$name" to "c++_static",
            "BINDGEN_EXTRA_CLANG_ARGS_$name" to "${headers()} --target=$system",
        )
    }

    private fun tools() = ndk.get().dir("toolchains/llvm/prebuilt/linux-x86_64").asFile

    private fun headers(): String {
        val version = tools().resolve("lib/clang").list().orEmpty().single()
        return "-resource-dir=${tools()}/lib/clang/$version"
    }

    private fun cargo(variables: Map<String, String>, vararg options: String): File {
        val path = "${cmake.get().asFile}/bin:${System.getenv("PATH")}"
        exec.exec {
            workingDir = source.get().asFile
            environment("PATH", path)
            environment("CMAKE_GENERATOR", "Ninja")
            environment("CARGO_TARGET_DIR", cache.get().asFile.path)
            environment("ANDROID_NDK_HOME", ndk.get().asFile.path)
            environment("LIBCLANG_PATH", "${tools()}/lib")
            environment("BINDGEN_EXTRA_CLANG_ARGS", headers())
            environment(variables)
            commandLine("cargo", "build", "--locked", *options)
        }
        return cache.get().asFile
    }

    private fun copy(built: File, abi: String) {
        val library = built.resolve("libshelfsync.so")
        library.copyTo(output.file("$abi/${library.name}").get().asFile, overwrite = true)
    }
}

fun nativeTask(taskName: String, abis: Map<String, String>) =
    tasks.register<BuildNative>(taskName) {
        source = layout.projectDirectory.dir("src/main/rust")
        ndk = androidComponents.sdkComponents.ndkDirectory
        ndkVersion = android.ndkVersion
        minSdk = android.defaultConfig.minSdk
        cmake = androidComponents.sdkComponents.sdkDirectory.map {
            it.dir("cmake/$cmakeVersion")
        }
        targets = abis
        cache = layout.buildDirectory.dir("rust")
        output = layout.buildDirectory.dir("generated/$taskName")
    }

val nativeLibrary = nativeTask(
    "buildNative",
    mapOf(
        "arm64-v8a" to "aarch64-linux-android",
        "armeabi-v7a" to "armv7-linux-androideabi",
        "x86_64" to "x86_64-linux-android",
        "x86" to "i686-linux-android",
    ),
)

/** The unit tests send real requests, so they need the library too. */
val testLibrary = nativeTask("buildNativeForTests", emptyMap())

// Both may install the Rust toolchain, which fails when they do it at once.
testLibrary.configure { mustRunAfter(nativeLibrary) }

androidComponents.onVariants { variant ->
    variant.sources.jniLibs?.addGeneratedSourceDirectory(
        nativeLibrary,
        BuildNative::output,
    )
    val distribution = distributions.getValue(variant.flavorName.orEmpty())
    val task = if (distribution.catalogue) catalogueAssets else manifestAssets
    variant.sources.assets?.addGeneratedSourceDirectory(task, DownloadCatalogue::output)
    if (!distribution.scanModel) {
        variant.androidResources.ignoreAssetsPatterns.add("scan.bin")
    }
}

tasks.withType<Test>().configureEach {
    mustRunAfter("minifyGithubReleaseWithR8")
    val library = testLibrary.flatMap { it.output.dir("host") }
    inputs.dir(library)
    systemProperty("java.library.path", library.get().asFile.path)
}

tasks.register<JavaExec>("screenshotBooks") {
    val unitTest = tasks.named<Test>("testGithubDebugUnitTest")
    dependsOn(unitTest.map { it.taskDependencies })
    classpath = files(unitTest.map { it.classpath })
    mainClass = "dev.tn3w.shelf.data.ScreenshotBooksKt"
}

kotlin {
    compilerOptions {
        allWarningsAsErrors = true
        // Failures that do not matter are dropped with runCatching on purpose.
        freeCompilerArgs.addAll(
            "-Xwarning-level=RETURN_VALUE_NOT_USED:warning",
            "-Xwarning-level=RETURN_VALUE_NOT_USED_COERCION:warning",
            "-Xwarning-level=DEPRECATION:warning",
        )
    }
}

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.material3)
    implementation(libs.compose.adaptive)
    implementation(libs.compose.icons)
    implementation(libs.activity.compose)
    implementation(libs.navigation.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.splashscreen)
    implementation(libs.glance)
    implementation(libs.datastore)
    implementation(libs.collection)
    implementation(libs.serialization.json)
    implementation(libs.bookinfo)
    implementation(libs.coil.compose)
    implementation(libs.coil.network)
    implementation(libs.jsoup)
    implementation(libs.re2j)
    implementation(libs.zxing.core)
    implementation(libs.commons.compress)
    implementation(libs.xz)
    testImplementation(libs.junit)

    constraints {
        libs.bundles.build.tools.get().forEach { androidLintTool(it) }
    }
}
