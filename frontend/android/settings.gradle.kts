pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // LiteRT-LM publishes its C library only next to its releases.
        exclusiveContent {
            forRepository {
                ivy("https://github.com/google-ai-edge/LiteRT-LM/releases/download") {
                    patternLayout { artifact("v[revision]/[module]-[classifier].[ext]") }
                    metadataSources { artifact() }
                }
            }
            filter { includeModule("com.google.ai.edge.litertlm", "litert_lm_c_api") }
        }
    }
}

rootProject.name = "kylian-android"
include(":app")
