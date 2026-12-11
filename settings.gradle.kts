rootProject.name = "eignex"

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

// Opt in when changing Combo and the server together; normal builds use the published snapshot.
if (providers.gradleProperty("dependencies.local").isPresent || providers.gradleProperty("combo.local").isPresent) {
    includeBuild(providers.gradleProperty("combo.local").orNull?.ifBlank { "../combo" } ?: "../combo") {
        dependencySubstitution {
            for (module in listOf("combo", "combo-jvm")) {
                substitute(module("com.eignex:$module")).using(project(":combo"))
            }
        }
    }
}

// The SDKs are outside the Docker build context, which builds only the server.
for (sdk in listOf("codegen", "kotlin")) {
    if (file("sdk/$sdk").isDirectory) include(":sdk:$sdk")
}
