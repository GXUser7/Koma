pluginManagement {
    repositories {
        google { content { includeGroupByRegex("com[.]android.*|androidx.*|com[.]google.*") } }
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google { content { includeGroupByRegex("androidx.*|com[.]android.*|com[.]google.*") } }
        mavenCentral()
        maven("https://jitpack.io") { content { includeGroup("com.github.Kotatsu-Redo") } }
    }
}
rootProject.name = "Koma"
include(":app")
