package com.xarvis.ai.calls

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeeperLogicTest {
    private val watched = listOf("Sara", "Mum")

    @Test fun recognisesIncomingCallsFromWatchedPeopleOnEachApp() {
        assertEquals(KeeperLogic.Ring("imo", "Sara", false), KeeperLogic.ring("com.imo.android.imoim", "Sara", "Incoming voice call", "call", watched))
        assertEquals(KeeperLogic.Ring("WhatsApp", "Mum", false), KeeperLogic.ring("com.whatsapp", "Mum", "Incoming voice call", "call", watched))
        assertEquals(KeeperLogic.Ring("phone", "Mum", false), KeeperLogic.ring("com.samsung.android.incallui", "Mum", "Incoming call", "call", watched))
        assertEquals("Sara", KeeperLogic.ring("com.whatsapp", "sara ❤", "", "call", watched)?.name) // category alone, emoji in the name
        assertEquals(true, KeeperLogic.ring("com.imo.android.imoim", "Missed call", "Sara", null, watched)?.missed)
    }

    @Test fun ignoresOtherPeopleAppsAndOwnCalls() {
        assertNull(KeeperLogic.ring("com.whatsapp", "Atiq", "Incoming voice call", "call", watched))
        assertNull(KeeperLogic.ring("com.whatsapp", "Sara", "Hi, how are you?", "msg", watched)) // a chat message
        assertNull(KeeperLogic.ring("com.facebook.orca", "Sara", "Incoming call", "msg", watched)) // another app, not a call notification
        assertNull(KeeperLogic.ring("com.whatsapp", "Sara", "Ongoing voice call", "call", watched))
        assertNull(KeeperLogic.ring("com.whatsapp", "Sara", "Calling…", "call", watched)) // Rex calling her
        assertNull(KeeperLogic.ring("com.whatsapp", "Sarakhan", "Incoming voice call", "call", watched)) // whole word only
    }

    @Test fun recognisesSamsungsRingingScreen() {
        val screen = "Sara Mobile 050 123 4567 Answer Decline Send message"
        assertEquals(KeeperLogic.Ring("phone", "Sara", false), KeeperLogic.ringingScreen("com.samsung.android.incallui", screen, watched))
        assertNull(KeeperLogic.ringingScreen("com.samsung.android.incallui", "Sara 00:12 End call Speaker Mute", watched)) // already talking
        assertNull(KeeperLogic.ringingScreen("com.samsung.android.incallui", "Atiq Answer Decline", watched))
        assertNull(KeeperLogic.ringingScreen("com.whatsapp", "Sara Answer Decline", watched)) // WhatsApp's chats aren't call screens
        assertEquals("com.example.voip", KeeperLogic.ring("com.example.voip", "Mum", "Incoming call", "call", watched)?.app) // any app's call notification
    }

    @Test fun knowsARingingScreen() {
        assertTrue(KeeperLogic.looksRinging("Incoming call My Etisalat 2nd Non Cam United Arab Emirates Bixby text call"))
        assertFalse(KeeperLogic.looksRinging("00:12 My Etisalat 2nd Non Cam End call Speaker Mute Keypad"))
    }

    @Test fun countsSeparateRingsInTenMinutes() {
        val k = KeeperLogic.Counter()
        assertEquals(1, k.add("Sara", 0))
        assertEquals(1, k.add("Sara", 5_000)) // same ring (update, then "missed")
        assertEquals(2, k.add("Sara", 60_000))
        assertEquals(1, k.add("Mum", 70_000)) // each person counts alone
        assertEquals(3, k.add("sara", 120_000))
        assertEquals(1, k.add("Sara", 120_000 + 11 * 60_000L)) // the old ones left the window
    }

    @Test fun aLongRingIsOneCall() {
        // The phone test of 12 Dec: ring reports every 1.5 s for 30 s, "missed", a pause, the next call.
        val k = KeeperLogic.Counter()
        var t = 0L
        while (t <= 30_000) { assertEquals(1, k.add("Sara", t)); t += 1_500 }
        assertEquals(1, k.add("Sara", 31_000, missed = true))
        assertEquals(2, k.add("Sara", 41_000))
        t = 41_000; while (t <= 72_000) { assertEquals(2, k.add("Sara", t)); t += 1_500 }
        assertEquals(2, k.add("Sara", 73_000, missed = true))
        assertEquals(3, k.add("Sara", 80_000))
        // A call only seen as "missed" notices (screen never seen) still counts each one.
        val m = KeeperLogic.Counter()
        assertEquals(1, m.add("Mum", 0, missed = true)); assertEquals(2, m.add("Mum", 50_000, missed = true))
        // imo: one "incoming" notice, "missed" 45 s later = one call.
        val i = KeeperLogic.Counter()
        assertEquals(1, i.add("Mum", 0)); assertEquals(1, i.add("Mum", 45_000, missed = true))
    }

    @Test fun findsTheAnswerButton() {
        assertTrue(KeeperLogic.isAnswerAction("Answer")); assertTrue(KeeperLogic.isAnswerAction("ACCEPT"))
        assertTrue(KeeperLogic.isAnswerAction("Answer as audio"))
        assertFalse(KeeperLogic.isAnswerAction("Decline")); assertFalse(KeeperLogic.isAnswerAction("Reject"))
        assertFalse(KeeperLogic.isAnswerAction("Reply"))
    }

    @Test fun readsTheBrainsTurn() {
        val t = KeeperLogic.parseTurn("```json\n{\"say\": \"ठीक है\", \"intent\": \"Emergency\", \"message\": \"Mother is unwell\"}\n```")
        assertEquals("emergency", t.intent); assertEquals("ठीक है", t.say); assertEquals("Mother is unwell", t.message)
        assertEquals("talk", KeeperLogic.parseTurn("{\"say\":\"हाँ\",\"intent\":\"dance\"}").intent)
        assertEquals("kya woh theek hain", KeeperLogic.parseTurn("{\"heard\":\"kya woh theek hain\",\"say\":\"जी हाँ\",\"intent\":\"talk\"}").heard)
        assertEquals(KeeperLogic.Turn("just words", "talk", ""), KeeperLogic.parseTurn("just words"))
    }

    @Test fun parsesPeopleAndCommands() {
        assertEquals(listOf(KeeperLogic.Person("Sara", "सारा जी"), KeeperLogic.Person("Mum", "Mum")), KeeperLogic.people("Sara=सारा जी and Mum"))
        assertEquals(KeeperLogic.Cmd.Watch("Sara and Mum"), KeeperLogic.parseCommand("Answer calls from Sara and Mum"))
        assertEquals(KeeperLogic.Cmd.Off, KeeperLogic.parseCommand("stop answering calls"))
        assertEquals(KeeperLogic.Cmd.Status, KeeperLogic.parseCommand("call keeper"))
        assertEquals(KeeperLogic.Cmd.Messages, KeeperLogic.parseCommand("call messages"))
        assertNull(KeeperLogic.parseCommand("call Sara"))
        assertTrue(KeeperLogic.greeting("सारा जी").startsWith("अस्सलाम-ओ-अलैकुम सारा जी"))
    }

    @Test fun speaksInRomanLettersWhenNoHindiVoice() {
        assertEquals("Mam", KeeperLogic.roman("मैम"))
        assertEquals("Ammaa", KeeperLogic.roman("अम्मा"))
        assertEquals("Saaraa ji", KeeperLogic.roman("सारा जी"))
        assertEquals("Mum", KeeperLogic.roman("Mum"))
        assertEquals("Namaste", KeeperLogic.roman("नमस्ते"))
        val r = KeeperLogic.Lines("मैम", roman = true)
        assertTrue(r.greeting.startsWith("Assalam-o-Alaikum Mam. Main Rex ka assistant XARVIS"))
        assertTrue(r.greeting.none { it in '\u0900'..'\u097F' })
        assertTrue(KeeperLogic.Lines("मैम", roman = false).greeting.contains("मैम"))
        assertTrue(KeeperLogic.systemPrompt("Sara", "मैम", roman = true).contains("Roman letters"))
        assertTrue(KeeperLogic.systemPrompt("Sara", "मैम", roman = true).contains("\"Mam\""))
    }

    @Test fun picksFastModelsForACall() {
        val models = listOf("gemini-2.5-pro", "gemini-2.5-flash", "gemini-2.5-flash-preview-tts", "gemini-2.0-flash",
            "gemini-2.5-flash-lite", "gemini-2.0-flash-exp-image-generation", "gemini-2.5-flash-native-audio-dialog", "gemma-3-27b-it")
        assertEquals(listOf("gemini-2.5-flash", "gemini-2.0-flash", "gemini-2.5-flash-lite"), KeeperLogic.callModels(models, null))
        // 3.x flash comes after 2.x: its thinking can't be switched off.
        assertEquals(listOf("gemini-2.5-flash", "gemini-2.5-flash-lite", "gemini-3.6-flash"),
            KeeperLogic.callModels(listOf("gemini-3.6-flash", "gemini-2.5-flash", "gemini-2.5-flash-lite"), null))
        assertEquals(listOf<Short>(150, -50), KeeperLogic.halve(shortArrayOf(100, 200, -100, 0, 7)).toList())
        assertEquals("gemini-2.5-flash-lite", KeeperLogic.callModels(models, "gemini-2.5-flash-lite").first())
        assertEquals("gemini-2.5-flash", KeeperLogic.callModels(listOf("gemini-2.5-pro"), null).first()) // nothing fast listed: defaults
    }

    /** A voice-like test sound: a [hz] pulse train (rich in harmonics, like a voice) for [ms]. */
    private fun voice(hz: Double, rate: Int, ms: Int): ShortArray = ShortArray(rate * ms / 1000) { i ->
        val t = i.toDouble() / rate
        var v = 0.0
        for (h in 1..8) v += kotlin.math.sin(2 * Math.PI * hz * h * t) / h
        (v * 6000).toInt().coerceIn(-32000, 32000).toShort()
    }

    private fun wavOf(pcm: ShortArray, rate: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        fun i32(v: Int) { out.write(v and 0xff); out.write(v shr 8 and 0xff); out.write(v shr 16 and 0xff); out.write(v shr 24 and 0xff) }
        fun i16(v: Int) { out.write(v and 0xff); out.write(v shr 8 and 0xff) }
        out.write("RIFF".toByteArray()); i32(36 + pcm.size * 2); out.write("WAVEfmt ".toByteArray())
        i32(16); i16(1); i16(1); i32(rate); i32(rate * 2); i16(2); i16(16)
        out.write("data".toByteArray()); i32(pcm.size * 2); pcm.forEach { i16(it.toInt()) }
        return out.toByteArray()
    }

    @Test fun tellsADeepVoiceFromAHighOne() {
        val man = KeeperLogic.pitch(voice(115.0, 24_000, 800), 24_000)
        val woman = KeeperLogic.pitch(voice(215.0, 24_000, 800), 24_000)
        assertTrue("man $man", man in 105..125)
        assertTrue("woman $woman", woman in 200..230)
        assertEquals(0, KeeperLogic.pitch(ShortArray(24_000), 24_000)) // silence
        val (pcm, rate) = KeeperLogic.wavPcm(wavOf(voice(140.0, 22_050, 500), 22_050))!!
        assertEquals(22_050, rate)
        assertTrue(KeeperLogic.pitch(pcm, rate) in 130..150)
        assertNull(KeeperLogic.wavPcm(ByteArray(44)))
    }

    // A Samsung ringing screen as Hands lists it (12 Dec test; the caller's name swapped for a placeholder).
    private val ringing = """{"w":1080,"h":2316,"app":"Call","pkg":"com.samsung.android.incallui","els":[
        {"t":"Incoming call","c":true,"e":false,"p":false,"x":602,"y":162},
        {"t":"Sara","c":false,"e":false,"p":false,"x":539,"y":389},
        {"t":"Bixby text call","c":true,"e":false,"p":false,"x":540,"y":1658},
        {"t":"Answer, Drag right with two fingers to answer call.","c":true,"e":false,"p":false,"x":237,"y":1897},
        {"t":"Decline, Drag left with two fingers to decline call.","c":true,"e":false,"p":false,"x":845,"y":1897},
        {"t":"Send message","c":true,"e":false,"p":false,"x":540,"y":2264}]}"""

    @Test fun findsBixbyTextCallAndTheGreenCircle() {
        val els = KeeperLogic.elements(ringing)
        assertEquals(6, els.size)
        assertEquals(KeeperLogic.El("Bixby text call", true, false, 540, 1658), KeeperLogic.textCallButton(els))
        assertEquals(237, KeeperLogic.answerCircle(els)?.x)
        assertNull(KeeperLogic.replyBox(els))
        assertNull(KeeperLogic.textCallButton(KeeperLogic.elements("""{"els":[{"t":"Send message","c":true}]}""")))
        assertTrue(KeeperLogic.elements("not json").isEmpty())
        // After "Bixby text call" is pressed, its own circle in the middle picks the call up (12 Dec test 8).
        val bixby = KeeperLogic.elements("""{"els":[{"t":"Incoming call","c":true,"x":602,"y":162},
            {"t":"The call will be answered automatically to ask the reason for the call. You can ","c":false,"x":540,"y":1505},
            {"t":"Bixby text call, Drag right with two fingers to answer call.","c":true,"x":541,"y":1901},
            {"t":"Swipe to continue","c":false,"x":540,"y":2057}]}""")
        assertEquals(541, KeeperLogic.answerCircle(bixby)?.x)
        assertNull(KeeperLogic.textCallButton(bixby)) // not the plain button any more
        assertNull(KeeperLogic.answerCircle(KeeperLogic.elements("""{"els":[{"t":"Decline, Drag left with two fingers to decline call.","c":true}]}""")))
    }

    @Test fun readsTheCallersWordsOffTheTextCallScreen() {
        val parts = KeeperLogic.textGreeting("सारा जी")
        assertTrue(parts[0], parts[0].startsWith("Assalam-o-Alaikum Saaraa ji. Main XARVIS hoon"))
        assertTrue(parts.all { it.length <= 130 }) // short messages: a long one stayed in Bixby's box (12 Dec)
        val greeting = parts.joinToString(" ")
        val start = listOf(
            KeeperLogic.El("Voice call", true, false, 900, 160), KeeperLogic.El("00:03", false, false, 540, 160),
            KeeperLogic.El("Sara", false, false, 540, 300),
            KeeperLogic.El("Can't talk now. What's up?", true, false, 540, 1800),
            KeeperLogic.El("Enter message", true, true, 480, 2200), KeeperLogic.El("Send", true, false, 1000, 2200),
        )
        val seen = start.map { KeeperLogic.norm(it.t) }.toMutableSet()
        assertEquals(480, KeeperLogic.replyBox(start)?.x)
        assertEquals("Send", KeeperLogic.sendButton(start, KeeperLogic.replyBox(start)!!)?.t)
        // No "Send" label: the tappable thing right of the box on its row.
        val box = KeeperLogic.El("Enter message", true, true, 480, 2200)
        val icons = listOf(KeeperLogic.El("Voice call", true, false, 900, 160), box, KeeperLogic.El("Submit", true, false, 1000, 2210))
        assertEquals("Submit", KeeperLogic.sendButton(icons, box)?.t)
        assertEquals(1000, KeeperLogic.sendButton(listOf(box, KeeperLogic.El("", true, false, 1000, 2200, i = "btn_send")), box)?.x)
        assertTrue(KeeperLogic.stillInBox(box.copy(v = "Assalam-o-Alaikum Saaraa ji. Main XARVIS hoon, Rex ka assi"), greeting))
        assertFalse(KeeperLogic.stillInBox(box, greeting))
        assertTrue(KeeperLogic.callerLines(start, seen, emptyList()).isEmpty())
        val later = start + listOf(
            KeeperLogic.El("00:19", false, false, 540, 160), // the clock moved on
            KeeperLogic.El("Hi, I'm Bixby, an automated assistant answering for Rex.", false, false, 540, 600),
            KeeperLogic.El(greeting, false, false, 700, 800), // ours, shown back
            KeeperLogic.El("Main XARVIS hoon, Rex ka assistant.", false, false, 700, 900), // ours, a sentence a bubble
            KeeperLogic.El("Listening…", false, false, 540, 2000),
            KeeperLogic.El("Hello who is this rex co bolo call carry", true, false, 300, 1100),
        )
        assertEquals(listOf("Hello who is this rex co bolo call carry"), KeeperLogic.callerLines(later, seen, listOf(greeting)))
        // A word she says that XARVIS's text also has is still hers.
        assertEquals(listOf("Emergency!"), KeeperLogic.callerLines(start + KeeperLogic.El("Emergency!", false, false, 300, 1200), seen, listOf(greeting)))
        assertFalse(KeeperLogic.isOurs("Rex ko bata", listOf("Haan ji")))
        assertTrue(KeeperLogic.isOurs("rex abhi so rahe hain", listOf(greeting)))
        assertTrue(KeeperLogic.speakMs(greeting) in 10_000L..25_000L)
        // Without the internet (a phone call cuts the S22's data): an urgent word wakes Rex, else her words are the message.
        assertEquals("emergency", KeeperLogic.scriptedTurn("it's an emergency please", 1).intent)
        assertEquals("emergency", KeeperLogic.scriptedTurn("Hospital me hai", 2).intent)
        assertEquals("talk", KeeperLogic.scriptedTurn("ghar par sab theek hai", 1).intent)
        assertEquals(KeeperLogic.TEXT_BYE, KeeperLogic.scriptedTurn("bas itna hi", 2).say)
        assertEquals("message", KeeperLogic.scriptedTurn("bas itna hi", 2).intent)
        assertTrue(KeeperLogic.onlyHello("Hello?") && KeeperLogic.onlyHello("hello, Xarvis") && KeeperLogic.onlyHello("헬로") && KeeperLogic.onlyHello("Assalamualaikum"))
        assertFalse(KeeperLogic.onlyHello("hello Rex ko bolo call kare"))
        assertFalse(KeeperLogic.soundsUrgent("ghar par sab theek hai"))
        val prompt = KeeperLogic.textCallPrompt("Sara", "सारा जी")
        assertTrue(prompt.contains("English-only speech-to-text") && prompt.contains("If her words are missing or make no sense twice"))
        assertTrue(prompt.contains("Saaraa ji"))
    }

    @Test fun xarvisOwnLineTurnsSoundIntoTheCallAndHearsHerTurns() {
        // Samples ↔ the little-endian bytes the line carries.
        val pcm = shortArrayOf(0, 1, -1, 32767, -32768, 1234)
        assertTrue(pcm.contentEquals(KeeperLogic.pcmShorts(KeeperLogic.pcmBytes(pcm))))
        assertEquals(32768, KeeperLogic.peak(pcm))
        // A long answer goes into the call in parts small enough for one Binder call each, none lost, none empty.
        assertEquals(listOf(0 until 64_000, 64_000 until 128_000, 128_000 until 150_000), KeeperLogic.parts(150_000, 64_000))
        assertEquals(listOf(0 until 64_000), KeeperLogic.parts(64_000, 64_000))
        assertEquals(listOf(0 until 5), KeeperLogic.parts(5, 64_000))
        assertTrue(KeeperLogic.parts(0, 64_000).isEmpty())
        // Android's reports come gzipped from the helper and are read by filter: matches with context, gaps marked.
        val report = (1..20).joinToString("\n") { if (it == 5) "  Telephony Tx (0x10000)" else if (it == 15) "mixPort incall_music_uplink" else "line $it" }
        val packed = java.io.ByteArrayOutputStream().also { o -> java.util.zip.GZIPOutputStream(o).use { it.write(report.toByteArray()) } }.toByteArray()
        assertEquals(report, KeeperLogic.gunzip(packed))
        assertEquals("2 matching lines of 20:\nline 4\n  Telephony Tx (0x10000)\nline 6\n--\nline 14\nmixPort incall_music_uplink\nline 16\n",
            KeeperLogic.grep(report, "telephony tx|INCALL", around = 1))
        assertTrue(KeeperLogic.grep(report, "Tx (0x").contains("Telephony Tx")) // not a valid pattern: taken literally
        assertEquals("(no line matches \"voice_tx\" in 20 lines)", KeeperLogic.grep(report, "voice_tx"))
        assertEquals(report.take(10), KeeperLogic.grep(report, "", max = 10))
        // TextToSpeech's 24 kHz → the line's 16 kHz: two thirds as many samples, a steady tone keeps its level.
        val tone = ShortArray(24_000) { i -> (10_000 * Math.sin(2 * Math.PI * 300 * i / 24_000.0)).toInt().toShort() }
        val down = KeeperLogic.resample(tone, 24_000, 16_000)
        assertEquals(16_000, down.size)
        assertTrue(KeeperLogic.peak(down) in 9_000..10_001)
        assertEquals(16_000, KeeperLogic.resample(ShortArray(8_000) { 500 }, 8_000, 16_000).size)
        assertTrue(KeeperLogic.resample(ShortArray(8_000) { 500 }, 8_000, 16_000).all { it.toInt() == 500 })
        assertTrue(KeeperLogic.resample(tone, 16_000, 16_000).contentEquals(tone))
        assertEquals(0, KeeperLogic.resample(ShortArray(0), 24_000, 16_000).size)
        // A sound too high for 16 kHz (10 kHz, above its 8 kHz limit) mostly goes instead of folding back loud.
        val high = ShortArray(24_000) { i -> (10_000 * Math.sin(2 * Math.PI * 10_000 * i / 24_000.0)).toInt().toShort() }
        assertTrue(KeeperLogic.peak(KeeperLogic.resample(high, 24_000, 16_000)) < 6_000)
        // Her turn: speech, then 1.2 s of quiet → done; nothing for 8 s → done, not spoken; never past 15 s.
        val ear = KeeperLogic.Ear()
        assertFalse(ear.add(200, 100))
        assertFalse(ear.add(5_000, 100))
        repeat(11) { assertFalse(ear.add(300, 100)) }
        assertTrue(ear.add(300, 100))
        assertTrue(ear.spoke)
        assertEquals(5_000, ear.peak)
        val silent = KeeperLogic.Ear()
        var turns = 0
        while (!silent.add(150, 100)) turns++
        assertFalse(silent.spoke)
        assertEquals(79, turns) // 8 s
        val talker = KeeperLogic.Ear()
        var n = 0
        while (!talker.add(4_000, 100)) n++
        assertEquals(149, n) // 15 s at most
        // Her turns joined with short gaps for the brain.
        val joined = KeeperLogic.joinClips(listOf(ShortArray(10) { 7 }, ShortArray(5) { 9 }), 16_000, gapMs = 1)
        assertEquals(31, joined.size)
        assertEquals(7, joined[9].toInt()); assertEquals(0, joined[10].toInt()); assertEquals(9, joined[26].toInt())
        assertEquals(0, KeeperLogic.joinClips(emptyList(), 16_000).size)
        // Offline: thanks and "anything else?" once, then goodbye — her recording is judged after the call.
        val lines = KeeperLogic.Lines("सारा जी", roman = false)
        assertEquals("talk", KeeperLogic.lineScript(1, lines).intent)
        assertTrue(KeeperLogic.lineScript(1, lines).say.contains("कुछ और"))
        assertEquals("message", KeeperLogic.lineScript(2, lines).intent)
        assertEquals(lines.bye, KeeperLogic.lineScript(3, lines).say)
        assertEquals(KeeperLogic.TEXT_MORE, KeeperLogic.lineScript(1, KeeperLogic.Lines("सारा जी", roman = true)).say)
        val after = KeeperLogic.afterCallPrompt("Sara")
        assertTrue(after.contains("\"Sara\"") && after.contains("emergency|message") && after.contains("When in doubt"))
        assertEquals("emergency", KeeperLogic.parseTurn("{\"heard\":\"jaldi aao\",\"intent\":\"emergency\",\"message\":\"come quickly\"}").intent)
    }

    @Test
    fun dexStringsReadsTheStringTable() {
        // A minimal DEX: magic, the string table's size and offset in the header, two offsets, two strings.
        val dex = ByteArray(0x84)
        "dex\n035".toByteArray().copyInto(dex)
        fun put(at: Int, v: Int) { for (i in 0..3) dex[at + i] = (v shr (8 * i)).toByte() }
        put(56, 2); put(60, 0x70); put(0x70, 0x78); put(0x74, 0x7f)
        dex[0x78] = 5; "hello".toByteArray().copyInto(dex, 0x79) // a length byte, the text, a zero
        dex[0x7f] = 3; "abc".toByteArray().copyInto(dex, 0x80)
        assertEquals(listOf("hello", "abc"), KeeperLogic.dexStrings(dex))
        assertEquals(emptyList<String>(), KeeperLogic.dexStrings("not a dex file at all".toByteArray()))
        put(56, 1000) // a table that would run past the end
        assertEquals(emptyList<String>(), KeeperLogic.dexStrings(dex))
    }
}
