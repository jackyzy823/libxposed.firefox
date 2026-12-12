// import org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask
// import org.jetbrains.kotlin.gradle.dsl.KotlinVersion
plugins {
  alias(libs.plugins.agp.app)
}

android {
  namespace = "io.github.libxposed.firefox"
  compileSdk = 37
  buildToolsVersion = "37.0.0"

  defaultConfig {
    applicationId = "io.github.libxposed.firefox"
    minSdk = 26
    targetSdk = 37
    versionCode = 1
    versionName = "1.0"
  }

  signingConfigs {
    getByName("debug") {
      storeFile = file("Test.keystore")
      keyAlias = "android"
      storePassword = "123456"
      keyPassword = "123456"
    }
  }

  buildTypes {
    // all {
    //     isMinifyEnabled = true
    //     proguardFiles(
    //         getDefaultProguardFile("proguard-android-optimize.txt"),
    //         "proguard-rules.pro",
    //     )
    // }
    release {
      // set to false to by pass
      // ERROR: Missing classes detected while running R8. Please add the missing classes or apply
      // additional keep rules that are generated in
      // /code/app/build/outputs/mapping/release/missing_rules.txt.
      // ERROR: R8: Missing class mozilla.components.concept.base.crash.CrashReporting (referenced
      // from: mozilla.components.concept.base.crash.CrashReporting
      // mozilla.components.browser.session.storage.SessionStorage.crashReporting and 2 other
      // contexts)
      // Missing class mozilla.components.concept.engine.Engine (referenced from:
      // mozilla.components.concept.engine.Engine
      // mozilla.components.browser.session.storage.SessionStorage.engine and 2 other contexts)
      // Missing class mozilla.components.support.base.log.logger.Logger (referenced from:
      // mozilla.components.support.base.log.logger.Logger
      // mozilla.components.browser.session.storage.SessionStorage.logger)
      isMinifyEnabled = false
      // isShrinkResources = true
      // proguardFiles("proguard-rules.pro")
      signingConfig = signingConfigs["debug"]
    }
  }

  buildFeatures {
    viewBinding = true
  }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
  }

  packaging {
    resources {
      merges += "META-INF/xposed/*"
      excludes += "**"
    }
  }

  lint {
    abortOnError = true
    checkReleaseBuilds = false
  }
}

dependencies {
  compileOnly(libs.libxposed.api)
  // implementation(libs.mozilla.components.browser.session.storage)
  // implementation(libs.mozilla.components.browser.state)
  compileOnly(libs.mozilla.components.browser.session.storage)
  compileOnly(libs.mozilla.components.browser.state)
  compileOnly(libs.mozilla.components.concept.storage)
  compileOnly(libs.mozilla.components.concept.engine)
  // implementation(libs.libxposed.service)
  implementation(kotlin("reflect"))
  implementation(libs.dexkit)
}

// tasks
//     .withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask<*>>()
//     .configureEach {
//         compilerOptions
//             .languageVersion
//             .set(
//                 org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_2_1
//             )
//     }
