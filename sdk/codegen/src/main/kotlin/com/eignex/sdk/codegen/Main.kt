package com.eignex.sdk.codegen

import kotlinx.serialization.json.Json
import java.io.File

/**
 * Generated sources for each SDK, by directory relative to `sdk/`, from the schema and definition
 * examples in [schemaDirectory]. A directory may also hold hand-written files: generated ones
 * start with a line naming sdk/codegen.
 */
fun generate(schemaDirectory: File): Map<String, Map<String, String>> {
    val model = SchemaReader.read(Json.parseToJsonElement(File(schemaDirectory, "model-definition.json").readText()))
    val examples = File(schemaDirectory, "definition-examples.json").readText()
    val typescript = TypeScriptEmitter(model)
    val python = PythonEmitter(model)
    return mapOf(
        "kotlin/src/main/kotlin/com/eignex/sdk/model" to KotlinEmitter(model, "com.eignex.sdk.model").emit(),
        "typescript/src/generated" to typescript.emit(),
        "typescript/test/generated" to mapOf("examples.ts" to typescript.examples(examples)),
        "python/src/eignex/generated" to python.emit() + ("__init__.py" to PythonEmitter.HEADER + "\n"),
        "python/tests/generated" to mapOf("examples.py" to python.examples(examples), "__init__.py" to PythonEmitter.HEADER + "\n"),
        "go" to GoEmitter(model, "eignex").emit(),
    )
}

/** Regenerate every SDK's definition types: `<schema directory> <sdk directory>`. */
fun main(args: Array<String>) {
    val (schema, sdk) = args.map(::File)
    for ((directory, files) in generate(schema)) {
        val target = File(sdk, directory)
        target.mkdirs()
        generatedFiles(target).filter { it.name !in files }.forEach { it.delete() }
        for ((name, contents) in files) File(target, name).writeText(contents)
    }
}

/** Files in [directory] that the generator wrote, recognized by their first line. */
fun generatedFiles(directory: File): List<File> = directory.listFiles().orEmpty()
    .filter { it.isFile && it.useLines { lines -> lines.firstOrNull()?.contains("by sdk/codegen") == true } }
