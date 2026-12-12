plugins {
    kotlin("jvm")
    kotlin("plugin.serialization")
}

repositories { mavenCentral() }

kotlin { jvmToolchain(25) }

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.12.0")
    testImplementation(kotlin("test-junit5"))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.14.0")
}

val sdkDirectory = rootProject.layout.projectDirectory.dir("sdk")

tasks.test {
    useJUnitPlatform()
    systemProperty("sdk.directory", sdkDirectory.asFile.path)
    // The test compares the committed generated sources with what the committed schema yields.
    inputs.dir(sdkDirectory.dir("schema")).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.dir(sdkDirectory.dir("kotlin/src/main")).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.dir(sdkDirectory.dir("typescript/src/generated")).withPathSensitivity(PathSensitivity.RELATIVE).optional()
    inputs.dir(sdkDirectory.dir("typescript/test/generated")).withPathSensitivity(PathSensitivity.RELATIVE).optional()
    inputs.dir(sdkDirectory.dir("python/src/eignex/generated")).withPathSensitivity(PathSensitivity.RELATIVE).optional()
    inputs.dir(sdkDirectory.dir("python/tests/generated")).withPathSensitivity(PathSensitivity.RELATIVE).optional()
    inputs.dir(sdkDirectory.dir("go")).withPathSensitivity(PathSensitivity.RELATIVE).optional()
}

tasks.register<JavaExec>("generateSdk") {
    group = "sdk"
    description = "Regenerates every SDK's definition types, and their typed examples, from sdk/schema."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("com.eignex.sdk.codegen.MainKt")
    args(sdkDirectory.dir("schema").asFile.path, sdkDirectory.asFile.path)
    mustRunAfter(":updateModelSchema", ":updateDefinitionExamples")
}
