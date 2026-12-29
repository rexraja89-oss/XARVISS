package com.xarvis.ai.agent

import android.content.Context
import java.time.LocalDate

/** Rex's corrections to [Emotion]'s guesses. A cry for help is never switched off. */
class Mood(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("mood", Context.MODE_PRIVATE)

    fun of(message: String): Emotion.Tone {
        val t = Emotion.detect(message)
        if (t == Emotion.Tone.DISTRESS || t == Emotion.Tone.NEUTRAL) return t
        if (prefs.getBoolean("off", false) || prefs.getString("not_" + t.name, "") == LocalDate.now().toString()) return Emotion.Tone.NEUTRAL
        return t
    }

    fun correct(c: Emotion.Correction): String = when (c) {
        is Emotion.Correction.Wrong -> {
            if (c.tone != Emotion.Tone.DISTRESS) prefs.edit().putString("not_" + c.tone.name, LocalDate.now().toString()).apply()
            "Okay, my mistake if I made it sound that way. I won't assume it again today."
        }
        Emotion.Correction.Off -> {
            prefs.edit().putBoolean("off", true).apply()
            "Okay, I won't guess your mood any more. I still react when you ask for help in an emergency. Say \"guess how I feel again\" to switch it back on."
        }
        Emotion.Correction.On -> {
            prefs.edit().clear().apply()
            "Okay. It's only a guess from your words, so tell me when it's wrong."
        }
    }
}
