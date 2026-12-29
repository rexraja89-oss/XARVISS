package com.xarvis.ai.memory

import java.security.MessageDigest

/**
 * The rules for finding, forgetting and correcting one remembered fact. Pure, unit-tested.
 *
 * A forgotten fact leaves a mark (a hash with the time, never its words), kept on every linked phone, so a phone that
 * still has the fact can't bring it back. Told again later, it is newer than its mark and stays.
 */
object FactBook {

    /** The same fact however it's written: capitals, spaces and the full stop don't matter. */
    fun key(fact: String): String = fact.lowercase().replace('’', '\'').replace(Regex("""\s+"""), " ").trim().trimEnd('.', '!', ' ')

    fun mark(fact: String): String =
        MessageDigest.getInstance("SHA-256").digest(("xarvis:" + key(fact)).toByteArray()).take(16).joinToString("") { "%02x".format(it) }

    /** Was [fact], told at [told], forgotten after that? */
    fun forgotten(marks: Map<String, Long>, fact: String, told: Long): Boolean = marks[mark(fact)]?.let { it >= told } ?: false

    /** Both phones' marks together, the latest time for each. */
    fun merge(a: Map<String, Long>, b: Map<String, Long>): Map<String, Long> {
        val all = HashMap(a)
        for ((k, t) in b) all[k] = maxOf(all[k] ?: 0L, t)
        return all
    }

    /**
     * Which of [facts] does Rex mean by [words]? Its exact words first, else every fact with all his words,
     * else the ones with most of them. More than one: he is asked which.
     */
    fun find(facts: List<String>, words: String): List<Int> {
        val exact = facts.indices.filter { key(facts[it]) == key(words) }
        if (exact.isNotEmpty()) return exact
        val want = Related.words(words)
        if (want.isEmpty()) return emptyList()
        val shared = facts.map { f -> Related.words(f).let { have -> want.count { it in have } } }
        val best = shared.maxOrNull() ?: 0
        if (best == 0 || best * 3 < want.size * 2) return emptyList()
        return facts.indices.filter { shared[it] == best }
    }

    /** Did this message of Rex's teach XARVIS [fact]? It goes with the fact, or the old chat would bring it back. */
    fun taught(message: String, fact: String): Boolean {
        val told = MemoryCommands.parse(message) as? MemoryCommands.Cmd.Remember ?: return false
        val a = Related.words(told.fact)
        return a.isNotEmpty() && a == Related.words(fact)
    }

    /** With more facts than fit, the ones about [message] first, then the newest. */
    fun pick(newestFirst: List<String>, message: String, room: Int): List<String> {
        if (newestFirst.sumOf { it.length + 3 } <= room) return newestFirst
        val about = Related.words(message)
        var used = 0
        val chosen = newestFirst.indices.sortedByDescending { i -> Related.words(newestFirst[i]).count { it in about } }
            .takeWhile { used += newestFirst[it].length + 3; used <= room }.toSet()
        return newestFirst.filterIndexed { i, _ -> i in chosen }
    }
}
