pluginManagement {
    repositories {
        google()
        // Google's mirror of Maven Central. Central itself often answers build machines with "Too Many Requests".
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories {
        google()
        // Google's mirror of Maven Central. Central itself often answers build machines with "Too Many Requests".
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
    }
}
rootProject.name = "mantelboard"
include(":app")
