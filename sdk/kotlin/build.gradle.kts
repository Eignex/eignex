plugins {
    kotlin("jvm")
    kotlin("plugin.serialization")
    `java-library`
}

group = "com.eignex"

repositories {
    mavenCentral()
    maven("https://central.sonatype.com/repository/maven-snapshots/") {
        mavenContent { snapshotsOnly() }
    }
}

kotlin {
    jvmToolchain(17)
    explicitApi()
}

val ktorVersion = "3.6.0"

// The server reaches skema through Combo's snapshot metadata; pin the same build here so one
// version serves both. The KMP root redirects to the mutable JVM snapshot, so pin that too.
val skemaPin = "0.4.1-ci.50741204791.1-20261221.061428-1"

dependencies {
    api("com.eignex:skema:$skemaPin") { version { strictly(skemaPin) } }
    constraints {
        api("com.eignex:skema-jvm:$skemaPin") { version { strictly(skemaPin) } }
    }
    api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    api("io.ktor:ktor-client-core:$ktorVersion")
    implementation("io.ktor:ktor-client-cio:$ktorVersion")
    implementation("com.eignex:kencode:1.4.0")
    testImplementation(kotlin("test-junit5"))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.14.0")
}

tasks.test {
    useJUnitPlatform()
    // The decoder tests read the golden ticket vectors.
    inputs.file("../schema/ticket-vectors.json").withPathSensitivity(PathSensitivity.RELATIVE)
}
