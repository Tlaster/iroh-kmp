pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositories {
        exclusiveContent {
            forRepository { maven { url = uri("../build/maven") } }
            filter { includeGroup("moe.tlaster") }
        }
        google()
        mavenCentral()
    }
}
rootProject.name = "iroh-kmp-consumer"
