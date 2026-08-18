pluginManagement {
    repositories {
        gradlePluginPortal()
        google()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories {
        google()
        mavenCentral()
        mavenLocal {
            content {
                includeGroup("io.github.libxposed")
            }
        }
        maven {
            url = uri("https://maven.mozilla.org/maven2")
        }
    }
    versionCatalogs {
        create("libs")
    }
}

rootProject.name = "Firefox Xposed Module"

include(":app")
