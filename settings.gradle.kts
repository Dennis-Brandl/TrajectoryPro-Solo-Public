pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "mission-solo"
include(":app", ":engine", ":script-graal", ":data", ":script-android", ":formkit-core", ":formkit", ":library", ":scheduling")
