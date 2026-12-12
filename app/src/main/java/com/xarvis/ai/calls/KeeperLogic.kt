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
        val more = if (roman) TEXT_MORE else "शुक्रिया, मैं रेक्स को आपका मैसेज दे दूँगा। कुछ और कहना है?"
        val waking = if (roman) TEXT_WAKING else WAKING
    }

    /** The opening words, in Devanagari for the Hindi voice. */
    fun greeting(address: String): String = Lines(address, false).greeting

    const val WAKING = "ठीक है, मैं अभी रेक्स को इमरजेंसी अलार्म से जगा रहा हूँ। वो आपको तुरंत कॉल करेंगे। अल्लाह हाफ़िज़।"
    const val UNHEARD = "माफ़ कीजिए, मैं आपकी आवाज़ ठीक से नहीं सुन पाया। मैं अभी रेक्स को जगा देता हूँ, वो आपको तुरंत कॉल करेंगे। अल्लाह हाफ़िज़।"

    // ---- Bixby text call ----
    // 12 Dec, test 7: XARVIS answered and spoke, but only the S22's own loudspeaker played it — a call's echo canceller
    // removes whatever the phone itself plays, so the caller heard nothing. Samsung's "Bixby text call" (a button on its
    // ringing screen) speaks typed words INTO the call and shows the caller's words as text: XARVIS types and reads.

    /** One thing on screen, from Hands' screen listing: label, tappable, editable, centre in px, view id, a box's text. */
    data class El(val t: String, val c: Boolean, val e: Boolean, val x: Int, val y: Int, val i: String = "", val v: String = "")

    fun elements(screenJson: String): List<El> = runCatching {
        val a = JSONObject(screenJson).optJSONArray("els") ?: return@runCatching emptyList<El>()
        (0 until a.length()).map { i ->
            a.getJSONObject(i).let {
                El(it.optString("t"), it.optBoolean("c"), it.optBoolean("e"), it.optInt("x"), it.optInt("y"), it.optString("i"), it.optString("v"))
            }
        }
    }.getOrDefault(emptyList())

    private val SEND = Regex("""send( button)?""", RegexOption.IGNORE_CASE)

    /** Bixby text call's Send: a button called "Send" (or with "send" in its id), else something tappable right of the box on its row. */
    fun sendButton(els: List<El>, box: El): El? =
        els.firstOrNull { !it.e && it.c && (SEND.matches(it.t.trim()) || it.i.contains("send", ignoreCase = true)) }
            ?: els.filter { !it.e && it.c && kotlin.math.abs(it.y - box.y) < 150 && it.x > box.x + 150 }.minByOrNull { it.x }

    /** Is the reply still sitting in the box (the box's text, at most 80 letters, is the start of what was typed)? */
    fun stillInBox(box: El?, typed: String): Boolean {
        val v = norm(box?.v.orEmpty())
        return v.isNotEmpty() && norm(typed).startsWith(v.take(30))
    }

    private val TEXT_CALL = Regex("""^(bixby\s+)?text\s+call$""", RegexOption.IGNORE_CASE)

    /** The ringing screen's "Bixby text call" button. */
    fun textCallButton(els: List<El>): El? = els.firstOrNull { it.c && TEXT_CALL.matches(it.t.trim()) }

    private val TO_ANSWER = Regex("""\bto answer (the )?call\b""", RegexOption.IGNORE_CASE)

    /**
     * The circle that picks the call up: the green one ("Answer, Drag right with two fingers to answer call.") or,
     * once Bixby text call is chosen, Bixby's own in the middle ("Bixby text call, Drag right with two fingers to
     * answer call." over "Swipe to continue", 12 Dec test 8) — never Decline.
     */
    fun answerCircle(els: List<El>): El? = els.firstOrNull {
        it.c && (isAnswerAction(it.t.substringBefore(',')) || TO_ANSWER.containsMatchIn(it.t)) && !Regex("decline|reject", RegexOption.IGNORE_CASE).containsMatchIn(it.t)
    }

    /** The box Bixby text call takes a typed reply in (the lowest one on screen). */
    fun replyBox(els: List<El>): El? = els.lastOrNull { it.e }

    /** Lower-case letters and digits only, single spaces: how two screen texts are compared. */
    fun norm(s: String): String = s.lowercase().replace(Regex("""[^\p{L}\p{N}]+"""), " ").trim()

    /**
     * Is this screen line XARVIS's own typing shown back: all of it, or a run of 3+ of its words (a sentence a bubble)?
     * A word or two that also occurs in XARVIS's text ("emergency") is hers.
     */
    fun isOurs(line: String, sent: List<String>): Boolean {
        val l = norm(line)
        if (l.isEmpty()) return true
        return sent.any { s ->
            val n = norm(s)
            n.isNotEmpty() && (n == l || (l.split(' ').size >= 3 && " $n ".contains(" $l ")) || " $l ".contains(" $n "))
        }
    }

    private val CLOCK = Regex("""^\d{1,2}:\d{2}(:\d{2})?$""")
    private val BUTTONISH = Regex(
        """\b(listening|speaking|typing|transcrib\w*|connecting|on hold|text call|voice call|end call|enter message|type a message|send message)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val BIXBY_OWN = Regex("""\b(bixby|automated)\b""", RegexOption.IGNORE_CASE)

    /**
     * What the caller said since XARVIS last looked: text on the text-call screen that wasn't there before ([seen],
     * as [norm] gives it), isn't XARVIS's own typing ([sent]), Bixby's own words, the call clock or a button.
     */
    fun callerLines(els: List<El>, seen: Set<String>, sent: List<String>): List<String> =
        els.asSequence().filter { !it.e }.map { it.t.trim() }
            .filter { t ->
                t.length >= 2 && norm(t).isNotEmpty() && norm(t) !in seen && !CLOCK.matches(t) && !BIXBY_OWN.containsMatchIn(t) &&
                    !(t.length <= 40 && BUTTONISH.containsMatchIn(t)) && !isOurs(t, sent)
            }
            .distinct().toList()

    /** About how long Bixby's English voice takes to read [text] out, in ms. */
    fun speakMs(text: String): Long = 1_500L + text.length * 75L

    /**
     * XARVIS's first typed words on a text call, as two short messages (an English voice reads them: Roman letters).
     * 12 Dec test 9: one 260-letter message stayed in the box while Bixby was still speaking; shorter ones went.
     */
    fun textGreeting(address: String): List<String> = listOf(
        "Assalam-o-Alaikum ${roman(address)}. Main XARVIS hoon, Rex ka assistant. Rex abhi so rahe hain, unka phone silent par hai.",
        "Agar emergency hai, to emergency boliye, main unhe abhi jaga doonga. Warna apna message boliye.",
    )

    const val TEXT_SORRY = "Maaf kijiye, main samajh nahin paaya. Kya aap phir se bolengi?"
    const val TEXT_UNCLEAR = "Maaf kijiye, main samajh nahin paaya. Main abhi Rex ko jaga deta hoon, woh aapko turant call karenge. Allah Hafiz."
    const val TEXT_WAKING = "Theek hai, main Rex ko abhi jaga raha hoon. Woh aapko turant call karenge. Allah Hafiz."
    const val TEXT_MORE = "Shukriya, main Rex ko aapka message de doonga. Kuch aur kehna hai?"
    const val TEXT_BYE = "Theek hai, main Rex ko sab bata doonga. Allah Hafiz."

    private val URGENT = Regex(
        """\b(emergency|emergancy|emergensi|urgent|hospital|accident|ambulance|police|help|serious|bachao|jaldi|uthao|jagao|bimar|beemar|bimaar)\b|이머전시|응급|긴급""",
        RegexOption.IGNORE_CASE,
    )

    /** Does what she said sound urgent? English words come through the call's English speech-to-text as they are. */
    fun soundsUrgent(words: String): Boolean = URGENT.containsMatchIn(words)

    private val ONLY_HELLO = Regex(
        """^(hello|helo|hallo|hi|hey|salam|salaam|assalam\w*|as salam\w*|walaikum\w*|alaikum\w*|haan|han|ji|yes|ok|okay|hm+|xarvis|jarvis|rex|헬로|여보세요|안녕하세요)([\s,.!?]+(hello|helo|hi|salam|alaikum\w*|ji|xarvis|jarvis|rex|헬로|여보세요))*[\s,.!?]*$""",
        RegexOption.IGNORE_CASE,
    )

    /** "Hello", "Hello Xarvis?", "Salam" — a greeting, not a message yet. */
    fun onlyHello(words: String): Boolean = ONLY_HELLO.matches(words.trim())

    /**
     * The call's script when the brain can't be reached (12 Dec test 9: the S22 has no internet during a phone call —
     * Gemini failed in 3 ms, "Unable to resolve host"): an urgent word wakes Rex; otherwise her words are the message —
     * XARVIS thanks her, asks once whether there's more, then says goodbye. [turn] counts her messages, from 1.
     */
    fun scriptedTurn(words: String, turn: Int): Turn = when {
        soundsUrgent(words) -> Turn(TEXT_WAKING, "emergency", words, words)
        turn <= 1 -> Turn(TEXT_MORE, "talk", words, words)
        else -> Turn(TEXT_BYE, "message", words, words)
    }

    /** The brain's instructions on a text call: her words arrive as English speech-to-text, its reply is read out in English. */
    fun textCallPrompt(name: String, address: String): String =
        systemPrompt(name, address, roman = true).replace("If the audio is silent or unclear twice", "If her words are missing or make no sense twice") + "\n" + """
Her words reach you as text from the call's English-only speech-to-text, so Hindi/Urdu comes out as English words that sound alike (e.g. "bowl now key" may be "bolna ki", "sub take hay" may be "sab theek hai"). Work out what she meant from how it sounds; English words (emergency, hospital, call, message) come through as they are.
An English voice reads your "say" into the call: one or two short sentences of simple Roman Hindustani, spelled so an English reader says it right (e.g. "Ji, main samajh gaya. Main Rex ko bata doonga.").
""".trim()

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

    // ---- XARVIS's own line into the call (12 Dec 2026): Shizuku's shell helper plays into the call and hears her ----

    /** 16-bit samples as little-endian bytes (what AudioTrack and AudioRecord carry), and back. */
    fun pcmBytes(pcm: ShortArray): ByteArray {
        val out = ByteArray(pcm.size * 2)
        for (i in pcm.indices) { out[2 * i] = (pcm[i].toInt() and 0xff).toByte(); out[2 * i + 1] = (pcm[i].toInt() shr 8 and 0xff).toByte() }
        return out
    }

    fun pcmShorts(b: ByteArray): ShortArray = ShortArray(b.size / 2) { i -> ((b[2 * i].toInt() and 0xff) or (b[2 * i + 1].toInt() shl 8)).toShort() }

    /** Text that came gzipped (the helper's reports). */
    fun gunzip(b: ByteArray): String = java.util.zip.GZIPInputStream(b.inputStream()).use { it.readBytes() }.toString(Charsets.UTF_8)

    /**
     * The strings of a DEX file — its string table: class, method and field names and every string constant in the code
     * (read on the phone, for how Samsung's in-call screen gets Bixby's voice into a call). Empty if it isn't a DEX file.
     */
    fun dexStrings(dex: ByteArray): List<String> {
        if (dex.size < 0x70 || dex[0] != 'd'.code.toByte() || dex[1] != 'e'.code.toByte() || dex[2] != 'x'.code.toByte()) return emptyList()
        fun u32(at: Int): Int = (dex[at].toInt() and 0xff) or ((dex[at + 1].toInt() and 0xff) shl 8) or
            ((dex[at + 2].toInt() and 0xff) shl 16) or ((dex[at + 3].toInt() and 0xff) shl 24)
        val n = u32(56)
        val idsOff = u32(60)
        if (n < 0 || idsOff < 0 || idsOff.toLong() + 4L * n > dex.size) return emptyList()
        val out = ArrayList<String>(n)
        for (i in 0 until n) {
            var at = u32(idsOff + 4 * i)
            if (at < 0 || at >= dex.size) continue
            while (at < dex.size && (dex[at].toInt() and 0x80) != 0) at++ // the length, a ULEB128
            at++
            var end = at
            while (end < dex.size && dex[end].toInt() != 0) end++
            if (at <= end) out += String(dex, at, end - at, Charsets.UTF_8)
        }
        return out
    }

    /**
     * The lines of [text] matching [filter] (a regular expression, any case; taken literally if it isn't one), each
     * with [around] lines either side, overlapping stretches merged and gaps marked "--"; at most [max] characters. With
     * no filter, the start of [text].
     */
    fun grep(text: String, filter: String, around: Int = 2, max: Int = 48_000): String {
        if (filter.isBlank()) return text.take(max)
        val re = runCatching { Regex(filter, RegexOption.IGNORE_CASE) }.getOrElse { Regex(Regex.escape(filter), RegexOption.IGNORE_CASE) }
        val lines = text.lines()
        val keep = BooleanArray(lines.size)
        var hits = 0
        lines.forEachIndexed { i, l -> if (re.containsMatchIn(l)) { hits++; for (j in maxOf(0, i - around)..minOf(lines.lastIndex, i + around)) keep[j] = true } }
        if (hits == 0) return "(no line matches \"$filter\" in ${lines.size} lines)"
        val out = StringBuilder("$hits matching lines of ${lines.size}:\n")
        var gap = false
        var printed = false
        for (i in lines.indices) {
            if (!keep[i]) { gap = true; continue }
            if (gap && printed) out.append("--\n")
            gap = false
            printed = true
            out.append(lines[i]).append('\n')
            if (out.length > max) return out.take(max).toString() + "\n… (cut at $max characters)"
        }
        return out.toString()
    }

    /** [size] items cut into consecutive ranges of at most [max] (none for 0): how a long answer goes into the call. */
    fun parts(size: Int, max: Int): List<IntRange> = (0 until size step maxOf(1, max)).map { it until minOf(size, it + maxOf(1, max)) }

    /** The loudest sample (absolute) in [pcm]. */
    fun peak(pcm: ShortArray): Int { var p = 0; for (v in pcm) { val a = kotlin.math.abs(v.toInt()); if (a > p) p = a }; return p }

    /**
     * [pcm] at [from] Hz, as [to] Hz (linear interpolation). Going down, each sample is first averaged with its
     * neighbours over one output step, so sounds too high for the new rate don't fold back as noise.
     */
    fun resample(pcm: ShortArray, from: Int, to: Int): ShortArray {
        if (from == to || pcm.isEmpty() || from <= 0 || to <= 0) return pcm.copyOf()
        val src = if (to < from) {
            val w = (from + to - 1) / to
            val sums = LongArray(pcm.size + 1)
            for (i in pcm.indices) sums[i + 1] = sums[i] + pcm[i]
            ShortArray(pcm.size) { i ->
                val a = (i - w / 2).coerceAtLeast(0)
                val b = (a + w).coerceAtMost(pcm.size)
                ((sums[b] - sums[a]) / (b - a)).toInt().toShort()
            }
        } else pcm
        val n = (src.size.toLong() * to / from).toInt()
        val step = from.toDouble() / to
        val last = src.size - 1
        return ShortArray(n) { i ->
            val pos = i * step
            val j = pos.toInt().coerceAtMost(last)
            val f = pos - j
            val a = src[j].toInt()
            val b = src[(j + 1).coerceAtMost(last)].toInt()
            Math.round(a + (b - a) * f).toInt().coerceIn(-32768, 32767).toShort()
        }
    }

    /**
     * Listens to her turn chunk by chunk (her voice straight off the call, so a quiet line is near silence): the turn
     * is over once she spoke (a chunk peaking above [loud]) and [quietMs] then passed quietly; or nothing came for
     * [waitMs]; and never runs past [maxMs].
     */
    class Ear(private val loud: Int = 1_200, private val quietMs: Int = 1_200, private val waitMs: Int = 8_000, private val maxMs: Int = 15_000) {
        var spoke = false; private set
        var ms = 0; private set
        var peak = 0; private set
        private var quiet = 0

        /** One chunk, [chunkMs] long, whose loudest sample was [chunkPeak]; true when her turn is over. */
        fun add(chunkPeak: Int, chunkMs: Int): Boolean {
            ms += chunkMs
            if (chunkPeak > peak) peak = chunkPeak
            if (chunkPeak > loud) { spoke = true; quiet = 0 } else quiet += chunkMs
            return (spoke && quiet >= quietMs) || (!spoke && ms >= waitMs) || ms >= maxMs
        }
    }

    /** Her turns one after another with [gapMs] of silence between: one recording for the brain. */
    fun joinClips(clips: List<ShortArray>, rate: Int, gapMs: Int = 400): ShortArray {
        val gap = rate * gapMs / 1000
        val out = ShortArray(clips.sumOf { it.size } + gap * (clips.size - 1).coerceAtLeast(0))
        var at = 0
        clips.forEachIndexed { i, clip -> if (i > 0) at += gap; clip.copyInto(out, at); at += clip.size }
        return out
    }

    /**
     * The line call's script while the phone has no internet (a phone call cuts the S22's mobile data): thank her and
     * ask once for more, then say goodbye. Her recording is understood the moment the call ends (afterCallPrompt).
     */
    fun lineScript(turn: Int, lines: Lines): Turn = if (turn <= 1) Turn(lines.more, "talk", "") else Turn(lines.bye, "message", "")

    /** The brain's instructions after an offline call: the recording of everything she said → urgent or a message. */
    fun afterCallPrompt(name: String): String = """
You are XARVIS, Rex's personal AI assistant. Rex was asleep, so you answered a phone call from "$name" (close family) and recorded what she said. The phone had no internet during the call, so you could only reply with a fixed script; now decide what to do.
The attached audio is everything she said (Hindi, Urdu or English; short gaps between her turns).
Reply with JSON only: {"heard": "what she said, word for word as you understood it (Roman script), or empty if silent", "intent": "emergency|message", "message": "her message for Rex, in simple English"}
- "emergency" if anything sounds urgent: she says emergency or urgent, someone is ill, hurt or in hospital, an accident, she is scared, crying or upset, she asks for Rex to be woken or to call right now — or the audio is silent or unclear. When in doubt, choose "emergency": Rex would rather be woken.
- otherwise "message".
""".trim()
}
