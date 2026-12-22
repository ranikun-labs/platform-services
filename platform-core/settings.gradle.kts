pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
}

rootProject.name = "platform-core"
include(":app", ":identity", ":shared-ai", ":shared-audit", ":dev-ai-grant-cli", ":foundation-dynamo", ":foundation-outbox")
