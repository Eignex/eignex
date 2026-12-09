package com.eignex.server.model

import com.eignex.kumulant.core.StatState
import kotlinx.serialization.Serializable

/**
 * Learned state of one model's statistics and bandits, as Kumulant exports it. Decode it with
 * Kumulant's `statStateModule`, which registers every [StatState] for any serialization format.
 */
@Serializable
data class ModelState(
    /** The model's standalone statistic or bandit, absent when it has none or learns an outcome. */
    val stat: ResourceState? = null,
    /** Named statistics, keyed as in [ModelDefinition.statistics]. */
    val statistics: Map<String, ResourceState> = emptyMap(),
)

/** One statistic's or bandit's Kumulant state plus the server's count of positive-weight observations. */
@Serializable
data class ResourceState(val state: StatState, val observations: Long = 0)
