package io.github.mangi.nexo.data.db

import android.database.Cursor
import android.database.MatrixCursor
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChunkedTextStorageTest {
    @Test
    fun storesChunksWithoutSplittingSurrogatePairsAndStreamsExactUtf8() = runBlocking {
        val dao = InMemoryChunkedTextDao()
        val text = "前".repeat(CHUNK_CHARS - 1) + "😀" + "后".repeat(CHUNK_CHARS * 2)

        val reference = dao.storeText(TABLE, OWNER, FIELD, text)

        assertTrue(reference.startsWith(ChunkedTextDao.REFERENCE_PREFIX))
        val chunks = dao.rows(TABLE, OWNER, FIELD)
        assertTrue(chunks.size > 1)
        assertTrue(chunks.all { it.content.length <= CHUNK_CHARS && it.content.lastOrNull()?.isHighSurrogate() != true })
        assertEquals(text, dao.restoreText(TABLE, OWNER, FIELD, reference))
        assertEquals(
            text,
            dao.openTextStream(TABLE, OWNER, FIELD, reference).bufferedReader(Charsets.UTF_8).use { it.readText() },
        )
        Unit
    }

    @Test
    fun missingChunksFailAndShortTextRemainsInline() = runBlocking {
        val dao = InMemoryChunkedTextDao()
        val inline = "short text"
        assertEquals(inline, dao.storeText(TABLE, OWNER, FIELD, inline))
        assertTrue(dao.rows(TABLE, OWNER, FIELD).isEmpty())

        val reference = dao.storeText(TABLE, OWNER, FIELD, "x".repeat(CHUNK_CHARS * 2))
        dao.removeChunk(TABLE, OWNER, FIELD, 1)

        assertFalse(runCatching { dao.restoreText(TABLE, OWNER, FIELD, reference) }.isSuccess)
        assertThrows(IllegalStateException::class.java) {
            dao.openTextStream(TABLE, OWNER, FIELD, reference).use { it.readBytes() }
        }
        Unit
    }

    private class InMemoryChunkedTextDao : ChunkedTextDao {
        private val chunks = mutableMapOf<ChunkKey, AgentTextChunkEntity>()

        override suspend fun insertTextChunk(chunk: AgentTextChunkEntity) {
            chunks[ChunkKey(chunk.ownerTable, chunk.ownerId, chunk.field, chunk.chunkIndex)] = chunk
        }

        override suspend fun deleteTextChunks(table: String, owner: String, field: String) {
            chunks.keys.removeAll { it.table == table && it.owner == owner && it.field == field }
        }

        override suspend fun textChunks(
            table: String,
            owner: String,
            field: String,
            limit: Int,
            offset: Int,
        ): List<AgentTextChunkEntity> = rows(table, owner, field).drop(offset).take(limit)

        override fun textChunkCursor(table: String, owner: String, field: String): Cursor =
            MatrixCursor(arrayOf("chunk_index", "content")).apply {
                rows(table, owner, field).forEach { addRow(arrayOf<Any>(it.chunkIndex, it.content)) }
            }

        fun rows(table: String, owner: String, field: String): List<AgentTextChunkEntity> =
            chunks.values.filter { it.ownerTable == table && it.ownerId == owner && it.field == field }
                .sortedBy(AgentTextChunkEntity::chunkIndex)

        fun removeChunk(table: String, owner: String, field: String, index: Int) {
            chunks.remove(ChunkKey(table, owner, field, index))
        }
    }

    private data class ChunkKey(val table: String, val owner: String, val field: String, val index: Int)

    private companion object {
        const val TABLE = "conversations"
        const val OWNER = "test-owner"
        const val FIELD = "history"
        const val CHUNK_CHARS = 16_384
    }
}
