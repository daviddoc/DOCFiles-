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
rootProject.name = "DOCFilesPlus"
include(":app")
// Un editor de mentira que ocupa el lugar de Word en las pruebas. No forma parte del APK.
if (System.getenv("ABI") != null) {
    include(":oficina")
    project(":oficina").projectDir = file("tests/emulador/oficina")
}
