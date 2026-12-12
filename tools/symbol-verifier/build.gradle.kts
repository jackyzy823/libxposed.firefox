plugins {
  kotlin("jvm") version "2.1.0"
  application
}

group = "io.github.libxposed.firefox"
version = "1.0"

val dexkitJar: String =
    (findProperty("dexkitJar") as String?)
        ?: System.getenv("DEXKIT_JAR")
        ?: rootDir.resolve("../../../DexKit/dexkit/build/libs/dexkit.jar").path

if (!file(dexkitJar).exists()) {
  throw GradleException(
      "DexKit JVM jar not found at $dexkitJar. Run ./verify.sh to bootstrap DexKit automatically, " +
          "or pass -PdexkitJar=/path/to/dexkit.jar."
  )
}

sourceSets.main {
  kotlin {
    // Compile the exact same DexKit query source used by the Android module.
    srcDir("../../app/src/main/java")
    include("io/github/libxposed/firefox/verifier/**")
    include("io/github/libxposed/firefox/FenixDexQueries.kt")
  }
}

dependencies {
  implementation(files(dexkitJar))
  implementation("com.google.flatbuffers:flatbuffers-java:23.5.26")
  implementation("com.google.code.gson:gson:2.11.0")
}

application {
  mainClass.set("io.github.libxposed.firefox.verifier.VerifyMainKt")
}

kotlin {
  jvmToolchain(21)
}

tasks.withType<JavaExec>().configureEach {
  systemProperty("java.library.path", System.getenv("DEXKIT_NATIVE_DIR") ?: "")
}
