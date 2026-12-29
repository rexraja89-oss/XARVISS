package com.xarvis.ai.learn

import org.json.JSONArray
import java.io.File

/** Rex's courses, the current one first; on this phone only. */
class TutorBook(private val file: File) {
    /** A lesson was just given: the next thing Rex says may be his answer, without "answer:". */
    @Volatile var listening = false

    fun all(): List<Tutor.Course> = runCatching {
        JSONArray(file.readText()).let { a -> (0 until a.length()).map { Tutor.Course.from(a.getJSONObject(it)) } }
    }.getOrDefault(emptyList())

    fun current(): Tutor.Course? = all().firstOrNull()

    fun save(c: Tutor.Course) {
        val rest = all().filter { !it.topic.equals(c.topic, true) }
        file.parentFile?.mkdirs()
        file.writeText(JSONArray((listOf(c) + rest).take(30).map { it.toJson() }).toString())
    }
}
