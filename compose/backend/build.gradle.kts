import org.gradle.api.attributes.java.TargetJvmVersion

plugins {
    kotlin("jvm")
    alias(libs.plugins.kotlinSerialization)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.detekt)
    application
}

kotlin { jvmToolchain(21) }

val jooqVersion = "3.21.9"
val codegen by sourceSets.creating
val codegenTest by sourceSets.creating
kotlin.sourceSets.main { kotlin.srcDir("src/generated/kotlin") }

val xlsWorkerRuntime by configurations.creating {
    isCanBeConsumed = false
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
        attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
        attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling.EXTERNAL))
        attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, 21)
    }
    shouldResolveConsistentlyWith(configurations.runtimeClasspath.get())
}

/** Writes the runtime jar-name manifests consumed by the installed XLS worker. */
abstract class GenerateXlsWorkerRuntimeManifest : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val workerRuntime: ConfigurableFileCollection

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val serviceRuntime: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun writeManifests() {
        val resources = outputDirectory.get().asFile
        writeRuntimeManifest(resources, "ft-xls-worker-runtime.txt", workerRuntime.files)
        writeRuntimeManifest(resources, "ft-xls-parent-runtime.txt", serviceRuntime.files)
    }

    private fun writeRuntimeManifest(resources: File, name: String, runtime: Set<File>) {
        val manifest = File(resources, "META-INF/$name")
        manifest.parentFile.mkdirs()
        val jarNames = runtime.map(File::getName)
        check(jarNames.isNotEmpty() && jarNames.all { it.endsWith(".jar") } && jarNames.distinct().size == jarNames.size)
        manifest.writeText(jarNames.sorted().joinToString(separator = "\n", postfix = "\n"))
    }
}

val xlsWorkerResources = tasks.register<GenerateXlsWorkerRuntimeManifest>("generateXlsWorkerRuntimeManifest") {
    workerRuntime.from(xlsWorkerRuntime)
    serviceRuntime.from(configurations.runtimeClasspath)
    outputDirectory.set(layout.buildDirectory.dir("generated/xls-worker"))
}
tasks.processResources { from(xlsWorkerResources) }

dependencies {
    fun xlsWorkerDependency(dependency: Any) {
        implementation(dependency)
        add(xlsWorkerRuntime.name, dependency)
    }
    xlsWorkerDependency(project(":business-contracts"))
    xlsWorkerDependency(project(":business-domain"))
    implementation("io.ktor:ktor-server-core:${libs.versions.ktor.get()}")
    implementation("io.ktor:ktor-server-netty:${libs.versions.ktor.get()}")
    implementation("io.ktor:ktor-server-content-negotiation:${libs.versions.ktor.get()}")
    implementation("io.ktor:ktor-server-compression:${libs.versions.ktor.get()}")
    implementation("io.ktor:ktor-server-status-pages:${libs.versions.ktor.get()}")
    implementation(libs.ktor.serialization.kotlinx.json)
    implementation("io.sentry:sentry:8.65.0")
    val logback = "ch.qos.logback:logback-classic:${libs.versions.logback.get()}"
    runtimeOnly(logback)
    add(xlsWorkerRuntime.name, logback)
    implementation("org.xerial:sqlite-jdbc:${libs.versions.sqliteJdbc.get()}")
    implementation("org.postgresql:postgresql:${libs.versions.postgresJdbc.get()}")
    xlsWorkerDependency("org.bouncycastle:bcprov-jdk18on:1.86")
    xlsWorkerDependency("org.apache.poi:poi-ooxml:5.4.1")
    xlsWorkerDependency("org.apache.pdfbox:pdfbox:3.0.8")
    implementation("org.yaml:snakeyaml:2.7")
    implementation("org.apache.httpcomponents.client5:httpclient5:5.6.4")
    implementation(platform("io.netty:netty-bom:4.2.17.Final"))
    implementation("io.github.ccxt:ccxt:4.5.90")
    implementation("org.jooq:jooq:$jooqVersion")
    implementation("software.amazon.awssdk:s3:2.57.7") {
        exclude(group = "software.amazon.awssdk", module = "apache-client")
        exclude(group = "software.amazon.awssdk", module = "netty-nio-client")
    }
    implementation("software.amazon.awssdk:url-connection-client:2.57.7")
    add(codegen.implementationConfigurationName, "org.jooq:jooq-codegen:$jooqVersion")
    add(codegen.runtimeOnlyConfigurationName, "org.postgresql:postgresql:${libs.versions.postgresJdbc.get()}")
    add(codegenTest.implementationConfigurationName, libs.kotlin.testJunit)
    testImplementation(libs.kotlin.testJunit)
    testImplementation("ch.qos.logback:logback-classic:${libs.versions.logback.get()}")
    testImplementation("io.ktor:ktor-server-test-host:${libs.versions.ktor.get()}")
}

tasks.register<Test>("codegenTest") {
    group = "verification"
    description = "Verify code generation rejects unsafe database URLs without exposing their contents."
    dependsOn(codegen.classesTaskName, codegenTest.classesTaskName)
    testClassesDirs = codegenTest.output.classesDirs
    classpath = codegenTest.runtimeClasspath + codegen.runtimeClasspath
    systemProperty("jooq.codegen.classpath", codegen.runtimeClasspath.asPath)
}
tasks.named("check") { dependsOn("codegenTest") }

tasks.register<JavaExec>("generateJooq") {
    group = "code generation"
    description = "Generate database types from an explicitly prepared PostgreSQL 18 test schema."
    classpath = codegen.runtimeClasspath
    mainClass.set("com.finance.tracker.backend.codegen.GenerateJooq")
    args(providers.gradleProperty("jooqOutput").getOrElse(layout.projectDirectory.dir("src/generated/kotlin").asFile.path))
    inputs.files(file("src/main/resources/schema/postgresql-baseline.sql"),
        file("src/main/resources/schema/cash-import-confirmation.sql"),
        file("src/main/resources/schema/ledger-change-journal.sql"), "src/codegen/java")
    // The external schema is an explicit input and must be verified on every invocation.
    outputs.upToDateWhen { false }
}

application {
    mainClass.set("com.finance.tracker.backend.MainKt")
    applicationDefaultJvmArgs = listOf("-Dft.xls.worker.installed-runtime=true")
}
tasks.register("stagePerformanceReplayClasspath") {
    val testRuntime = sourceSets.test.get().runtimeClasspath
    val output = layout.buildDirectory.file("performance/replay-classpath")
    dependsOn(tasks.named("testClasses"))
    inputs.files(testRuntime)
    outputs.file(output)
    doLast {
        output.get().asFile.writeText(testRuntime.asPath)
    }
}

tasks.test {
    useJUnit { excludeCategories("com.finance.tracker.backend.HistoricalMigrationEvidence") }
}

tasks.register<Test>("migrationEvidenceTest") {
    group = "verification"
    description = "Run historical migration assertions with explicitly prepared external fixtures."
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnit { includeCategories("com.finance.tracker.backend.HistoricalMigrationEvidence") }
}

tasks.withType<Test>().matching { it.name in setOf("test", "migrationEvidenceTest") }.configureEach {
    environment("FT_PDF_TEST_SECRET", "synthetic-env-only")
    systemProperty("ft.pdf.worker.classpath", sourceSets.test.get().runtimeClasspath.asPath)
    maxParallelForks = 1
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
    if (providers.gradleProperty("backendFunctionalOnly").map(String::toBoolean).getOrElse(false)) {
        filter.excludeTestsMatching("*CategoryDeletionPerformanceTest")
        filter.excludeTestsMatching("*CashClassificationPerformanceTest")
    }
    // Live isolated database state is an explicit test input; never reuse a prior database's result.
    outputs.upToDateWhen { false }
    outputs.cacheIf { false }
}

// Static analysis: ktlint covers every source set; detektMain/detektTest use JVM type resolution.
ktlint {
    filter { exclude { it.file.path.contains("/src/generated/") } }
}

detekt {
    buildUponDefaultConfig = true
    parallel = true
    config.setFrom(rootProject.files("config/detekt.yml"))
}

tasks.withType<io.gitlab.arturbosch.detekt.Detekt>().configureEach {
    jvmTarget = "21"
}

tasks.named("check") { dependsOn("ktlintCheck", "detektMain", "detektTest") }
