import java.io.StringReader
import java.util.Properties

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
        maven("https://jitpack.io")
    }
}

rootProject.name = "BoomingMusic"
include(":app")

val localPropertiesText = providers.fileContents(layout.rootDirectory.file("local.properties")).asText.orNull
val localProperties = Properties().apply {
    if (localPropertiesText != null) {
        load(StringReader(localPropertiesText))
    }
}
val localSeparationBuildDir = listOfNotNull(
    file("third_party/media3-causal-separation"),
    providers.gradleProperty("separation.localBuildDir").orNull?.let(::file),
    localProperties.getProperty("separation.localBuildDir")?.let(::file),
).firstOrNull { dir -> dir.resolve("settings.gradle.kts").isFile }

if (localSeparationBuildDir != null) {
    // AGP inside an included build does not inherit sdk.dir from the host's local.properties.
    // Mirror sdk.dir when ANDROID_HOME/ANDROID_SDK_ROOT are unset so fresh --recursive clones build in Android Studio.
    val hasSdkEnv = !providers.environmentVariable("ANDROID_HOME").orNull.isNullOrBlank() ||
        !providers.environmentVariable("ANDROID_SDK_ROOT").orNull.isNullOrBlank()
    val includedLocalProps = localSeparationBuildDir.resolve("local.properties")
    if (!hasSdkEnv && !includedLocalProps.isFile && localPropertiesText != null) {
        val sdkDirLine = localPropertiesText.lineSequence()
            .firstOrNull { it.trimStart().startsWith("sdk.dir=") }
        if (sdkDirLine != null) {
            includedLocalProps.writeText("$sdkDirLine\n")
        }
    }

    includeBuild(localSeparationBuildDir) {
        dependencySubstitution {
            substitute(module("io.github.wluhwluh:separation-core"))
                .using(project(":separation-core"))
            substitute(module("io.github.wluhwluh:separation-media3"))
                .using(project(":separation-media3"))
        }
    }
}
