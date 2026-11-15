package org.commposed.impl

/** A process-wide byte budget; keys and values never retain module classes or file handles. */
internal class BoundedByteCache(private val limit: Int, private val entryLimit: Int) {
    private val entries = LinkedHashMap<String, ByteArray>(16, 0.75f, true)
    private var bytes = 0

    @Synchronized fun get(key: String): ByteArray? = entries[key]?.clone()

    @Synchronized
    fun put(key: String, value: ByteArray) {
        entries.remove(key)?.let { bytes -= it.size }
        if (value.size > limit) return
        entries[key] = value.clone()
        bytes += value.size
        val iterator = entries.iterator()
        while ((bytes > limit || entries.size > entryLimit) && iterator.hasNext()) {
            bytes -= iterator.next().value.size
            iterator.remove()
        }
    }
}
