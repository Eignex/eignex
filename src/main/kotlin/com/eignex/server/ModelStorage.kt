package com.eignex.server

import com.eignex.server.model.ModelDefinition
import com.eignex.server.model.ModelState
import java.util.UUID

internal data class StoredModel(val id: UUID, val definition: ModelDefinition, val state: ModelState? = null)

/** Durable record of the models a server holds and their latest checkpointed state. */
internal interface ModelStorage : AutoCloseable {
    /** Models in creation order, each with its latest saved state. */
    fun load(): List<StoredModel>
    fun insert(model: StoredModel)

    /** Replace the saved state of an existing model; a model deleted meanwhile stays deleted. */
    fun saveState(id: UUID, state: ModelState)
    fun delete(id: UUID)
    override fun close() = Unit
}

internal class InMemoryModelStorage : ModelStorage {
    private val models = linkedMapOf<UUID, StoredModel>()

    override fun load(): List<StoredModel> = synchronized(models) { models.values.toList() }

    override fun insert(model: StoredModel) {
        synchronized(models) { models[model.id] = model }
    }

    override fun saveState(id: UUID, state: ModelState) {
        synchronized(models) { models.computeIfPresent(id) { _, model -> model.copy(state = state) } }
    }

    override fun delete(id: UUID) {
        synchronized(models) { models.remove(id) }
    }
}
