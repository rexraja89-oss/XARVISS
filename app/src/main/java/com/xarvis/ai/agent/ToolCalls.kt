package com.xarvis.ai.agent

import com.xarvis.ai.workflow.Step
import java.time.LocalTime

/**
 * Reads the tool lines Gemma writes ("TOOL: contact Atiq") and turns them into steps.
 * Gemma decides which tool to use; this only has to read its choice.
 */
object ToolCalls {

    /** A tool line. Small models sometimes wrap it in markdown or write ACTION instead of TOOL. */
    private val LINE = Regex("""(?im)^[\s*`>-]*(?:TOOL|ACTION)\s*:\s*(.+?)[\s*`]*$""")

    /** The steps asked for in [reply], in order. Unknown tools are ignored. */
    fun parse(reply: String, now: LocalTime = LocalTime.now()): List<Step> =
        LINE.findAll(reply).mapNotNull { parseOne(it.groupValues[1], now) }.toList()

    fun parseOne(call: String, now: LocalTime = LocalTime.now()): Step? {
        val t = call.replace("<", "").replace(">", "").trim().trim('"', '\'', '.').trim()
        arg(t, "time|date|day|clock")?.let { return Step.ReportTime }
        arg(t, "location|where am i|where")?.let { return Step.Location }
        arg(t, "battery|charge")?.let { a ->
            // "battery s22": a linked phone's battery.
            val device = a.replace(Regex("""(?i)\b(?:status|level|percentage|percent|of|on|the|my|phone)\b|'s"""), " ").trim()
            return if (device.isBlank()) Step.Battery else Step.DeviceBattery(device)
        }
        arg(t, "bluetooth")?.let { return onOff(it)?.let(Step::Bluetooth) ?: Step.BluetoothStatus }
        arg(t, "wifi|wi-fi")?.let { a -> onOff(a)?.let { return Step.Wifi(it) } }
        arg(t, "flashlight|flash light|torch|flash")?.let { return Step.Flashlight(onOff(it) ?: true) }
        arg(t, "alarm|set alarm")?.let { return TimeSpecs.alarm(it, now) }
        arg(t, "timer|set timer")?.let { a -> return TimeSpecs.seconds(a)?.let(Step::Timer) }
        arg(t, "call|dial")?.takeIf { it.isNotBlank() }?.let { return Step.Call(it) }
        arg(t, "whatsapp|whats app")?.takeIf { it.isNotBlank() }?.let { a ->
            val (who, text) = splitMessage(a)
            return Step.WhatsApp(who, text)
        }
        arg(t, "sms|text|message")?.let { a ->
            val (who, text) = splitMessage(a)
            return if (who.isNotBlank() && text != null) Step.Sms(who, text) else null
        }
        arg(t, "map|maps|navigate|navigate to|directions|directions to")?.let { return Step.ShowMap(it.ifBlank { null }) }
        arg(t, "ask|send to|share to|type in")?.let { a ->
            val (app, text) = splitMessage(a)
            if (app.isNotBlank() && text != null) return Step.AskApp(app, text.trim('"', '\'').trim())
        }
        arg(t, "jobs|job search|find jobs|job")?.takeIf { it.isNotBlank() }?.let { return jobs(it) }
        arg(t, "take photo|take a photo|take picture|take a picture|photo|picture|capture|selfie")?.let { a ->
            return Step.TakePhoto(selfie = t.contains("selfie", true) || Regex("""(?i)\bfront\b""").containsMatchIn(a))
        }
        arg(t, "remote gallery|remote photos")
            ?.takeIf { it.isNotBlank() }?.let { return Step.RemoteGallery(it.trim('"', '\'', ' ')) }
        arg(t, "search phone|phone search|search my phone|search my files|search files|find on phone|search device|phonesearch")
            ?.removePrefix("for ")?.trim('"', '\'', ' ')?.takeIf { it.isNotBlank() }?.let { return Step.SearchPhone(it) }
        arg(t, "convert to|convert|save as|export as|export")?.let { a -> format(a)?.let { return Step.ConvertFile(it) } }
        arg(t, "files|file|my files|show files|find file|find files|send file|share file")?.let { return Step.ShowFiles(it.trim('"', '\'')) }
        arg(t, "find in|find|search in")?.let { a ->
            val (app, query) = splitMessage(a)
            if (app.isNotBlank() && query != null) return Step.FindInApp(app, query)
        }
        arg(t, "webread|web read|read website|read the website|read page|read the page|read article|read the article|read link|read url|open url|fetch|read")
            ?.let { a -> urlIn(a)?.let { return Step.WebRead(it) } }
        arg(t, "lookup|look up|wikipedia|wiki")?.takeIf { it.isNotBlank() }?.let { return Step.Lookup(it) }
        arg(t, "images|image search|show images|find images|pictures of|photos of|image of|picture of")?.takeIf { it.isNotBlank() }?.let { return Step.WebImages(it) }
        arg(t, "websearch|web search|search web|search the web|search online|find online")?.takeIf { it.isNotBlank() }?.let { return Step.WebSearch(it) }
        arg(t, "search|google")?.takeIf { it.isNotBlank() }?.let { return Step.Search(it) }
        arg(t, "project news|desk news|check desk|check the desk|desk")?.let { return Step.ProjectNews }
        arg(t, "project notes|project")?.takeIf { it.isNotBlank() }?.let { return Step.Project(it.trim('"', '\'')) }
        arg(t, "recall|history|chat history|past chats|earlier chats|search chats")?.let { return Step.Recall(it.trim('"', '\'')) }
        arg(t, "memories|memory|my memories|list memories|what you remember")?.let { if (it.isBlank()) return Step.ListMemories }
        arg(t, "health add|add health|health note|note health")?.takeIf { it.isNotBlank() }?.let { return Step.HealthAdd(it) }
        arg(t, "health export|export health")?.let { return Step.HealthExport }
        arg(t, "health clear|clear health|health delete|delete health")?.let { return Step.HealthClear }
        arg(t, "health|health record|show health|health history|my health")?.let { if (it.isBlank()) return Step.HealthShow else return Step.HealthAdd(it) }
        arg(t, "remember|save|note")?.takeIf { it.isNotBlank() }?.let { return Step.Remember(XarvisAgent.toSecondPerson(it)) }
        arg(t, "open|launch|open app")?.takeIf { it.isNotBlank() }?.let { return Step.LaunchApp(it.removeSuffix(" app").trim()) }
        arg(t, "contact|find contact|find_contact|number|phone")?.let { name ->
            val cleaned = name.replace(Regex("""(?i)'s\b|\b(?:number|phone|mobile|contact)\b"""), " ").trim()
            if (cleaned.isNotBlank()) return Step.FindContact(cleaned.replace(Regex("""\s+"""), " "))
        }
        return null
    }

    /** What Gemma wrote for the user: its reply minus tool lines, including one still being streamed. */
    fun visibleText(raw: String): String = raw.lines().filterNot { line ->
        val t = line.trimStart(' ', '*', '`', '>', '-').uppercase()
        t.startsWith("TOOL") || t.startsWith("ACTION") ||
            (t.isNotEmpty() && ("TOOL:".startsWith(t) || "ACTION:".startsWith(t)))
    }.joinToString("\n").trim()

    /**
     * "painting supervisor OR painting superintendent in Dubai on naukri" -> the titles, place and site.
     * "linkedin: painting supervisor" also names the site.
     */
    internal fun jobs(arg: String): Step.Jobs {
        var a = arg.trim().trim('"', '\'')
        var site: String? = null
        Regex("""^([A-Za-z ]{3,20}):\s*(.+)$""").find(a)?.let { site = it.groupValues[1].trim(); a = it.groupValues[2] }
        Regex("""(?i)\s+on\s+([A-Za-z ]{3,20})$""").find(a)?.let { site = it.groupValues[1].trim(); a = a.substring(0, it.range.first) }
        var place: String? = null
        Regex("""(?i)\s+in\s+([^,]{2,40})$""").find(a)?.let { m ->
            val p = m.groupValues[1].trim()
            if (!p.equals("any country", true) && !p.equals("the world", true) && !p.equals("anywhere", true) && !p.equals("worldwide", true)) place = p
            a = a.substring(0, m.range.first)
        }
        val titles = a.replace(Regex("""(?i)\b(jobs?|vacanc(y|ies)|openings?|requirements?|positions?)\b"""), " ")
            .replace(Regex("""\s+"""), " ").trim().ifBlank { a.trim() }
        return Step.Jobs(titles, place, site)
    }

    /** "a Word file" -> "docx"; null if it names no format XARVIS can make. */
    internal fun format(arg: String): String? {
        val w = arg.lowercase()
        return when {
            Regex("""\bpdf\b""").containsMatchIn(w) -> "pdf"
            Regex("""\b(?:docx?|word)\b""").containsMatchIn(w) -> "docx"
            Regex("""\b(?:xlsx?|excel|spreadsheet)\b""").containsMatchIn(w) -> "xlsx"
            Regex("""\bcsv\b""").containsMatchIn(w) -> "csv"
            Regex("""\b(?:txt|text)\b""").containsMatchIn(w) -> "txt"
            Regex("""\b(?:md|markdown)\b""").containsMatchIn(w) -> "md"
            Regex("""\b(?:html?|web ?page)\b""").containsMatchIn(w) -> "html"
            else -> null
        }
    }

    /** "Ali: running late" -> ("Ali", "running late"); "Ali" -> ("Ali", null). */
    private fun splitMessage(arg: String): Pair<String, String?> {
        val i = arg.indexOf(':')
        return if (i < 0) arg.trim() to null
        else arg.substring(0, i).trim() to arg.substring(i + 1).trim().ifBlank { null }
    }

    /** "on" / "off" at the start of a tool argument; null if neither. */
    private fun onOff(arg: String): Boolean? = when {
        Regex("""^(?:on|enable|start)\b""", RegexOption.IGNORE_CASE).containsMatchIn(arg) -> true
        Regex("""^(?:off|disable|stop)\b""", RegexOption.IGNORE_CASE).containsMatchIn(arg) -> false
        else -> null
    }

    /** A web address inside [text] (full URL or bare domain), normalised, or null. */
    private fun urlIn(text: String): String? {
        val m = Regex("""https?://\S+|(?:[a-z0-9-]+\.)+[a-z]{2,}(?:/\S*)?""", RegexOption.IGNORE_CASE).find(text) ?: return null
        return com.xarvis.ai.tools.WebRead.normalize(m.value)
    }

    /** The argument after tool name [names] ("contact: Atiq" -> "Atiq"; "time" -> ""), or null. */
    private fun arg(text: String, names: String): String? =
        Regex("""^(?:$names)\b\s*[:=\-]?\s*(.*)$""", RegexOption.IGNORE_CASE).find(text)?.groupValues?.get(1)?.trim()
}

/**
 * Linking phones stays exact on purpose: the 6-digit pairing code is a security check and
 * must be passed on exactly as typed, not interpreted.
 */
object LinkCommands {
    /** [pairing]: a pairing code is awaited, so a bare 6-digit number is that code. */
    fun parse(message: String, pairing: Boolean = false): Step? {
        val t = message.trim().trimEnd('.', '!', '?')
        if (pairing && Regex("""^\d{6}$""").matches(t)) return Step.PairCode(t)
        if (t.lowercase() in setOf("devices", "linked devices", "my devices", "list devices")) return Step.ListDevices
        find(t, """^(?:pair|link)\s+with\s+(.+)$""")?.let { return Step.PairWith(it) }
        find(t, """^code\s+(\d{6})$""")?.let { return Step.PairCode(it) }
        find(t, """^(?:unlink|unpair)\s+(.+)$""")?.let { return Step.Unlink(it) }
        return null
    }

    private fun find(text: String, pattern: String): String? =
        Regex(pattern, RegexOption.IGNORE_CASE).find(text)?.groupValues?.get(1)?.trim()
}

/**
 * Rex's health-record commands, parsed deterministically (not left to the brain) so adding,
 * showing, exporting and deleting his medical history always works exactly as said.
 */
object HealthCommands {
    fun parse(message: String): Step? {
        val t = message.trim().trimEnd('.', '!', '?')
        Regex("""(?i)^(?:add (?:to|in)|note (?:in|to)|update) (?:my )?health(?: record| history)?\s*[:\-]?\s*(.+)$""", RegexOption.DOT_MATCHES_ALL)
            .find(t)?.let { return Step.HealthAdd(it.groupValues[1].trim()) }
        if (Regex("""(?i)^(?:export|download|save|share|pdf of) (?:my )?health(?: record| history)?$""").matches(t)) return Step.HealthExport
        if (Regex("""(?i)^(?:delete|clear|erase|reset|remove) (?:my )?health(?: record| history)$""").matches(t)) return Step.HealthClear
        if (Regex("""(?i)^(?:show|view|open|see|what(?:'s| is) in)?\s*(?:my )?health(?: record| history)$""").matches(t)) return Step.HealthShow
        return null
    }
}
