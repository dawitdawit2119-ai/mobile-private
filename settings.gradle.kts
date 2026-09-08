pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
        maven { url = java.net.URI("file://${rootDir}/repo") }
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.PREFER_SETTINGS)
    repositories {
        google()
        mavenCentral()
        maven { url = java.net.URI("https://maven.hover.to/release") }
        maven { url = java.net.URI("file://${rootDir}/repo") }
    }
}

rootProject.name = "hack"
include(":app")
include(":server")
