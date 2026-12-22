plugins {
    kotlin("jvm") version "2.4.21"
    kotlin("plugin.serialization") version "2.4.21"
    application
}

repositories {
    mavenCentral()
    maven("https://central.sonatype.com/repository/maven-snapshots/") {
        mavenContent { snapshotsOnly() }
    }
}

kotlin { jvmToolchain(25) }

val ktorVersion = "3.6.0"

// Combo's snapshot metadata pins its numerical dependencies. Its timestamped KMP root
// redirects to the mutable JVM snapshot, so pin that platform module to the same build.
val comboPin = "0.0.1-ci.51027849349.1-20261222.100759-1"

dependencies {
    implementation("com.eignex:combo:$comboPin")
    implementation("com.eignex:kencode:1.4.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    constraints {
        implementation("com.eignex:combo-jvm:$comboPin") { version { strictly(comboPin) } }
    }
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    implementation("io.ktor:ktor-server-cio:$ktorVersion")
    implementation("io.ktor:ktor-server-content-negotiation:$ktorVersion")
    implementation("io.ktor:ktor-server-body-limit:$ktorVersion")
    implementation("io.ktor:ktor-server-status-pages:$ktorVersion")
    implementation("io.ktor:ktor-serialization-kotlinx-json:$ktorVersion")
    implementation("org.slf4j:slf4j-simple:2.0.17")
    testImplementation(kotlin("test-junit5"))
    testImplementation("io.ktor:ktor-server-test-host:$ktorVersion")
    testImplementation("com.networknt:json-schema-validator:1.5.9")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.14.0")
    // SDK conformance tests run against this server in-process; the Docker build has no sdk/.
    findProject(":sdk:kotlin")?.let { testImplementation(it) }
}

val numericalJvmArgs = listOf("--enable-native-access=ALL-UNNAMED", "--add-modules=jdk.incubator.vector")

application {
    applicationName = "eignex-server"
    mainClass.set("com.eignex.server.ApplicationKt")
    applicationDefaultJvmArgs = numericalJvmArgs
}

configurations.configureEach {
    resolutionStrategy.cacheChangingModulesFor(0, "seconds")
}

tasks.test {
    useJUnitPlatform()
    jvmArgs(numericalJvmArgs)
    // Tests read the API reference's examples and the committed SDK schema and ticket vectors.
    inputs.dir("docs").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.dir("sdk/schema").withPathSensitivity(PathSensitivity.RELATIVE)
}

val modelSchema = layout.projectDirectory.file("sdk/schema/model-definition.json")

// Rewrites sdk/schema/definition-examples.json from the definitions the conformance test accepts.
val updateDefinitionExamples = tasks.register<Test>("updateDefinitionExamples") {
    group = "sdk"
    description = "Regenerates the definition examples that the SDKs' types are checked against."
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform()
    jvmArgs(numericalJvmArgs)
    filter { includeTestsMatching("*SdkConformanceTest.committed definition examples*") }
    systemProperty("eignex.updateExamples", "true")
    outputs.upToDateWhen { false }
}

tasks.register<JavaExec>("updateModelSchema") {
    finalizedBy(updateDefinitionExamples)
    group = "sdk"
    description = "Regenerates the model definition JSON Schema and golden ticket vectors that the SDKs build on."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("com.eignex.server.model.ModelSchemaKt")
    args(modelSchema.asFile.path, layout.projectDirectory.file("sdk/schema/ticket-vectors.json").asFile.path)
}
