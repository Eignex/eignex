package com.eignex.server

import com.eignex.combo.model.ModelDefinition

internal data class StoredModel(val id: String, val definition: ModelDefinition)

/** Durable record of the models a server holds; live learner state stays in memory. */
internal interface ModelStorage : AutoCloseable {
    /** Models in creation order. */
    fun load(): List<StoredModel>
    fun insert(model: StoredModel)
    fun delete(id: String)
    override fun close() = Unit
}

internal class InMemoryModelStorage : ModelStorage {
    private val models = linkedMapOf<String, StoredModel>()

    override fun load(): List<StoredModel> = synchronized(models) { models.values.toList() }

    override fun insert(model: StoredModel) {
        synchronized(models) { models[model.id] = model }
    }

    override fun delete(id: String) {
        synchronized(models) { models.remove(id) }
    }
}
