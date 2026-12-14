import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import com.codingfeline.buildkonfig.compiler.FieldSpec.Type.BOOLEAN
import com.codingfeline.buildkonfig.compiler.FieldSpec.Type.STRING

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidMultiplatformLibrary)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
    alias(libs.plugins.kotlinSerialization)
    alias(libs.plugins.buildKonfig)
}

val composeDemoModeEnabled = providers.environmentVariable("FT_COMPOSE_DEMO_MODE")
    .map { it.equals("true", ignoreCase = true) }
    .getOrElse(false)
val composeApiOrigin = providers.environmentVariable("FT_API_ORIGIN").getOrElse("")
val runLedgerKeychainTests = providers.gradleProperty("ledgerKeychainTests")
    .map { it.toBooleanStrict() }
    .getOrElse(false)

buildkonfig {
    packageName = "com.finance.tracker.shared"
    objectName = "ComposeBuildConfig"

    defaultConfigs {
        buildConfigField(BOOLEAN, "COMPOSE_DEMO_MODE", composeDemoModeEnabled.toString())
        buildConfigField(STRING, "FT_API_ORIGIN", composeApiOrigin)
    }
}

kotlin {
    listOf(
        iosArm64(),
        iosSimulatorArm64()
    ).forEach { iosTarget ->
        iosTarget.compilations.getByName("main").cinterops.create("ledgerCipher") {
            definitionFile.set(file("src/nativeInterop/cinterop/ledgerCipher.def"))
            includeDirs("src/nativeInterop/cinterop")
        }
        iosTarget.binaries.framework {
            baseName = "Shared"
            isStatic = true
        }
    }

    swiftPMDependencies {
        swiftPackage(
            url = url("https://github.com/sqlcipher/SQLCipher.swift.git"),
            version = exact(libs.versions.sqlcipher.get()),
            products = listOf(product("SQLCipher")),
        )
    }

    iosSimulatorArm64 {
        val entitlements = file("src/iosTest/KeychainTestEntitlements.plist")
        binaries.getTest(org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType.DEBUG).apply {
            linkerOpts("-sectcreate", "__TEXT", "__entitlements", entitlements.absolutePath)
            linkTaskProvider.configure {
                inputs.file(entitlements).withPathSensitivity(PathSensitivity.RELATIVE)
            }
        }
    }

    js {
        browser()
        binaries.executable()
    }

    @OptIn(ExperimentalWasmDsl::class)
    wasmJs {
        browser()
        binaries.executable()
    }

    android {
       namespace = "com.finance.tracker.shared"
       compileSdk = libs.versions.android.compileSdk.get().toInt()
       minSdk = libs.versions.android.minSdk.get().toInt()

       compilerOptions {
           jvmTarget = JvmTarget.JVM_17
       }
       androidResources {
           enable = true
       }
       withHostTest {
           isIncludeAndroidResources = true
       }
       withDeviceTestBuilder {
           sourceSetTreeName = "test"
       }.configure {
           instrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
       }
    }

    applyDefaultHierarchyTemplate()

    sourceSets {
        val nativeScriptSources = layout.projectDirectory.dir("src/mobileMain/kotlin")
        androidMain { kotlin.srcDir(nativeScriptSources) }
        iosMain { kotlin.srcDir(nativeScriptSources) }
        androidMain.dependencies {
            implementation("io.github.dokar3:quickjs-kt:1.0.19")
            implementation(libs.sqldelight.android.driver)
            implementation(libs.sqlcipher.android)
            implementation(libs.androidx.sqlite)
            implementation(libs.androidx.activity.compose)
            implementation(libs.compose.uiToolingPreview)
            implementation(libs.compose.uiTooling)
        }
        commonMain.dependencies {
            api(project(":business-contracts"))
            implementation(project(":client-operations"))
            implementation("ai.koog:agents-core:1.3.0") {
                exclude(group = "ai.koog", module = "serialization-jackson")
            }
            implementation("ai.koog:agents-features-snapshot:1.3.0") {
                exclude(group = "ai.koog", module = "serialization-jackson")
            }
            implementation("dev.ynagai.a2ui:a2ui-material3:0.3.0")
            implementation(libs.assistant.markdown.material3)
            implementation(libs.assistant.markdown.coil3)
            implementation(libs.assistant.markdown.code)
            implementation(libs.coil.network.ktor3)
            implementation(libs.coil.svg)
            implementation(project(":business-domain"))
            implementation(libs.compose.runtime)
            implementation(libs.compose.foundation)
            implementation(libs.compose.material3)
            implementation(libs.compose.ui)
            implementation(libs.compose.components.resources)
            implementation(libs.compose.uiToolingPreview)
            implementation(libs.androidx.lifecycle.viewmodelCompose)
            implementation(libs.androidx.lifecycle.runtimeCompose)
            implementation(libs.androidx.paging.compose)
            implementation(libs.ktor.client.core)
            implementation(libs.ktor.client.content.negotiation)
            implementation(libs.ktor.serialization.kotlinx.json)
            implementation(libs.ktor.client.engine.defaults)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.filekit.dialogs.compose)
            implementation(libs.kotlinx.io.core)
            implementation(libs.sqldelight.runtime)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.ktor.client.mock)
            implementation(libs.kotlinx.coroutines.test)
        }
        val webMain by getting {
            dependencies { implementation(libs.sqldelight.web.worker.driver) }
        }
        val androidHostTest by getting {
            dependencies { implementation(libs.sqldelight.sqlite.driver) }
        }
        val androidDeviceTest by getting {
            dependencies {
                implementation(libs.composeUiTestJunit4)
                implementation(libs.composeUiTestManifest)
                implementation(libs.androidx.testExt.junit)
            }
        }
        iosMain.dependencies {
            implementation("io.github.dokar3:quickjs-kt:1.0.19")
            implementation(libs.kotlinx.datetime)
            implementation(libs.sqldelight.native.driver)
        }
        wasmJsMain.dependencies {
            implementation(npm("@js-temporal/polyfill", libs.versions.temporalPolyfill.get()))
        }
        jsMain.dependencies {
            implementation(npm("@js-temporal/polyfill", libs.versions.temporalPolyfill.get()))
            implementation(libs.wrappers.browser)
        }
    }
}

dependencies {
    androidRuntimeClasspath(libs.compose.uiTooling)
}

tasks.withType<org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeSimulatorTest>().configureEach {
    if (name == "iosSimulatorArm64Test") {
        inputs.property("ledgerKeychainTests", runLedgerKeychainTests)
        if (runLedgerKeychainTests) {
            standalone.set(false)
            filter.includeTestsMatching("*AppleLedgerKeyVaultTest*")
            filter.includeTestsMatching("*AppleLedgerFactCacheTest*")
            filter.includeTestsMatching("*AppleLedgerCacheErasureTest*")
            description = "Runs real Keychain integration tests on an explicitly booted iOS simulator."
        } else {
            filter.excludeTestsMatching("*AppleLedgerKeyVaultTest*")
            filter.excludeTestsMatching("*AppleLedgerFactCacheTest*")
            filter.excludeTestsMatching("*AppleLedgerCacheErasureTest*")
        }
    }
}

tasks.matching { it.name.endsWith("BrowserTest") }.configureEach {
    inputs.files(fileTree(project(":webApp").layout.projectDirectory.dir("src/webMain/resources")) {
        include("ledger-storage/**", "ledger-key-vault.mjs")
    }).withPathSensitivity(PathSensitivity.RELATIVE)
}

val cashImportWorkerBundle = project(":webApp").layout.buildDirectory.dir("generated/cashImportWorker/cash-import-worker")
tasks.named<org.jetbrains.kotlin.gradle.targets.js.testing.KotlinJsTest>("wasmJsBrowserTest") {
    // Browser integration tests exercise the same versioned compute Worker bundle that Web ships.
    dependsOn(":webApp:stageCashImportWorker")
    inputs.dir(cashImportWorkerBundle).withPathSensitivity(PathSensitivity.RELATIVE)
    environment("FT_CASH_IMPORT_WORKER_ROOT", cashImportWorkerBundle.get().asFile.absolutePath)
    testLogging.exceptionFormat = TestExceptionFormat.FULL
}

// Package dependency notices on all application targets, including JS/Wasm bundles.
val prepareCommonComposeResources by tasks.registering(Sync::class) {
    from(layout.projectDirectory.dir("src/commonMain/composeResources"))
    from(project(":business-domain").layout.projectDirectory.dir("src/commonMain/resources/META-INF")) {
        include("workbook-third-party-notices.txt")
        into("files/third-party")
    }
    into(layout.buildDirectory.dir("generated/commonComposeResources"))
}

compose.resources {
    customDirectory(
        sourceSetName = "commonMain",
        directoryProvider = prepareCommonComposeResources.map { layout.projectDirectory.dir(it.destinationDir.absolutePath) },
    )
    packageOfResClass = "com.finance.tracker.resources"
    customDirectory(
        sourceSetName = "wasmJsMain",
        directoryProvider = provider { layout.projectDirectory.dir("src/wasmJsMain/composeResources") },
    )
}

// Actual Ktor response fixtures belong to the explicit database run.
tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    val snapshotFixture = project(":shared").file("src/jvmTest/resources/ledger-snapshot-parity.json")
    inputs.file(snapshotFixture).withPathSensitivity(org.gradle.api.tasks.PathSensitivity.RELATIVE)
    systemProperty("ft.ledgerSnapshotFixture", snapshotFixture.absolutePath)
    outputs.upToDateWhen { System.getenv("FT_KOTLIN_CLIENT_CONTRACT_DIR") == null }
    outputs.cacheIf { System.getenv("FT_KOTLIN_CLIENT_CONTRACT_DIR") == null }
}
