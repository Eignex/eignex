package com.eignex.sdk.codegen

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

class GeneratedSourcesTest {
    private val sdk = File(requireNotNull(System.getProperty("sdk.directory")))

    @Test
    fun `committed sdk sources match the schema`() {
        for ((directory, files) in generate(File(sdk, "schema"))) {
            val committed = generatedFiles(File(sdk, directory)).associate { it.name to it.readText() }
            assertEquals(files.keys, committed.keys, "$directory is stale; run ./gradlew generateSdk")
            for ((name, contents) in files) {
                assertEquals(contents, committed[name], "$directory/$name is stale; run ./gradlew generateSdk")
            }
        }
    }
}
