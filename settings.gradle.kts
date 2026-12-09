pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
        google()
    }
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
        google()
        mavenLocal()
    }
}

rootProject.name = "sparrow-sonic"
include(":sonic-core", ":sonic-standalone")

// Develop against the same SDK checkout used by Sparrow Player.
if (file("../sparrow-sdk/settings.gradle.kts").isFile) {
    includeBuild("../sparrow-sdk")
}
