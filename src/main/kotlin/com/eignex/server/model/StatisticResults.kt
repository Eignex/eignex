@file:OptIn(kotlinx.serialization.InternalSerializationApi::class)

package com.eignex.server.model

import com.eignex.kumulant.core.Result
import com.eignex.kumulant.core.ResultList
import com.eignex.kumulant.stat.regression.GaussianNaiveBayesResult
import com.eignex.kumulant.stat.regression.SoftmaxRegressionResult
import com.eignex.kumulant.stat.regression.glm.*
import com.eignex.skema.SchemaJson
import com.eignex.util.linalg.DenseMatrix
import com.eignex.util.linalg.Vector
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.PolymorphicSerializer
import kotlinx.serialization.json.*
import kotlinx.serialization.modules.SerializersModule
import kotlinx.serialization.serializer

private val resultJson = Json(SchemaJson) {
    allowSpecialFloatingPointValues = true
    serializersModule = SerializersModule {
        include(SchemaJson.serializersModule)
        polymorphicDefaultSerializer(Result::class, ::resultSerializer)
    }
}

@Suppress("UNCHECKED_CAST")
private fun resultSerializer(result: Result): SerializationStrategy<Result> = when (result) {
    is ResultList<*> -> ResultList.serializer(PolymorphicSerializer(Result::class))
    is LinearRegressionResult, is SoftmaxRegressionResult, is GaussianNaiveBayesResult ->
        RegressionSerializer(result::class.qualifiedName!!)
    else -> result::class.serializer()
} as SerializationStrategy<Result>

// Regression results hold numeric views without serializers. Keep the public snapshot
// independent of their backing buffers and of Kumulant's resumable training state.
private class RegressionSerializer(name: String) : SerializationStrategy<Result> {
    override val descriptor = buildClassSerialDescriptor(name)

    override fun serialize(encoder: Encoder, value: Result) {
        val snapshot = buildJsonObject {
            when (value) {
                is LinearRegressionResult -> {
                    put("weights", value.weights.snapshot())
                    put("bias", value.bias)
                    when (value) {
                        is PrecisionRegressionResult -> {
                            put("biasPrecision", value.biasPrecision)
                            put("precisionL", value.precisionL.snapshot())
                        }
                        is DiagonalRegressionResult -> {
                            put("biasPrecision", value.biasPrecision)
                            put("precision", value.precision.snapshot())
                        }
                        is StochasticRegressionResult -> Unit
                    }
                    put("totalWeights", value.totalWeights)
                    put("step", value.step)
                    if (value.link != Link.Identity) put("link", resultJson.encodeToJsonElement(Link.serializer(), value.link))
                    if (value.sse != 0.0) put("sse", value.sse)
                }
                is SoftmaxRegressionResult -> {
                    put("featureSize", value.featureSize)
                    put("numClasses", value.numClasses)
                    put("weights", value.weights.snapshot())
                    put("biases", value.biases.snapshot())
                    put("totalWeights", value.totalWeights)
                    put("step", value.step)
                    put("crossEntropy", value.crossEntropy)
                }
                is GaussianNaiveBayesResult -> {
                    put("featureSize", value.featureSize)
                    put("numClasses", value.numClasses)
                    put("means", value.means.snapshot())
                    put("variances", value.variances.snapshot())
                    put("classWeights", value.classWeights.snapshot())
                    put("totalWeights", value.totalWeights)
                    put("varianceFloor", value.varianceFloor)
                }
                else -> error("unsupported regression result")
            }
        }
        (encoder as JsonEncoder).encodeJsonElement(snapshot)
    }
}

private fun Vector.snapshot() = buildJsonObject {
    putJsonArray("values") {
        for (i in 0 until this@snapshot.size) add(this@snapshot[i])
    }
}

private fun DenseMatrix.snapshot() = buildJsonObject {
    put("rows", rows)
    put("cols", cols)
    putJsonArray("values") {
        for (col in 0 until cols) for (row in 0 until rows) add(this@snapshot[row, col])
    }
}

/** Encode a native Kumulant result, preserving its structure and representing nonfinite values as null. */
fun encodeStatisticResult(result: Result): JsonElement =
    resultJson.encodeToJsonElement(resultSerializer(result), result).finiteNumbers()

// Undefined statistical values remain distinguishable without emitting non-standard JSON numbers.
private fun JsonElement.finiteNumbers(): JsonElement = when (this) {
    is JsonObject -> JsonObject(mapValues { (_, value) -> value.finiteNumbers() })
    is JsonArray -> JsonArray(map { it.finiteNumbers() })
    is JsonPrimitive -> if (!isString && doubleOrNull?.isFinite() == false) JsonNull else this
}
