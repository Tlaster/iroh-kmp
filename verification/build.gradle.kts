plugins {
    kotlin("multiplatform") version "2.3.20"
    id("com.android.kotlin.multiplatform.library") version "8.13.1"
}

val testedVersion = providers.gradleProperty("releaseVersion").get()
kotlin {
    jvm()
    linuxX64()
    mingwX64()
    macosArm64()
    @Suppress("DEPRECATION") macosX64()
    iosArm64()
    iosSimulatorArm64()
    @Suppress("DEPRECATION") iosX64()
    androidLibrary {
        namespace = "moe.tlaster.iroh.verification"
        compileSdk = 35
        minSdk = 26
        withDeviceTest {
            instrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        }
    }
    sourceSets {
        listOf("jvmTest", "linuxX64Test", "mingwX64Test", "macosArm64Test",
            "macosX64Test", "iosArm64Test", "iosSimulatorArm64Test", "iosX64Test")
            .forEach { getByName(it).kotlin.srcDir("src/hostTest/kotlin") }
        commonMain.dependencies { implementation("moe.tlaster:iroh-kmp:$testedVersion") }
        commonTest.dependencies { implementation(kotlin("test")) }
        getByName("androidDeviceTest").dependencies {
            implementation("androidx.test:runner:1.6.2")
            implementation("androidx.test.ext:junit:1.2.1")
        }
    }
}
