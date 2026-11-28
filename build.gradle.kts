import com.android.build.api.variant.KotlinMultiplatformAndroidComponentsExtension
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("multiplatform") version "2.3.20"
    id("com.android.kotlin.multiplatform.library") version "8.13.1"
    `maven-publish`
}

version = providers.gradleProperty("releaseVersion").getOrElse(project.version.toString())

abstract class BuildRust : DefaultTask() {
    @get:Input abstract val platform: Property<String>
    @get:Input abstract val profile: Property<String>
    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection
    @get:OutputDirectory abstract val output: DirectoryProperty
    @get:Inject abstract val exec: ExecOperations

    @TaskAction fun build() {
        val python = if (System.getProperty("os.name").startsWith("Windows")) "python" else "python3"
        exec.exec {
            commandLine(python, "tools/build-native.py", platform.get(),
                "--profile", profile.get(), "--output", output.get().asFile)
        }
    }
}

val rustProfile = providers.gradleProperty("irohProfile").orElse("release")
val rustSources = files(fileTree("native") { include("Cargo.toml", "Cargo.lock", "src/**") },
    "rust-toolchain.toml", "tools/build-native.py", "notices/iroh-kmp/THIRD-PARTY-NOTICES.txt")
fun rustBuild(name: String) = tasks.register<BuildRust>("buildRust" + name.replaceFirstChar { it.uppercase() }) {
    platform.set(name)
    profile.set(rustProfile)
    sources.from(rustSources)
    output.set(layout.buildDirectory.dir(rustProfile.map { "rust-libs/$it/$name" }))
}

val androidRust = rustBuild("android")
val rustTargets = listOf("macosArm64", "macosX64", "iosArm64", "iosSimulatorArm64", "iosX64", "linuxX64", "mingwX64")
    .associateWith { rustBuild(it) }
val hostOs = System.getProperty("os.name")
val hostArch = System.getProperty("os.arch")
fun desktopHost(): String = when {
    hostOs.startsWith("Mac") && hostArch in setOf("aarch64", "arm64") -> "macosArm64"
    hostOs.startsWith("Mac") && hostArch in setOf("x86_64", "amd64") -> "macosX64"
    hostOs.startsWith("Linux") && hostArch in setOf("x86_64", "amd64") -> "linuxX64"
    hostOs.startsWith("Windows") && hostArch in setOf("x86_64", "amd64") -> "mingwX64"
    else -> error("Unsupported desktop JVM host: $hostOs $hostArch")
}

kotlin {
    jvm {
        compilerOptions.jvmTarget.set(JvmTarget.JVM_11)
    }
    androidLibrary {
        namespace = "moe.tlaster.iroh"
        compileSdk = 35
        minSdk = 26
        androidResources.enable = true
        compilerOptions.jvmTarget.set(JvmTarget.JVM_11)
        optimization.consumerKeepRules.apply {
            publish = true
            file("consumer-rules.pro")
        }
    }

    @Suppress("DEPRECATION")
    listOf(macosArm64(), macosX64(), iosArm64(), iosSimulatorArm64(), iosX64(), linuxX64(), mingwX64())
        .forEach { target ->
            val buildRust = rustTargets.getValue(target.name)
            target.compilerOptions.optIn.add("kotlinx.cinterop.ExperimentalForeignApi")
            target.compilations.getByName("main") {
                val ffi = cinterops.create("iroh") {
                    packageName("iroh_kmp_ffi.cinterop")
                    definitionFile.set(buildRust.flatMap { it.output.file("iroh.def") })
                    header(project.file("bindings/nativeInterop/cinterop/headers/iroh_kmp_ffi/iroh_kmp_ffi.h"))
                }
                tasks.named(ffi.interopProcessingTaskName) {
                    // A Rust implementation-only change leaves the def and header unchanged.
                    inputs.file(buildRust.flatMap { it.output.file("libiroh_kmp_ffi.a") })
                }
                defaultSourceSet.kotlin.srcDir("bindings/nativeMain/kotlin")
            }
        }

    sourceSets {
        commonMain {
            kotlin.srcDir("bindings/commonMain/kotlin")
            dependencies {
                api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
                implementation("org.jetbrains.kotlinx:atomicfu:0.29.0")
            }
        }
        jvmTest.dependencies { implementation(kotlin("test")) }
        jvmMain {
            kotlin.srcDir("bindings/jvmMain/kotlin")
            val fullBundle = providers.gradleProperty("desktopNativeDir").orNull
            if (fullBundle != null) {
                resources.srcDir(file(fullBundle))
            } else {
                resources.srcDir(rustTargets.getValue(desktopHost()).flatMap { it.output.dir("jna") })
            }
            dependencies { implementation("net.java.dev.jna:jna:5.18.1") }
        }
        androidMain {
            kotlin.srcDir("bindings/androidMain/kotlin")
            dependencies {
                implementation("net.java.dev.jna:jna:5.18.1@aar")
                implementation("androidx.annotation:annotation:1.9.1")
            }
        }
    }
}

extensions.configure<KotlinMultiplatformAndroidComponentsExtension> {
    onVariants { variant ->
        variant.sources.assets?.addStaticSourceDirectory("notices")
        variant.sources.jniLibs?.addGeneratedSourceDirectory(androidRust, BuildRust::output)
    }
}

tasks.named<Jar>("jvmJar") {
    from("notices") { into("META-INF") }
}
val noticesJar = tasks.register<Jar>("noticesJar") {
    archiveClassifier.set("notices")
    from("notices") { into("META-INF") }
}
val referenceJar = tasks.register<Jar>("referenceJar") {
    archiveClassifier.set("javadoc")
    from("README.md", "LICENSE")
}
publishing {
    repositories {
        maven {
            name = "Stage"
            url = uri(layout.buildDirectory.dir("maven"))
        }
    }
    publications.withType<MavenPublication>().configureEach {
        artifact(referenceJar)
        artifact(noticesJar)
        pom {
            name.set("iroh-kmp")
            description.set("Kotlin Multiplatform bindings for the iroh peer-to-peer transport")
            url.set("https://github.com/Tlaster/iroh-kmp")
            licenses {
                license {
                    name.set("The Apache License, Version 2.0")
                    url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                }
            }
            developers {
                developer {
                    id.set("Tlaster")
                    name.set("Tlaster")
                    url.set("https://github.com/Tlaster")
                }
            }
            scm {
                url.set("https://github.com/Tlaster/iroh-kmp")
                connection.set("scm:git:https://github.com/Tlaster/iroh-kmp.git")
                developerConnection.set("scm:git:ssh://git@github.com/Tlaster/iroh-kmp.git")
            }
        }
    }
}
