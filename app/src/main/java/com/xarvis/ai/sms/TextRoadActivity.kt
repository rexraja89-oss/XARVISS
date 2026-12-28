package com.xarvis.ai.sms

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import com.xarvis.ai.hands.HandsBridge

/** ☰ → 📱 My devices → ✉ Text commands: Rex's other number and the secret word he types in himself. */
class TextRoadActivity : Activity() {
    private val cyan = Color.rgb(0, 229, 255)
    private val muted = Color.rgb(160, 174, 192)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(24), dp(20), dp(32)) }
        col.addView(text("✉ Text commands", 24f, cyan))
        col.addView(text("Text this phone from your other number and XARVIS does the job, even without internet. It needs only a phone signal.", 14f, muted))
        if (!HandsBridge.builtIn) {
            col.addView(text("This phone can't see its messages yet, so set this up on the S22. From here you only send the texts.", 16f, Color.WHITE).pad(16))
        } else {
            col.addView(text("Your other number, with the country code (or its name, if it's saved in this phone's contacts)", 13f, cyan).pad(20))
            val mine = box(TextRoad.number(this), "+971 5X XXX XXXX", InputType.TYPE_CLASS_TEXT)
            col.addView(mine)
            col.addView(text("Secret word (at least 5 letters or numbers)", 13f, cyan).pad(20))
            val word = box("", if (TextRoad.isSet(this)) "saved; type a new one to change it" else "only you know it",
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
            col.addView(word)
            val on = Switch(this).apply {
                text = "Listen for my text commands"; textSize = 16f; setTextColor(Color.WHITE)
                isChecked = TextRoad.isOn(this@TextRoadActivity); setPadding(0, dp(16), 0, dp(8))
            }
            col.addView(on)
            val status = text(status(), 14f, Color.WHITE).pad(12)
            col.addView(Button(this).apply {
                text = "💾 Save"; isAllCaps = false
                setOnClickListener {
                    val w = word.text.toString().trim()
                    val bad = when {
                        w.isNotEmpty() -> TextCommands.wordProblem(w)
                        on.isChecked && !TextRoad.isSet(this@TextRoadActivity) -> "Choose a secret word first."
                        else -> null
                    } ?: if (on.isChecked && mine.text.isBlank()) "Enter your other number first." else null
                    if (bad == null) {
                        TextRoad.save(this@TextRoadActivity, on.isChecked, mine.text.toString(), w)
                        word.setText("")
                    }
                    status.text = bad ?: ("Saved. " + status())
                }
            })
            col.addView(status)
        }
        col.addView(text(
            "Write XARVIS, your secret word, then the job:\n\n" +
                "XARVIS yourword wifi on\nXARVIS yourword where are you\nXARVIS yourword battery\nXARVIS yourword ring\nXARVIS yourword stop ringing\nXARVIS yourword remind me to call home at 6 pm",
            15f, Color.WHITE,
        ).pad(20))
        col.addView(text(
            "• It answers by text, at most ${TextCommands.REPLIES_A_DAY} a day. Your carrier may charge for each text, on both phones.\n" +
                "• After ${TextCommands.WRONG_WORDS_A_DAY} wrong words in a day it stops listening until tomorrow.\n" +
                "• Your secret word stays readable in both phones' messages: delete those texts now and then.\n" +
                "• It never does anything with money, passwords, codes or unlocking.",
            13f, muted,
        ).pad(16))
        setContentView(ScrollView(this).apply { setBackgroundColor(Color.BLACK); addView(col) })
    }

    private fun status(): String {
        val c = TextRoad.count(this)
        return when {
            !HandsBridge.isRunning() -> "⚠ XARVIS Hands is off, so messages can't be seen. Switch it on first."
            !TextRoad.isOn(this) -> "Off."
            c.blocked -> "Paused until tomorrow: too many wrong words."
            else -> "On. Answers sent today: ${c.replies} of ${TextCommands.REPLIES_A_DAY}."
        }
    }

    private fun box(value: String, hintText: String, type: Int) = EditText(this).apply {
        inputType = type; setText(value); hint = hintText; setTextColor(Color.WHITE); setHintTextColor(muted)
    }
    private fun text(t: String, size: Float, color: Int) = TextView(this).apply { text = t; textSize = size; setTextColor(color) }
    private fun TextView.pad(top: Int) = apply { setPadding(0, dp(top), 0, 0) }
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}
