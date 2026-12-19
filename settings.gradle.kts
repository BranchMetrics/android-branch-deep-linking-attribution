include(":Branch-SDK")
include(":Branch-SDK-TestBed")
include(":Branch-SDK-WireTests")
include(":Branch-SDK-TestPlayStore")

pluginManagement {
    repositories {
        mavenLocal()
        gradlePluginPortal()
        google()
        mavenCentral()
    }
}
include(":Branch-SDK-Testbed-Kotlin")
