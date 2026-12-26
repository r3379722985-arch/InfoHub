plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.infohub.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.infohub.app"
        minSdk = 26
        targetSdk = 34
        versionCode = 8
        versionName = "2.0.4"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    lint {
        checkReleaseBuilds = true
    }
}

dependencies {
    // Zero third-party dependencies: Kotlin stdlib is added automatically by org.jetbrains.kotlin.android.
}

tasks.register<JavaExec>("runPureUnitTests") {
    group = "verification"
    description = "Runs pure-JVM unit tests without external test frameworks."
    dependsOn("compileDebugUnitTestKotlin")
    mainClass.set("com.infohub.app.PureJvmTestRunnerKt")
    classpath = files(
        layout.buildDirectory.dir("tmp/kotlin-classes/debugUnitTest"),
        layout.buildDirectory.dir("tmp/kotlin-classes/debug"),
        configurations.named("debugUnitTestRuntimeClasspath")
    )
}
