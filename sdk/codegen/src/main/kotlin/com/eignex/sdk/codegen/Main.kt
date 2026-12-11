package com.eignex.sdk.codegen

import kotlinx.serialization.json.Json
import java.io.File

/** Generated sources for each SDK, by directory relative to `sdk/`. */
fun generate(schema: File): Map<String, Map<String, String>> {
    val model = SchemaReader.read(Json.parseToJsonElement(schema.readText()))
    return mapOf(
        "kotlin/src/main/kotlin/com/eignex/sdk/model" to KotlinEmitter(model, "com.eignex.sdk.model").emit(),
    )
}

/** Regenerate every SDK's definition types: `<schema> <sdk directory>`. */
fun main(args: Array<String>) {
    val (schema, sdk) = args.map(::File)
    for ((directory, files) in generate(schema)) {
        val target = File(sdk, directory)
        target.mkdirs()
        target.listFiles().orEmpty().filter { it.isFile && it.name !in files }.forEach { it.delete() }
        for ((name, contents) in files) File(target, name).writeText(contents)
    }
}
