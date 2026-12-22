package com.vaultkeep.app.state

import com.vaultkeep.core.mail.MailFolder
import com.vaultkeep.core.mail.MailMessage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

internal class MailboxManager {
    private val tickets = ConcurrentHashMap<String, Long>()
    private val sequence = AtomicLong()
    fun start(id: String) = sequence.incrementAndGet().also { tickets[id] = it }
    operator fun get(id: String) = tickets[id]
    fun invalidate(ids: Set<String>?) {
        if (ids == null) tickets.clear() else ids.forEach { tickets.remove(it) }
    }

    fun merge(
        known: List<MailMessage>,
        received: List<MailMessage>,
        folder: MailFolder,
        now: Long
    ): List<MailMessage> {
        val existing = known.associateBy { it.key }
        val rows = received.map { row ->
            val old = existing[row.key]
            when {
                !row.bodyLoaded && old?.bodyLoaded == true -> old.copy(isRead = row.isRead)
                row.cachedAtEpochMillis > 0 -> row
                else -> row.copy(cachedAtEpochMillis = now)
            }
        }
        val others = if (folder == MailFolder.ALL) emptyList() else known.filter { it.folder != folder }
        return (rows + others).distinctBy { it.key }.sortedByDescending { it.receivedAtEpochMillis }
            .groupBy { it.folder }.values.flatMap { it.take(200) }.sortedByDescending { it.receivedAtEpochMillis }
    }
}
