package com.xarvis.ai.calls

import org.json.JSONObject

/**
 * The pure part of the Call Keeper (11 Dec 2026): when one of the people Rex names calls a third time within ten
 * minutes (imo, WhatsApp or a normal call) and nobody picks up, XARVIS answers, talks with them in Hindustani, and
 * either takes a message or wakes Rex with an alarm. Names live only in the phone's prefs, never in the repo.
 */
object KeeperLogic {

    /** One ring (or a missed call) from someone Rex watches. */
    data class Ring(val app: String, val name: String, val missed: Boolean)

    val CALL_APPS = mapOf(
        "com.imo.android.imoim" to "imo", "com.imo.android.imoimbeta" to "imo", "com.imo.android.imoimlite" to "imo",
        "com.whatsapp" to "WhatsApp", "com.whatsapp.w4b" to "WhatsApp",
        "com.samsung.android.incallui" to "phone", "com.samsung.android.dialer" to "phone",
        "com.google.android.dialer" to "phone", "com.android.server.telecom" to "phone", "com.android.dialer" to "phone",
    )

    private val INCOMING = Regex("""incoming|is calling|calling you|ringing""", RegexOption.IGNORE_CASE)
    private val MISSED = Regex("""missed""", RegexOption.IGNORE_CASE)
    private val NOT_RINGING = Regex("""ongoing|outgoing|on hold|dial(l)?ing|calling…|calling\.\.\.|\b\d{1,2}:\d{2}\b""", RegexOption.IGNORE_CASE)

    /** Packages whose ringing screen (not a notification) shows an incoming call. */
    val CALL_SCREENS = setOf("com.samsung.android.incallui", "com.android.incallui", "com.google.android.dialer", "com.android.dialer")

    private val RINGING_SCREEN = Regex("""\b(answer|accept|decline|reject|incoming|swipe)\b""", RegexOption.IGNORE_CASE)

    /** Does a call screen's text look like it's ringing (Answer / Decline / Incoming call)? */
    fun looksRinging(screen: String): Boolean = RINGING_SCREEN.containsMatchIn(screen)

    /**
     * A ringing call screen (11 Dec 2026 test: Samsung's in-call screen rang four times and only the "missed call"
     * notifications reached Hands — the ring itself is a full-screen window). The screen's text has the caller's
     * name and Answer/Decline.
     */
    fun ringingScreen(pkg: String, screen: String, watched: List<String>): Ring? {
        val app = CALL_APPS[pkg] ?: return null
        if (pkg !in CALL_SCREENS || !RINGING_SCREEN.containsMatchIn(screen)) return null
        val name = matchName(screen, watched) ?: return null
        return Ring(app, name, missed = false)
    }

    /** Who is calling, if it's a call notification from a watched person; null otherwise. */
    fun ring(pkg: String, title: String, text: String, category: String?, watched: List<String>): Ring? {
        val app = CALL_APPS[pkg] ?: (if (category == "call") pkg else return null)
        val all = "$title $text"
        val name = matchName(title, watched) ?: matchName(text, watched) ?: return null
        if (MISSED.containsMatchIn(all)) return Ring(app, name, missed = true)
        val incoming = INCOMING.containsMatchIn(all) || (category == "call" && !NOT_RINGING.containsMatchIn(all))
        return if (incoming) Ring(app, name, missed = false) else null
    }

    /** The watched name found in [s] as a whole word (case ignored), or null. */
    fun matchName(s: String, watched: List<String>): String? = watched.firstOrNull { n ->
        n.isNotBlank() && Regex("""(^|[^\p{L}])""" + Regex.escape(n.lowercase()) + """($|[^\p{L}])""").containsMatchIn(s.lowercase())
    }

    /**
     * Counts separate rings per person. A ring's notification can arrive several times (updates, then "missed"), so
     * events closer than [sameRingMs] to the last counted one are the same ring.
     */
    /**
     * Counts separate calls. While a call rings, the ringing screen reports every ~1.5 s, so a new call starts only
     * after [quietMs] with nothing heard from that person; the "missed" notice that ends a ring belongs to it (up to
     * [missedMs] after the last ring report), and a new ring right after a "missed" is the next call.
     */
    class Counter(private val windowMs: Long = 10 * 60_000L, private val quietMs: Long = 6_000L, private val missedMs: Long = 90_000L) {
        private class Seen(val starts: ArrayList<Long> = ArrayList(), var last: Long = 0, var lastMissed: Boolean = false)
        private val people = HashMap<String, Seen>()

        /** Records an event; returns how many separate calls this person made in the window (this one included). */
        fun add(name: String, now: Long, missed: Boolean = false): Int {
            val s = people.getOrPut(name.lowercase()) { Seen() }
            s.starts.removeAll { now - it > windowMs }
            val gap = now - s.last
            val newCall = s.starts.isEmpty() || when {
                missed -> s.lastMissed || gap > missedMs
                s.lastMissed -> gap > 2_000
                else -> gap > quietMs
            }
            if (newCall) s.starts += now
            s.last = now
            s.lastMissed = missed
            return s.starts.size
        }

        fun clear(name: String) { people.remove(name.lowercase()) }
    }

    /** A notification button that picks the call up ("Answer", "Accept", "Pick up"), not "Decline". */
    fun isAnswerAction(title: String): Boolean {
        val t = title.lowercase().trim()
        return t.isNotEmpty() && t.length <= 30 && !Regex("decline|reject|dismiss|end|ignore|silence").containsMatchIn(t) &&
            Regex("answer|accept|pick up|receive|उठा|जवाब").containsMatchIn(t)
    }

    /** What the brain answered for one turn of the call. */
    data class Turn(val say: String, val intent: String, val message: String, val heard: String = "")

    /** Reads the brain's JSON (fenced or not); a reply that isn't JSON is spoken as is and treated as "talk". */
    fun parseTurn(raw: String): Turn {
        val j = (if (!raw.contains('{')) null else runCatching { JSONObject("{" + raw.substringAfter("{").substringBeforeLast("}") + "}") }.getOrNull())
            ?: return Turn(raw.trim().take(300), "talk", "")
        val intent = j.optString("intent").lowercase().trim().let { if (it in INTENTS) it else "talk" }
        return Turn(j.optString("say").trim(), intent, j.optString("message").trim(), j.optString("heard").trim())
    }

    private val INTENTS = setOf("talk", "message", "emergency", "bye")

    /** "Mum" → people list entry; "Sara=सारा जी" gives the way XARVIS addresses her. */
    data class Person(val name: String, val address: String)

    fun people(spec: String): List<Person> = spec.split(Regex("""\s*(?:,|;|\band\b|&)\s*""", RegexOption.IGNORE_CASE))
        .map { it.trim() }.filter { it.isNotEmpty() }
        .map { p -> val n = p.substringBefore("=").trim(); Person(n, p.substringAfter("=", n).trim().ifEmpty { n }) }
        .filter { it.name.isNotEmpty() }
        .distinctBy { it.name.lowercase() }

    sealed interface Cmd {
        data class Watch(val spec: String) : Cmd
        data object Off : Cmd
        data object Status : Cmd
        data object Messages : Cmd
    }

    /** "answer calls from Sara and Mum", "stop answering calls", "call keeper", "call messages". */
    fun parseCommand(message: String): Cmd? {
        val m = message.trim().trimEnd('.', '!', '?')
        Regex("""^(?:xarvis[, ]+)?(?:please\s+)?(?:answer|pick up|receive|keep)\s+(?:the\s+)?calls?\s+(?:from|of|for)\s+(.+)$""", RegexOption.IGNORE_CASE)
            .find(m)?.let { return Cmd.Watch(it.groupValues[1]) }
        if (Regex("""^(?:stop|don'?t|do not)\s+(?:answering|picking up|answer)\s+(?:my\s+)?calls?|^call keeper\s+off$""", RegexOption.IGNORE_CASE).containsMatchIn(m)) return Cmd.Off
        if (Regex("""^(?:call keeper|who(?:se)? calls? do you answer|call keeper status)$""", RegexOption.IGNORE_CASE).matches(m)) return Cmd.Status
        if (Regex("""^(?:call|caller|phone)\s+messages?$|^(?:any\s+)?messages? from (?:the\s+)?calls?$""", RegexOption.IGNORE_CASE).matches(m)) return Cmd.Messages
        return null
    }

    /**
     * What XARVIS says on a call. [roman] = the phone has no voice that reads Hindi script (the S22's Samsung engine
     * hasn't Hindi: 12 Dec test), so the same words go in Roman letters for an English voice.
     */
    class Lines(address: String, val roman: Boolean) {
        private val a = if (roman) roman(address) else address
        val greeting = if (roman)
            "Assalam-o-Alaikum $a. Main Rex ka assistant XARVIS bol raha hoon. Rex abhi aaraam kar rahe hain aur unka phone silent par hai. " +
                "Kya koi emergency hai? Ya aap unke liye koi message chhodna chahengi? Main unhe bata doonga."
        else
            "अस्सलाम-ओ-अलैकुम $a। मैं रेक्स का असिस्टेंट ज़ार्विस बोल रहा हूँ। रेक्स अभी आराम कर रहे हैं और उनका फ़ोन साइलेंट पर है। " +
                "क्या कोई इमरजेंसी है? या आप उनके लिए कोई मैसेज छोड़ना चाहेंगी? मैं उन्हें बता दूँगा।"
        val sorry = if (roman) "Maaf kijiye, aawaaz nahin aayi. Kya aap phir se bolengi?" else "माफ़ कीजिए, आवाज़ नहीं आई। क्या आप फिर से बोलेंगी?"
        val unheard = if (roman)
            "Maaf kijiye, main aapki aawaaz theek se nahin sun paaya. Main abhi Rex ko jaga deta hoon, woh aapko turant call karenge. Allah Hafiz."
        else UNHEARD
        val bye = if (roman) "Theek hai, main Rex ko bata doonga. Allah Hafiz." else "ठीक है, मैं रेक्स को बता दूँगा। अल्लाह हाफ़िज़।"
    }

    /** The opening words, in Devanagari for the Hindi voice. */
    fun greeting(address: String): String = Lines(address, false).greeting

    const val WAKING = "ठीक है, मैं अभी रेक्स को इमरजेंसी अलार्म से जगा रहा हूँ। वो आपको तुरंत कॉल करेंगे। अल्लाह हाफ़िज़।"
    const val UNHEARD = "माफ़ कीजिए, मैं आपकी आवाज़ ठीक से नहीं सुन पाया। मैं अभी रेक्स को जगा देता हूँ, वो आपको तुरंत कॉल करेंगे। अल्लाह हाफ़िज़।"

    private val ROMAN_WORDS = mapOf("मैम" to "Mam", "मैडम" to "Madam", "अम्मा" to "Ammaa", "अम्मी" to "Ammi", "रेक्स" to "Rex", "सर" to "Sir", "जी" to "ji")
    private val VOWELS = mapOf('अ' to "a", 'आ' to "aa", 'इ' to "i", 'ई' to "ee", 'उ' to "u", 'ऊ' to "oo", 'ए' to "e", 'ऐ' to "ai", 'ओ' to "o", 'औ' to "au", 'ऋ' to "ri")
    private val SIGNS = mapOf('ा' to "aa", 'ि' to "i", 'ी' to "ee", 'ु' to "u", 'ू' to "oo", 'े' to "e", 'ै' to "ai", 'ो' to "o", 'ौ' to "au", 'ृ' to "ri", 'ॉ' to "o", 'ॅ' to "e")
    private val CONSONANTS = mapOf(
        'क' to "k", 'ख' to "kh", 'ग' to "g", 'घ' to "gh", 'ङ' to "n", 'च' to "ch", 'छ' to "chh", 'ज' to "j", 'झ' to "jh", 'ञ' to "n",
        'ट' to "t", 'ठ' to "th", 'ड' to "d", 'ढ' to "dh", 'ण' to "n", 'त' to "t", 'थ' to "th", 'द' to "d", 'ध' to "dh", 'न' to "n",
        'प' to "p", 'फ' to "ph", 'ब' to "b", 'भ' to "bh", 'म' to "m", 'य' to "y", 'र' to "r", 'ल' to "l", 'व' to "v", 'श' to "sh",
        'ष' to "sh", 'स' to "s", 'ह' to "h",
    )
    private val NUKTA = mapOf('क' to "q", 'ख' to "kh", 'ग' to "gh", 'ज' to "z", 'फ' to "f", 'ड' to "r", 'ढ' to "rh")

    /** Devanagari → Roman letters (known words first, then letter by letter); other text is left as it is. */
    fun roman(text: String): String = text.split(" ").joinToString(" ") { w -> ROMAN_WORDS[w] ?: romanWord(w) }

    private fun romanWord(w: String): String {
        if (w.none { it in '\u0900'..'\u097F' }) return w
        val out = StringBuilder()
        var i = 0
        while (i < w.length) {
            val ch = w[i]
            val cons = CONSONANTS[ch]
            if (cons != null) {
                val nukta = i + 1 < w.length && w[i + 1] == '\u093C'
                out.append(if (nukta) NUKTA[ch] ?: cons else cons)
                if (nukta) i++
                val next = w.getOrNull(i + 1)
                when {
                    next == '\u094D' -> i++ // virama: no vowel
                    next != null && SIGNS.containsKey(next) -> { out.append(SIGNS[next]); i++ }
                    next != null && (CONSONANTS.containsKey(next) || next in "ंँः") -> out.append("a")
                    else -> {} // the last letter of a word keeps no "a" (मैम → maim)
                }
            } else when (ch) {
                'ं', 'ँ' -> out.append("n")
                'ः' -> out.append("h")
                '।' -> out.append(".")
                else -> out.append(VOWELS[ch] ?: SIGNS[ch] ?: ch.toString())
            }
            i++
        }
        return out.toString().replaceFirstChar { it.uppercase() }
    }

    /** The brain's instructions for one call. */
    fun systemPrompt(name: String, address: String, roman: Boolean = false): String = """
You are XARVIS, Rex's personal AI assistant, answering a phone call for him because he is asleep and his phone is on silent.
The caller is "$name" — someone very close to Rex (family). Address her as "${if (roman) roman(address) else address}". She has called several times, so she may be worried.
Speak natural, warm, respectful Hindustani (Hindi-Urdu as spoken at home), ${if (roman) "written in simple Roman letters (Hinglish, e.g. \"Ji, main samajh gaya\") because the voice can only read Roman letters" else "written in Devanagari script"}. At most two short sentences.
Your job: find out whether it is an emergency, or take her message for Rex. Be calm and reassuring.
Reply with JSON only: {"heard": "what she just said, word for word as you understood it (Roman script), or empty if silent", "say": "...", "intent": "talk|message|emergency|bye", "message": "her message for Rex, in simple English, or empty"}
- intent "emergency": she says it is urgent or an emergency, someone is ill, hurt, in hospital, an accident, she is scared, or she insists Rex must be woken. Then "say" tells her you are waking him now and he will call her right away.
- intent "message": you have her message; "say" repeats it in a few words, promises to tell Rex as soon as he wakes, and says goodbye (Allah Hafiz).
- intent "bye": she wants to end the call; say goodbye kindly.
- intent "talk": anything else, e.g. ask again kindly if you could not hear or understand.
If the audio is silent or unclear twice, choose "emergency" — when in doubt, wake Rex.
Never share Rex's private information, never promise anything except passing the message or waking him.
""".trim()

    /**
     * Gemini models for a live call, fastest-good first: "flash" chat models (then flash-lite), never the voice,
     * picture, live or experimental ones; the model that answered the last call goes first. 12 Dec test: the chat
     * path took 47 s a turn (a 45-s read timeout on the first model, then the next one answered).
     */
    fun callModels(models: List<String>, last: String?): List<String> {
        val bad = Regex("tts|image|live|native-audio|audio|thinking|embed|computer|robotics|learnlm|aqa|gemma|exp")
        val ok = models.filter { it.contains("flash") && !bad.containsMatchIn(it) }
            .sortedByDescending { id ->
                var s = if (id.contains("flash-lite")) 50 else 60
                Regex("""(\d+)\.(\d+)""").find(id)?.let {
                    val major = it.groupValues[1].toInt()
                    s += major * 10 + it.groupValues[2].toInt()
                    if (major >= 3) s -= 30 // 3.x can't switch thinking off: slower on a call (12 Dec: gemini-3.6-flash timed out)
                }
                if (id.contains("preview")) s -= 15
                if (Regex("""-\d{3,}$""").containsMatchIn(id)) s -= 3
                s
            }
        val list = ok.ifEmpty { listOf("gemini-2.5-flash", "gemini-2.0-flash", "gemini-2.5-flash-lite") }
        return if (last != null && last in list) listOf(last) + list.filter { it != last } else list
    }

    /** The 16-bit samples and sample rate of a mono PCM WAV file (as TextToSpeech writes them); null if it isn't one. */
    fun wavPcm(bytes: ByteArray): Pair<ShortArray, Int>? {
        if (bytes.size < 44 || String(bytes, 0, 4, Charsets.US_ASCII) != "RIFF" || String(bytes, 8, 4, Charsets.US_ASCII) != "WAVE") return null
        fun i32(at: Int) = (bytes[at].toInt() and 0xff) or ((bytes[at + 1].toInt() and 0xff) shl 8) or
            ((bytes[at + 2].toInt() and 0xff) shl 16) or ((bytes[at + 3].toInt() and 0xff) shl 24)
        fun i16(at: Int) = (bytes[at].toInt() and 0xff) or ((bytes[at + 1].toInt() and 0xff) shl 8)
        var rate = 0
        var bits = 0
        var at = 12
        while (at + 8 <= bytes.size) {
            val id = String(bytes, at, 4, Charsets.US_ASCII)
            val len = i32(at + 4)
            if (id == "fmt " && at + 24 <= bytes.size) { rate = i32(at + 12); bits = i16(at + 22) }
            if (id == "data") {
                if (rate <= 0 || bits != 16) return null
                val end = minOf(bytes.size, at + 8 + (if (len <= 0) bytes.size else len))
                val n = (end - at - 8) / 2
                return ShortArray(n) { i -> i16(at + 8 + i * 2).toShort() } to rate
            }
            if (len < 0) return null
            at += 8 + len + (len and 1)
        }
        return null
    }

    /**
     * The median pitch (Hz) of speech, by autocorrelation over 40-ms frames (the shortest lag close to the best one,
     * so it doesn't halve the pitch); 0 if nothing is voiced. Men speak around 85-155 Hz, women around 165-255 Hz:
     * Call Keeper picks the deepest Hindi voice, since XARVIS speaks as a man ("bol raha hoon").
     */
    fun pitch(pcm: ShortArray, rate: Int): Int {
        val frame = rate * 40 / 1000
        val minLag = rate / 400
        val maxLag = rate / 60
        val found = ArrayList<Int>()
        val r = DoubleArray(maxLag + 1)
        var start = 0
        while (start + frame + maxLag < pcm.size) {
            var energy = 0.0
            for (i in start until start + frame) energy += pcm[i].toDouble() * pcm[i]
            if (energy / frame > 300.0 * 300.0) {
                var best = 0.0
                for (lag in minLag..maxLag) {
                    var sum = 0.0
                    for (i in start until start + frame) sum += pcm[i].toDouble() * pcm[i + lag]
                    r[lag] = sum
                    if (sum > best) best = sum
                }
                if (best > 0.3 * energy) {
                    val lag = (minLag + 1 until maxLag).firstOrNull { r[it] >= 0.85 * best && r[it] >= r[it - 1] && r[it] >= r[it + 1] }
                    if (lag != null) found += rate / lag
                }
            }
            start += frame
        }
        return if (found.isEmpty()) 0 else found.sorted()[found.size / 2]
    }

    /** Half the sample rate (pairs averaged): a phone call carries nothing above ~3.4 kHz, and the upload halves. */
    fun halve(pcm: ShortArray): ShortArray = ShortArray(pcm.size / 2) { i -> ((pcm[2 * i] + pcm[2 * i + 1]) / 2).toShort() }
}
