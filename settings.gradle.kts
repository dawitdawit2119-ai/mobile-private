pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
        maven { url = java.net.URI("file:///home/leul/AndroidStudioProjects/hack/repo") }
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.PREFER_SETTINGS)
    repositories {
        google()
        mavenCentral()
        maven { url = java.net.URI("file:///home/leul/AndroidStudioProjects/hack/repo") }
    }
}

rootProject.name = "hack"
include(":app")
include(":server")
