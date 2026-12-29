package com.xarvis.ai.memory

import android.util.Log
import com.xarvis.ai.net.DeviceLink
import com.xarvis.ai.net.Peer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

/**
 * Keeps remembered facts the same on every linked device.
 *
 * New facts are pushed to linked devices immediately, and devices that were offline catch up
 * by pulling each other's facts ([syncAll]). "forget everything" is recorded as a timestamp
 * rather than just deleting, so a device that missed the wipe can't bring old facts back:
 * anything older than the latest wipe on any device is dropped.
 */
class MemorySync(
    private val memory: MemorySystem,
    private val link: DeviceLink,
    private val onChanged: suspend () -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val merging = Mutex()

    /** Stores [fact] here and on linked devices; false if it was already known. */
    suspend fun remember(fact: String): Boolean {
        if (memory.hasFact(fact)) return false
        val now = System.currentTimeMillis()
        memory.rememberFact(fact, now)
        broadcast { link.pushFact(it, fact, now) }
        return true
    }

    /** Every remembered fact, oldest first. */
    suspend fun facts(): List<String> = entries().map { it.content }

    /** The same with their dates; a fact's number for Rex is its place in this list, from 1. */
    suspend fun entries(): List<MemoryEntry> = memory.allFacts().sortedWith(compareBy({ it.timestamp }, { it.id }))
        .filterNot { Regex("""\d{6}""").matches(it.content.trim()) } // pairing codes once saved by mistake

    /**
     * Forgets one fact: here now, and on linked phones when they next compare memories (within about 5 minutes when both
     * are online), because its mark travels with [snapshot]. True when it is really gone.
     */
    suspend fun forget(fact: String): Boolean {
        merging.withLock {
            memory.forgottenMarks = memory.forgottenMarks + (FactBook.mark(fact) to System.currentTimeMillis())
            memory.allFacts().filter { FactBook.key(it.content) == FactBook.key(fact) }.forEach { memory.deleteEntry(it.id) }
            memory.deleteTaught(fact)
        }
        onChanged()
        return memory.allFacts().none { FactBook.key(it.content) == FactBook.key(fact) }
    }

    /** Replaces [old] by [new]; true when only the new one is left. */
    suspend fun correct(old: String, new: String): Boolean {
        if (FactBook.key(old) == FactBook.key(new)) return true
        val gone = forget(old)
        remember(new)
        onChanged()
        return gone && memory.hasFact(new)
    }

    private suspend fun applyForgotten(theirs: Map<String, Long>): Boolean {
        if (theirs.isEmpty()) return false
        val mine = memory.forgottenMarks
        val all = FactBook.merge(mine, theirs)
        if (all != mine) memory.forgottenMarks = all
        val gone = memory.allFacts().filter { FactBook.forgotten(all, it.content, it.timestamp) }
        gone.forEach { memory.deleteEntry(it.id); memory.deleteTaught(it.content) }
        return gone.isNotEmpty()
    }

    // Health record (kept local for now; not yet synced across devices).
    suspend fun addHealth(text: String) = memory.addHealth(text)
    suspend fun healthEntries() = memory.healthEntries()
    suspend fun clearHealth() = memory.clearHealth()

    suspend fun forgetEverything() {
        val now = System.currentTimeMillis()
        memory.clearFactsBefore(now + 1) // the facts only: chats and the health record have their own delete
        memory.factsClearedAt = now
        onChanged()
        broadcast { link.pushClear(it, now) }
    }

    /** Pulls every reachable linked device's facts and merges them in. */
    suspend fun syncAll() {
        var changed = false
        for (peer in link.pairedPeers()) {
            val snapshot = runCatching { link.pullMemory(peer) }.getOrElse {
                Log.i(TAG, "Couldn't sync with ${peer.name}: ${it.message}")
                continue
            }
            if (merge(snapshot)) changed = true
        }
        if (changed) onChanged()
    }

    // ---- Called by DeviceLink for requests from linked devices ----

    suspend fun snapshot(): JSONObject {
        val facts = JSONArray()
        memory.allFacts().forEach { facts.put(JSONObject().put("c", it.content).put("ts", it.timestamp)) }
        return JSONObject().put("facts", facts).put("cleared", memory.factsClearedAt)
            .put("forgotten", JSONObject(memory.forgottenMarks))
    }

    suspend fun receiveFact(content: String, timestamp: Long) {
        if (merging.withLock { addIfNew(content, timestamp) }) onChanged()
    }

    suspend fun receiveClear(timestamp: Long) {
        if (merging.withLock { applyClear(timestamp) }) onChanged()
    }

    // ---- Merge rules ----

    private suspend fun merge(snapshot: JSONObject): Boolean = merging.withLock {
        var changed = applyClear(snapshot.optLong("cleared", 0L))
        // Older versions of XARVIS don't send this.
        val forgotten = snapshot.optJSONObject("forgotten")
        if (forgotten != null && applyForgotten(forgotten.keys().asSequence().associateWith { forgotten.optLong(it) })) changed = true
        val facts = snapshot.optJSONArray("facts") ?: JSONArray()
        for (i in 0 until facts.length()) {
            val f = facts.getJSONObject(i)
            if (addIfNew(f.getString("c"), f.getLong("ts"))) changed = true
        }
        changed
    }

    private suspend fun addIfNew(content: String, timestamp: Long): Boolean {
        if (timestamp <= memory.factsClearedAt || FactBook.forgotten(memory.forgottenMarks, content, timestamp) || memory.hasFact(content)) return false
        memory.rememberFact(content, timestamp)
        return true
    }

    private suspend fun applyClear(timestamp: Long): Boolean {
        if (timestamp <= memory.factsClearedAt) return false
        memory.clearFactsBefore(timestamp)
        memory.factsClearedAt = timestamp
        return true
    }

    private fun broadcast(block: suspend (Peer) -> Unit) {
        link.pairedPeers().forEach { peer ->
            scope.launch {
                runCatching { block(peer) }.onFailure { Log.i(TAG, "${peer.name} will catch up later: ${it.message}") }
            }
        }
    }

    private companion object {
        const val TAG = "XarvisMemorySync"
    }
}
