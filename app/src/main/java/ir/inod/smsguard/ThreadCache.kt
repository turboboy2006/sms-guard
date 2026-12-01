package ir.inod.smsguard

import android.content.Context
import java.io.File

/**
 * One conversation as it was last seen.
 *
 * This is deliberately a separate, flat type instead of a persisted
 * [ThreadSummary]: the cache must not depend on how the classifier or the
 * appearance layer evolve, so it stores only the fields that are expensive to
 * rebuild (the resolved category and the computed risk reason).
 */
data class CachedThread(
    val threadId: Long,
    val messageId: Long,
    val address: String,
    val snippet: String,
    val date: Long,
    val unreadCount: Int,
    val categoryId: String,
    val colorHex: String,
    val riskLabel: String?,
    /** false only for rows written by a background patch that never saw the provider. */
    val known: Boolean = true,
    val delivery: DeliveryState? = null
) {

    fun toSummary(): ThreadSummary = ThreadSummary(
        threadId = threadId,
        messageId = messageId,
        address = address,
        snippet = snippet,
        date = date,
        unreadCount = unreadCount,
        categoryId = categoryId,
        colorHex = colorHex,
        riskLabel = riskLabel,
        known = known,
        delivery = delivery
    )
}

/**
 * Persists the inbox between launches.
 *
 * Why this exists: reading and classifying the SMS provider takes seconds on a
 * large mailbox, and paying that on every cold start is what made the app feel
 * slow. The cache is written on a background thread after every successful
 * sync, and read on the very next start so the list is on screen immediately;
 * the provider pass then only has to update what actually changed.
 *
 * The file is line-oriented rather than JSON. A cache is written whole and read
 * whole, it is never queried, and a damaged line can simply be skipped — which
 * is exactly the failure mode a chatty JSON array handles badly.
 */
object ThreadCache {

    private const val FILE_NAME = "inbox-cache.tsv"
    private const val MAGIC = "SMSCACHE1"
    /** وضعیت «این کش از یک اسکن کامل آمده» بیرون از فایل کش نگه داشته می‌شود. */
    private const val STATE_PREFS = "sms_cache_state"
    private const val KEY_COMPLETE = "complete"
    /**
     * Conversation summaries, not full messages.  Four thousand was enough
     * for a typical inbox but silently hid old conversations after a cold
     * start for users with a large SMS history.  Keeping fifty thousand rows
     * preserves a fast first frame without making the provider scan the
     * source of truth for every navigation.
     */
    private const val MAX_ROWS = 50_000

    /** The separator unit: U+001F, never present in a sender ID or an SMS body. */
    private const val SEP = "\u001F"

    private val lock = Any()
    @Volatile private var memory: List<CachedThread>? = null
    @Volatile private var memoryNewestId: Long = -1L

    fun read(context: Context): List<CachedThread> = synchronized(lock) { readLocked(context) }

    /** Tiny first-screen snapshot; never parses the entire mailbox on the UI thread. */
    fun readPreview(context: Context, limit: Int = 60): List<CachedThread> {
        /* بدون گرفتن قفل: بازدسته‌بندی در پس‌زمینه ممکن است همین حالا در حال
           نوشتن کل کش باشد و اگر صفحهٔ اول منتظر آن قفل بماند، همان تأخیر یک
           ثانیه‌ای شروع برنامه را می‌سازد. نوشتن روی فایل موقت و سپس
           نام‌گذاری دوباره است، پس خواندنِ بدون قفل همیشه یک فایل سالم
           می‌بیند. */
        memory?.let { return it.take(limit) }
        return runCatching {
            file(context).bufferedReader().use { reader ->
                parse(reader.lineSequence().take(limit + 1).joinToString("\n"))
            }
        }.getOrDefault(emptyList())
    }

    /** Caller must already hold [lock]. */
    private fun readLocked(context: Context): List<CachedThread> {
        memory?.let { return it }
        val loaded = runCatching { parse(file(context).readText()) }.getOrDefault(emptyList())
        memory = loaded
        memoryNewestId = loaded.firstOrNull()?.messageId ?: -1L
        return loaded
    }

    /**
     * Row id of the newest cached message. Compared against the provider's first
     * row to decide whether a full re-classification is needed at all.
     */
    fun newestMessageId(context: Context): Long {
        if (memory != null) return memoryNewestId
        read(context)
        return memoryNewestId
    }

    fun write(context: Context, threads: List<CachedThread>) {
        synchronized(lock) {
            memory = threads
            memoryNewestId = threads.firstOrNull()?.messageId ?: -1L
            persist(context, threads)
        }
        setComplete(context, true)
    }

    /**
     * Read-modify-write under one lock.
     *
     * The SMS receiver patches the cache from its own thread while a sync or a
     * background job may be writing the whole list. Doing `read`, mutate, then
     * `write` at the call site loses whichever update landed in between — which
     * shows up as a message that quietly is not in the inbox until the next
     * provider pass. This closes that window.
     *
     * An empty cache is left alone: patching one row into it would produce a
     * cache whose newest message matches the provider, and the next launch
     * would take that single row for the whole inbox. That is exactly how the
     * list once shrank to the one conversation a notification had opened.
     */
    fun update(context: Context, transform: (List<CachedThread>) -> List<CachedThread>) {
        synchronized(lock) {
            val current = readLocked(context)
            if (current.isEmpty()) return
            val next = transform(current)
            memory = next
            memoryNewestId = next.firstOrNull()?.messageId ?: -1L
            persist(context, next)
        }
    }

    fun clear(context: Context) {
        synchronized(lock) {
            memory = null
            memoryNewestId = -1L
        }
        setComplete(context, false)
        runCatching { file(context).delete() }
    }

    /**
     * Whether the cache on disk came from a full provider scan.
     *
     * "Newest row matches" is only evidence of freshness if the cache actually
     * holds the whole inbox; after a clear (or a partial write) it does not,
     * and returning the cached rows would hide every other conversation.
     */
    fun isComplete(context: Context): Boolean =
        context.applicationContext
            .getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_COMPLETE, false)

    private fun setComplete(context: Context, value: Boolean) {
        context.applicationContext.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_COMPLETE, value).apply()
    }

    fun size(context: Context): Int = read(context).size

    /**
     * A stamp of the current cache state.
     *
     * A caller that reads the cache, does slow work, and then writes the whole
     * list can silently drop an update that landed in between — typically the
     * SMS receiver patching in a message that arrived while the provider was
     * being scanned. Comparing this stamp before the write closes that window.
     */
    fun stateStamp(context: Context): Long {
        synchronized(lock) {
            if (memory != null) return memoryNewestId
        }
        return newestMessageId(context)
    }

    /**
     * Writes [threads] unless the cache changed since [stamp] was taken, in
     * which case the newer version wins and nothing is written.
     */
    fun writeUnlessChanged(context: Context, stamp: Long, threads: List<CachedThread>) {
        synchronized(lock) {
            val current = readLocked(context)
            val byThread = LinkedHashMap<Long, CachedThread>(threads.size + 8)
            threads.forEach { byThread[it.threadId] = it }
            if (memoryNewestId != stamp) {
                // A receiver patched in a new message while the full provider
                // scan ran. Keep that newer row, but never discard the full
                // scan and leave the next cold start with only one conversation.
                current.forEach { latest ->
                    val scanned = byThread[latest.threadId]
                    if (scanned == null || latest.date > scanned.date ||
                        (latest.date == scanned.date && latest.messageId > scanned.messageId)
                    ) byThread[latest.threadId] = latest
                }
            }
            val complete = byThread.values.sortedByDescending { it.date }
            memory = complete
            memoryNewestId = complete.firstOrNull()?.messageId ?: -1L
            persist(context, complete)
        }
        setComplete(context, true)
    }

    private fun file(context: Context) = File(context.applicationContext.filesDir, FILE_NAME)

    /**
     * Writes the file under the same lock as the in-memory snapshot, so an
     * older background write cannot replace a newer receiver update.
     * Write beside the real file and swap, so a crash mid-write
     * leaves the previous cache intact instead of a truncated one.
     */
    private fun persist(context: Context, threads: List<CachedThread>) {
        runCatching {
            val target = file(context)
            val temp = File(target.parentFile, "$FILE_NAME.tmp")
            temp.writeText(serialize(threads))
            if (target.exists()) target.delete()
            temp.renameTo(target)
        }
    }

    // ------------------------------------------------------------- serialising

    private fun serialize(threads: List<CachedThread>): String {
        val sb = StringBuilder(MAGIC).append('\n')
        for (t in threads.take(MAX_ROWS)) {
            sb.append(t.threadId).append(SEP)
                .append(t.messageId).append(SEP)
                .append(t.date).append(SEP)
                .append(t.unreadCount).append(SEP)
                .append(t.categoryId).append(SEP)
                .append(t.colorHex).append(SEP)
                .append(if (t.known) "1" else "0").append(SEP)
                .append(escape(t.address)).append(SEP)
                .append(escape(t.snippet)).append(SEP)
                .append(escape(t.riskLabel.orEmpty())).append(SEP)
                .append(t.delivery?.name.orEmpty())
                .append('\n')
        }
        return sb.toString()
    }

    private fun parse(text: String): List<CachedThread> {
        val out = ArrayList<CachedThread>()
        var first = true
        for (line in text.lineSequence()) {
            if (line.isBlank()) continue
            if (first) {
                first = false
                if (line.trim() == MAGIC) continue
            }
            val f = line.split(SEP)
            if (f.size < 10) continue
            val threadId = f[0].toLongOrNull() ?: continue
            val messageId = f[1].toLongOrNull() ?: continue
            out.add(
                CachedThread(
                    threadId = threadId,
                    messageId = messageId,
                    address = unescape(f[7]),
                    snippet = unescape(f[8]),
                    date = f[2].toLongOrNull() ?: 0L,
                    unreadCount = f[3].toIntOrNull() ?: 0,
                    categoryId = f[4],
                    colorHex = f[5],
                    riskLabel = unescape(f[9]).ifBlank { null },
                    known = f[6] != "0",
                    delivery = f.getOrNull(10)?.takeIf { it.isNotBlank() }?.let {
                        runCatching { DeliveryState.valueOf(it) }.getOrNull()
                    }
                )
            )
        }
        return out
    }

    private fun escape(value: String): String = value
        .replace("\\", "\\\\")
        .replace("\n", "\\n")
        .replace("\r", "")

    private fun unescape(value: String): String {
        val sb = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            val c = value[i]
            if (c == '\\' && i + 1 < value.length) {
                when (value[i + 1]) {
                    'n' -> sb.append('\n')
                    '\\' -> sb.append('\\')
                    else -> sb.append(value[i + 1])
                }
                i += 2
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
    }
}
