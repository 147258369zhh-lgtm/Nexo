package io.github.mangi.nexo.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface ProviderDao {
    @Transaction
    @Query("SELECT * FROM model_providers ORDER BY sort_order ASC")
    fun providersFlow(): Flow<List<ProviderWithModels>>

    @Transaction
    @Query("SELECT * FROM model_providers ORDER BY sort_order ASC")
    suspend fun providers(): List<ProviderWithModels>

    @Query("DELETE FROM provider_models")
    suspend fun deleteAllModels()

    @Query("DELETE FROM model_providers")
    suspend fun deleteAllProviders()

    @Transaction
    @Query("SELECT * FROM model_providers WHERE id = :id")
    suspend fun providerById(id: String): ProviderWithModels?

    @Transaction
    @Query("SELECT * FROM model_providers WHERE id = :id")
    fun providerByIdSync(id: String): ProviderWithModels?

    @Transaction
    @Query("SELECT * FROM model_providers WHERE id = :id")
    fun providerByIdFlow(id: String): Flow<ProviderWithModels?>

    @Transaction
    @Query(
        """
        SELECT model_providers.*
        FROM model_providers
        INNER JOIN provider_models ON provider_models.provider_id = model_providers.id
        WHERE provider_models.id = :modelId
        LIMIT 1
        """
    )
    suspend fun providerByModelId(modelId: String): ProviderWithModels?

    @Query("SELECT * FROM provider_models WHERE provider_id = :providerId ORDER BY sort_order ASC")
    fun modelsFlow(providerId: String): Flow<List<ProviderModelEntity>>

    @Query("SELECT * FROM provider_models WHERE provider_id = :providerId ORDER BY sort_order ASC")
    suspend fun models(providerId: String): List<ProviderModelEntity>

    @Query("SELECT id FROM provider_models")
    suspend fun allModelRowIds(): List<String>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertProvider(provider: ProviderEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertProviders(providers: List<ProviderEntity>)

    @Update
    suspend fun updateProvider(provider: ProviderEntity): Int

    @Query(
        "UPDATE model_providers SET auth_mode = :authMode, is_enabled = :isEnabled " +
            "WHERE id = :providerId AND auth_mode = 'api_key' AND api_key_ciphertext = '' AND is_enabled = 0"
    )
    suspend fun activateRestoredOAuthProvider(providerId: String, authMode: String, isEnabled: Boolean): Int

    @Query("UPDATE model_providers SET api_key_ciphertext = :ciphertext WHERE id = :providerId AND auth_mode = 'api_key'")
    suspend fun setApiKeyCiphertext(providerId: String, ciphertext: String): Int

    @Query("UPDATE model_providers SET api_key_ciphertext = :replacement WHERE id = :id AND api_key_ciphertext = :previous")
    suspend fun migrateApiKey(id: String, previous: String, replacement: String): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertModels(models: List<ProviderModelEntity>)

    // Model row IDs are global. After deleting the old rows of one provider,
    // a remaining collision belongs to another provider or duplicates an incoming row.
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertModels(models: List<ProviderModelEntity>)

    @Transaction
    suspend fun updateConnection(provider: ProviderEntity, additions: List<ProviderModelEntity>) {
        require(additions.all { it.providerId == provider.id })
        require(updateProvider(provider) == 1) { "Provider 不存在" }
        if (additions.isNotEmpty()) insertModels(additions)
    }

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertModelsIgnoringConflicts(models: List<ProviderModelEntity>)

    @Query(
        """
        UPDATE provider_models
        SET reasoning_capabilities_json = :updatedJson
        WHERE id = :modelId AND provider_id = :providerId AND model_id = :apiModelId
            AND source = 'catalog' AND reasoning_capabilities_json = :previousJson
        """
    )
    suspend fun updateCatalogReasoningCapabilitiesIfUnchanged(
        providerId: String,
        modelId: String,
        apiModelId: String,
        previousJson: String,
        updatedJson: String,
    ): Int

    @Query("DELETE FROM provider_models WHERE provider_id = :providerId")
    suspend fun deleteModelsForProvider(providerId: String)

    @Query("DELETE FROM model_providers WHERE id = :providerId")
    suspend fun deleteProvider(providerId: String)

    @Transaction
    suspend fun replaceProvider(
        provider: ProviderEntity,
        models: List<ProviderModelEntity>,
    ) {
        require(models.all { it.providerId == provider.id })
        upsertProvider(provider)
        deleteModelsForProvider(provider.id)
        if (models.isNotEmpty()) {
            insertModels(models)
        }
    }

    @Transaction
    suspend fun replaceModels(
        providerId: String,
        models: List<ProviderModelEntity>,
    ) {
        require(models.all { it.providerId == providerId })
        deleteModelsForProvider(providerId)
        if (models.isNotEmpty()) {
            insertModels(models)
        }
    }

    @Transaction
    suspend fun appendModelsIfAbsent(
        providerId: String,
        candidates: List<ProviderModelEntity>,
    ) {
        if (candidates.isEmpty()) return
        val stored = models(providerId)
        val knownModelIds = stored.mapTo(mutableSetOf()) { it.modelId.trim().lowercase() }
        var nextSortOrder = (stored.maxOfOrNull { it.sortOrder } ?: -1) + 1
        val missing = candidates.mapNotNull { candidate ->
            if (candidate.modelId.isBlank() || !knownModelIds.add(candidate.modelId.trim().lowercase())) {
                null
            } else {
                candidate.copy(providerId = providerId, sortOrder = nextSortOrder++)
            }
        }
        if (missing.isNotEmpty()) insertModelsIgnoringConflicts(missing)
    }

    @Transaction
    suspend fun insertProvidersWithModels(providers: List<ProviderWithModelsSeed>) {
        if (providers.isEmpty()) return
        require(providers.all { seed -> seed.models.all { it.providerId == seed.provider.id } })
        upsertProviders(providers.map { it.provider })
        providers.forEach { seed ->
            deleteModelsForProvider(seed.provider.id)
            if (seed.models.isNotEmpty()) {
                insertModels(seed.models)
            }
        }
    }

    @Transaction
    suspend fun replaceAll(providers: List<ProviderWithModelsSeed>) {
        deleteAllModels()
        deleteAllProviders()
        insertProvidersWithModels(providers)
    }
}

data class ProviderWithModelsSeed(
    val provider: ProviderEntity,
    val models: List<ProviderModelEntity>,
)
