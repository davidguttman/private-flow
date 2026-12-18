pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        exclusiveContent {
            forRepository { maven("https://jitpack.io") }
            filter { includeGroup("com.github.holepunchto.bare-kit-kotlin") }
        }
    }
}
rootProject.name = "PrivateFlow"
include(":app")
