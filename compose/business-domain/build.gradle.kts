import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidMultiplatformLibrary)
    alias(libs.plugins.kotlinSerialization)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.detekt)
}

kotlin {
    jvm { compilerOptions.jvmTarget = JvmTarget.JVM_11 }
    android {
        namespace = "com.finance.tracker.business.domain"
        compileSdk = libs.versions.android.compileSdk.get().toInt()
        minSdk = libs.versions.android.minSdk.get().toInt()
        compilerOptions.jvmTarget = JvmTarget.JVM_11
        withHostTest { }
    }
    iosArm64()
    iosSimulatorArm64()
    js {
        nodejs { testTask { useMocha { timeout = "120s" } } }
        browser()
    }
    @OptIn(ExperimentalWasmDsl::class)
    wasmJs {
        nodejs { testTask { useMocha { timeout = "120s" } } }
        browser()
    }
    sourceSets {
        commonMain.dependencies {
            api(project(":business-contracts"))
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.kmp.zip)
            implementation(libs.xmlutil.core)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.serialization.json)
        }
    }
}

// Shared business modules: every common/platform source set and test is linted without Compose rules.
ktlint {}

detekt {
    buildUponDefaultConfig = true
    parallel = true
    config.setFrom(rootProject.files("config/detekt.yml"))
}

tasks.withType<io.gitlab.arturbosch.detekt.Detekt>().configureEach {
    jvmTarget = "11"
}

tasks.named("check") {
    dependsOn("ktlintCheck", "detektMetadataCommonMain", "detektJvmMain", "detektJvmTest", "detektAndroidHostTest")
}
