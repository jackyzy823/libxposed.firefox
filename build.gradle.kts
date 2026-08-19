tasks.register("Delete", Delete::class) {
  delete(rootProject.layout.buildDirectory)
}

plugins {
  // alias(libs.plugins.spotless) apply false
  alias(libs.plugins.spotless) apply false
  // id("com.diffplug.spotless") version "8.10.0"
  // id("com.diffplug.spotless") version "8.10.0" apply false
}

// https://github.com/gradle/gradle/issues/18237
//  `Extension with name 'libs' does not exist` happens because the type-safe libs accessor is a
// code-generation feature that Gradle injects exclusively into standard build.gradle.kts files.
val libsRef = libs

// include root folder
allprojects {
  // apply(plugin = "com.diffplug.spotless")
  // apply(plugin = libsRef.plugins.spotless.get().pluginId)
  pluginManager.apply(libsRef.plugins.spotless.get().pluginId)

  // extensions.configure<com.diffplug.gradle.spotless.SpotlessExtension>("spotless") {
  configure<com.diffplug.gradle.spotless.SpotlessExtension> {
    kotlin {
      ktfmt()
      // Without target,you requires `plugins {    kotlin("jvm") version "1.9.24" // Or
      // kotlin("android") }`
      // and should be avoid in root project since there's no kt files.
      target("**/*.kt")
      // ktlint() // or your preferred formatter
    }
    kotlinGradle {
      ktfmt()
      target("**/*.gradle.kts")
    }
    // format("misc") {
    //     target("**/*.md", "**/.gitignore")
    //     trimTrailingWhitespace()
    //     indentWithSpaces()
    //     endWithNewline()
    // }
  }
}

// format on build, root folder don't have prebuild
subprojects {
  afterEvaluate {
    tasks.named("preBuild") {
      dependsOn("spotlessApply")
    }
  }
}
