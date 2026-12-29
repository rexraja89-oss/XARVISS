package com.xarvis.ai.task

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Where a task had got to, kept on the phone after every step (29 Dec 2026: when Android closed XARVIS or the phone
 * restarted, a running task was simply gone). "Continue the task" goes on at [step]; the steps before it aren't done a
 * second time. It never goes on by itself: Rex may have done the rest by hand meanwhile.
 */
data class Checkpoint(val goal: String, val plan: Plan, val step: Int, val results: List<String>, val at: Long) {
    fun toJson(): String = JSONObject().put("goal", goal).put("plan", plan.toJson()).put("step", step)
        .put("results", JSONArray(results)).put("at", at).toString()

    /** "“Mars clip” stopped before step 3 of 5 (Upload it)." */
    fun line(): String = "“${plan.title}” was cut off at step ${step + 1} of ${plan.steps.size} (${plan.steps[step].title.take(80)})."

    companion object {
        /** Older than this the screen and the reason for the task have most likely changed. */
        const val KEEP_MS = 24 * 3_600_000L

        fun parse(text: String, now: Long): Checkpoint? = runCatching {
            val o = JSONObject(text)
            val plan = Plan.fromJson(o.getJSONObject("plan")) ?: return null
            val results = o.getJSONArray("results").let { a -> (0 until a.length()).map { a.getString(it) } }
            Checkpoint(o.getString("goal"), plan, o.getInt("step"), results, o.getLong("at"))
        }.getOrNull()?.takeIf { it.step in it.plan.steps.indices && now - it.at in 0..KEEP_MS }
    }

    /** The one file; written whole and then swapped in, so a crash while writing leaves the last good one. */
    class Store(private val file: File) {
        fun save(c: Checkpoint) {
            runCatching {
                file.parentFile?.mkdirs()
                val next = File(file.path + ".new")
                next.writeText(c.toJson())
                next.renameTo(file)
            }
        }
        fun read(now: Long): Checkpoint? = runCatching { file.readText() }.getOrNull()?.let { parse(it, now) }
        fun clear() { file.delete() }
    }
}
