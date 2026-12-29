package com.xarvis.ai

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.xarvis.ai.memory.MemoryEntry
import com.xarvis.ai.memory.MemorySync
import com.xarvis.ai.memory.Related
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

/** ☰ → 🧠 Brain → What I remember: every fact XARVIS keeps, to read, correct, forget, add and take a copy of. */
class MemoryActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val book: MemorySync get() = (application as XarvisApp).core.memoryBook
    private lateinit var count: TextView
    private lateinit var list: LinearLayout
    private lateinit var search: EditText
    private var entries: List<MemoryEntry> = emptyList()

    private val teal = Color.parseColor("#0B6E8C")
    private val grey = Color.parseColor("#5F6B73")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = dp(16)
        count = label("", grey, 14f)
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        search = EditText(this).apply {
            hint = "Search what I remember"
            setSingleLine()
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable?) = render()
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            })
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            addView(TextView(this@MemoryActivity).apply { text = "🧠 What I remember"; textSize = 24f; setTextColor(teal) })
            addView(count)
            addView(button("＋ Tell me something to remember") { ask("Remember this", "") { new -> work { book.remember(new) } } })
            addView(search)
            addView(list)
            addView(label("A fact you forget here is also forgotten on your linked phone, the next time the two compare memories.", grey, 13f))
            addView(button("📤 Take a copy (share as text)") { share() })
            addView(button("🗑 Forget everything") { forgetEverything() })
        }
        setContentView(ScrollView(this).apply { addView(col) })
    }

    override fun onResume() {
        super.onResume()
        work { }
    }

    /** Does [job], then shows what is really stored now. */
    private fun work(job: suspend () -> Unit) {
        scope.launch {
            runCatching { withContext(Dispatchers.IO) { job() } }.onFailure { toast("That didn't work: ${it.message ?: it.javaClass.simpleName}") }
            entries = runCatching { withContext(Dispatchers.IO) { book.entries() } }.getOrDefault(emptyList())
            render()
        }
    }

    private fun render() {
        list.removeAllViews()
        count.text = if (entries.isEmpty()) "Nothing yet. Say \"remember my car is white\", or add it here." else "${entries.size} things you told me"
        val want = Related.words(search.text.toString())
        val typed = search.text.toString().trim()
        entries.forEachIndexed { i, e ->
            if (typed.isNotEmpty() && !e.content.contains(typed, true) && (want.isEmpty() || Related.words(e.content).none { it in want })) return@forEachIndexed
            list.addView(label("${i + 1}. ${e.content}", Color.BLACK, 16f).apply { setPadding(0, dp(14), 0, 0) })
            list.addView(label(DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(e.timestamp)), grey, 12f))
            list.addView(LinearLayout(this).apply {
                addView(button("✎ Correct") { ask("Correct this", e.content) { new -> work { if (!book.correct(e.content, new)) error("not changed") } } })
                addView(button("Forget") {
                    AlertDialog.Builder(this@MemoryActivity).setMessage("Forget this?\n\n${e.content}")
                        .setPositiveButton("Forget") { _, _ -> work { if (!book.forget(e.content)) error("it is still there") } }
                        .setNegativeButton("Keep", null).show()
                })
            })
        }
    }

    private fun ask(title: String, now: String, save: (String) -> Unit) {
        val box = EditText(this).apply {
            setText(now)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        }
        AlertDialog.Builder(this).setTitle(title).setView(box)
            .setPositiveButton("Save") { _, _ -> box.text.toString().trim().takeIf { it.isNotEmpty() && it != now }?.let(save) }
            .setNegativeButton("Cancel", null).show()
    }

    private fun share() {
        if (entries.isEmpty()) return toast("There's nothing to copy yet.")
        val day = DateFormat.getDateInstance(DateFormat.MEDIUM)
        val text = "What XARVIS remembers (${day.format(Date())})\n\n" +
            entries.mapIndexed { i, e -> "${i + 1}. ${e.content} (${day.format(Date(e.timestamp))})" }.joinToString("\n")
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), "Where should the copy go?"))
    }

    private fun forgetEverything() {
        if (entries.isEmpty()) return toast("There's nothing to forget.")
        AlertDialog.Builder(this).setTitle("Forget all ${entries.size} things?")
            .setMessage("They are deleted on this phone and on your linked phone, and can't be brought back. Your chats and your health record stay.")
            .setPositiveButton("Forget everything") { _, _ -> work { book.forgetEverything() } }
            .setNegativeButton("Keep them", null).show()
    }

    private fun label(t: String, color: Int, size: Float) = TextView(this).apply {
        text = t; textSize = size; setTextColor(color); setTypeface(null, Typeface.NORMAL); setPadding(0, dp(4), 0, dp(2))
    }

    private fun button(t: String, onClick: () -> Unit) = Button(this).apply { text = t; isAllCaps = false; setOnClickListener { onClick() } }

    private fun toast(t: String) = android.widget.Toast.makeText(this, t, android.widget.Toast.LENGTH_LONG).show()

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
