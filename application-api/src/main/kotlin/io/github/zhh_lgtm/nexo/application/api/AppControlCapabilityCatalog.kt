package io.github.zhh_lgtm.nexo.application.api

/** Public index; [Entry] remains opaque to the catalog and can hold host-only operation bindings. */
class AppControlCapabilityCatalog<Entry : Any>(private val keyOf: (Entry) -> Key) {
    data class Key(val id: String, val category: String, val title: String, val summary: String)
    private data class Indexed<Entry>(val key: Key, val entry: Entry)

    private val lock = Any()
    private val entries = linkedMapOf<String, Indexed<Entry>>()
    private val providerIds = linkedSetOf<String>()

    fun registerProvider(id: String, load: () -> List<Entry>) {
        require(id.matches(PROVIDER_ID)) { "Invalid app control provider id: $id" }
        synchronized(lock) { if (!providerIds.add(id)) return }
        // Load outside the catalog lock. Publish the whole provider only after every id passes.
        var committed = false
        try {
            val batch = load().map(::index)
            val ids = mutableSetOf<String>()
            batch.forEach { item ->
                check(ids.add(item.key.id)) { "Duplicate app control capability: ${item.key.id}" }
            }
            synchronized(lock) {
                batch.forEach { checkAvailable(it.key.id) }
                batch.forEach { entries[it.key.id] = it }
                committed = true
            }
        } finally {
            if (!committed) synchronized(lock) { providerIds.remove(id) }
        }
    }

    fun register(entry: Entry) {
        val item = index(entry)
        synchronized(lock) {
            checkAvailable(item.key.id)
            entries[item.key.id] = item
        }
    }

    private fun index(entry: Entry): Indexed<Entry> {
        val key = keyOf(entry)
        require(key.id.matches(CAPABILITY_ID)) { "Invalid app control capability id: ${key.id}" }
        return Indexed(key, entry)
    }

    private fun checkAvailable(id: String) {
        check(id !in entries) { "Duplicate app control capability: $id" }
    }

    fun find(id: String): Entry? = synchronized(lock) { entries[id.trim()]?.entry }

    fun list(category: String = ""): List<Entry> = synchronized(lock) {
        entries.values.filter { category.isBlank() || it.key.category.equals(category.trim(), ignoreCase = true) }
            .sortedWith(compareBy({ it.key.category }, { it.key.title }))
            .map { it.entry }
    }

    fun search(query: String): List<Entry> {
        val needle = query.trim()
        if (needle.isEmpty()) return list()
        return synchronized(lock) {
            entries.values.filter { (key) ->
                listOf(key.id, key.title, key.category, key.summary).any { it.contains(needle, ignoreCase = true) }
            }.sortedBy { it.key.title }.map { it.entry }
        }
    }

    private companion object {
        val PROVIDER_ID = Regex("[a-z][a-z0-9_.-]{1,63}")
        val CAPABILITY_ID = Regex("""[a-z][a-z0-9_]*(\.[a-z][a-z0-9_]*)+""")
    }
}
