package com.xarvis.ai

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.xarvis.ai.code.Repair
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** 🛠 Repair XARVIS (☰ → Control): say what's wrong, watch, release; or undo the last change. Plain views on purpose. */
class RepairActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val teal = Color.parseColor("#0B6E8C")
    private val grey = Color.parseColor("#5F6B73")
    private lateinit var log: LinearLayout
    private lateinit var step: TextView
    private lateinit var input: EditText
    private lateinit var go: Button
    private lateinit var stop: Button
    private lateinit var decide: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = dp(16)
        log = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        step = label("", grey, 14f)
        input = EditText(this).apply { minLines = 3; maxLines = 8 }
        go = button("🛠 Mend it") {
            val text = input.text.toString()
            if (Repair.state.value.asks.isNotBlank()) {
                if (text.isNotBlank()) { input.setText(""); Repair.reply(text.trim()) }
            } else {
                val why = Repair.start(this, text)
                if (why == null) input.setText("") else toast(why)
            }
        }
        stop = button("⏹ Stop") { Repair.stop() }
        decide = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(button("✅ Release it") { Repair.decide(true) })
            addView(button("✖ Don't") { Repair.decide(false) })
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            addView(label("🛠 Repair XARVIS", teal, 24f))
            addView(label("Tell me what's wrong: what you did, what you saw, which words were on the screen. I look for the cause, change my own code, and GitHub tests it. Nothing goes out before you tap Release.", grey, 14f))
            addView(log)
            addView(step)
            addView(decide)
            addView(input)
            addView(LinearLayout(this@RepairActivity).apply { orientation = LinearLayout.HORIZONTAL; addView(go); addView(stop) })
            addView(label("Did an update make things worse?", Color.BLACK, 16f, true).apply { setPadding(0, dp(28), 0, 0) })
            addView(label("Undo takes back the newest change and releases the older code as a new version. Your chats, keys and settings stay.", grey, 14f))
            addView(button("↩ Undo the last change") {
                AlertDialog.Builder(this@RepairActivity).setMessage("Take back the newest change to XARVIS?")
                    .setPositiveButton("Undo it") { _, _ -> scope.launch { toast(Repair.undo(this@RepairActivity)) } }
                    .setNegativeButton("Keep it", null).show()
            })
        }
        setContentView(ScrollView(this).apply { addView(col) })
        scope.launch { Repair.state.collect { show(it) } }
    }

    private fun show(s: Repair.State) {
        log.removeAllViews()
        s.lines.forEach { l -> log.addView(label(l, if (l.startsWith("You: ")) teal else Color.BLACK, 15f).apply { setTextIsSelectable(true) }) }
        step.text = if (s.step.isBlank()) "" else "… ${s.step}"
        decide.visibility = if (s.approve) android.view.View.VISIBLE else android.view.View.GONE
        stop.visibility = if (s.busy) android.view.View.VISIBLE else android.view.View.GONE
        val typing = !s.busy || s.asks.isNotBlank()
        go.visibility = if (typing) android.view.View.VISIBLE else android.view.View.GONE
        input.visibility = go.visibility
        go.text = if (s.asks.isNotBlank()) "Answer" else "🛠 Mend it"
        input.hint = if (s.asks.isNotBlank()) "Your answer" else "For example: when I open Reminders, XARVIS closes"
    }

    private fun label(t: String, color: Int, size: Float, bold: Boolean = false) = TextView(this).apply {
        text = t; textSize = size; setTextColor(color); if (bold) setTypeface(null, Typeface.BOLD); setPadding(0, dp(6), 0, dp(2))
    }

    private fun button(t: String, onClick: () -> Unit) = Button(this).apply { text = t; isAllCaps = false; setOnClickListener { onClick() } }
    private fun toast(t: String) = android.widget.Toast.makeText(this, t, android.widget.Toast.LENGTH_LONG).show()
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
