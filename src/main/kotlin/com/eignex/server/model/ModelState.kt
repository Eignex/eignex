package com.eignex.server.model

import com.eignex.combo.bandit.glm.StreamingLinearOptimizerState
import com.eignex.combo.bo.BayesianOptimizerState
import com.eignex.kumulant.core.StatState
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Learned state of one model's statistics, bandits and optimizer, as Kumulant and Combo export it.
 * Decode it with Kumulant's `statStateModule`, which registers every [StatState] for any
 * serialization format.
 */
@Serializable
data class ModelState(
    /** The model's standalone statistic or bandit, absent when it has none or learns an outcome. */
    val stat: ResourceState? = null,
    /** Named statistics, keyed as in [ModelDefinition.statistics]. */
    val statistics: Map<String, ResourceState> = emptyMap(),
    /** The optimizer of a model that learns an outcome, including its outcome statistic. */
    val optimizer: OptimizerState? = null,
)

/** One statistic's or bandit's Kumulant state plus the server's count of positive-weight observations. */
@Serializable
data class ResourceState(val state: StatState, val observations: Long = 0)

/** Combo state of a learned model's optimizer, by the kind of learning its definition selects. */
@Serializable
sealed interface OptimizerState {
    /** The default forest optimizer: its observation history, pending trials and outcome statistic. */
    @Serializable
    @SerialName("forest")
    data class Forest(val state: BayesianOptimizerState) : OptimizerState

    /** Linear learning: its regression posterior and outcome statistic, with no history or proposals. */
    @Serializable
    @SerialName("linear")
    data class Linear(val state: StreamingLinearOptimizerState) : OptimizerState
}
