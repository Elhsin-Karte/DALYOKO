package com.example.dalyoko.ui.markdown

/** Process-wide bounded LRU for parsed Markdown ASTs (avoids re-parsing on LazyColumn scroll-back). */
internal object MarkdownAstCache {
    private const val MAX_SOURCE_CHARS = 2_000_000L
    private const val MAX_ENTRIES = 128
    private val map = LinkedHashMap<String, List<MarkdownBlock>>(64, 0.75f, true)
    private var totalChars = 0L
    private var missLoads = 0L
    private var hits = 0L

    fun getOrPut(source: String, loader: () -> List<MarkdownBlock>): List<MarkdownBlock> {
        if (source.isBlank()) return loader()
        val cost = source.length.toLong().coerceAtLeast(1L)
        synchronized(map) {
            map[source]?.let {
                hits++
                return it
            }
            missLoads++
            val parsed = loader()
            if (cost <= MAX_SOURCE_CHARS) {
                map[source] = parsed
                totalChars += cost
                val it = map.entries.iterator()
                while (it.hasNext() && (map.size > MAX_ENTRIES || totalChars > MAX_SOURCE_CHARS)) {
                    val eldest = it.next()
                    totalChars -= eldest.key.length.toLong().coerceAtLeast(1L)
                    it.remove()
                }
            }
            return parsed
        }
    }

    fun cachedSourceChars(): Long = synchronized(map) { totalChars }
    fun cachedEntries(): Int = synchronized(map) { map.size }
    fun maxSourceCharsLimit(): Long = MAX_SOURCE_CHARS
    fun missLoadCount(): Long = synchronized(map) { missLoads }
    fun hitCount(): Long = synchronized(map) { hits }

    fun clear() = synchronized(map) {
        map.clear(); totalChars = 0L; missLoads = 0L; hits = 0L
    }
}
