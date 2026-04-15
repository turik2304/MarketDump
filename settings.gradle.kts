pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories {
        mavenCentral()
    }
}

rootProject.name = "MarketDump"

include(":core")
include(":santiment")
include(":bybit")
include(":storage")
include(":strategy")
include(":ai-common")
include(":ai-anthropic")
include(":ai-openai")
include(":ai-google")
include(":app")
