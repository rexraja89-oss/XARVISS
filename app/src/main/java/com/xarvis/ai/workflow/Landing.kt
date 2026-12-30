package com.xarvis.ai.workflow

import java.util.Calendar

/**
 * Honest results (Rex, 29 Dec 2026): "Opening Calculator." used to be said as soon as Android took the order, and
 * Android takes it even when nothing opens. Now XARVIS looks at which app is in front and says what it saw: it's open,
 * something else is there, or it can't see. Pure (LandingTest); WorkflowEngine and ScreenHost do the looking.
 */
object Landing {
    /** The app in front: its name, and its package where Hands tells it (the Hands app on the G-Tab gives the name only). */
    data class Front(val name: String, val pkg: String = "", val own: Boolean = false)

    enum class Arrival { THERE, ELSEWHERE, UNSEEN }

    data class Landed(val arrival: Arrival, val front: Front? = null)

    /** An app that was asked for: any of its packages, or (when only a name can be seen) any of its names. */
    class Wanted(private val packages: List<String>, private val names: List<String>) {
        fun isIt(f: Front): Boolean =
            if (f.pkg.isNotBlank()) f.pkg in packages
            else names.any { it.isNotBlank() && it.trim().equals(f.name.trim(), ignoreCase = true) }
    }

    /**
     * Looks until the app is there or [waitMs] are over. What counts is the last look: a screen that shows nothing
     * readable is UNSEEN, never a guess. [look] gives null when it can't see. It looks often at first, because most apps
     * are there within half a second; [settle] is a wait before the first look, for when the app that was in front
     * before could pass for the new one.
     */
    suspend fun watch(
        waitMs: Long = WAIT_MS,
        settle: Long = QUICK_MS,
        now: () -> Long = System::currentTimeMillis,
        pause: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
        look: suspend () -> Front?,
        isIt: (Front) -> Boolean,
    ): Landed {
        val began = now()
        val until = began + waitMs
        pause(settle)
        while (true) {
            val f = look()?.takeIf { it.name.isNotBlank() || it.pkg.isNotBlank() }
            if (f != null && isIt(f)) return Landed(Arrival.THERE, f)
            if (now() >= until) return Landed(if (f == null) Arrival.UNSEEN else Arrival.ELSEWHERE, f)
            pause(if (now() - began < QUICK_FOR_MS) QUICK_MS else POLL_MS)
        }
    }

    /** The same verdict when Hands did the watching: [last] is what it saw at the end, null when it couldn't see. */
    fun of(last: Front?, isIt: (Front) -> Boolean): Landed {
        val f = last?.takeIf { it.name.isNotBlank() || it.pkg.isNotBlank() }
        return Landed(if (f == null) Arrival.UNSEEN else if (isIt(f)) Arrival.THERE else Arrival.ELSEWHERE, f)
    }

    /**
     * Does [steps] one after the other and stops at the first that failed. After an app that nobody saw opening
     * ([opens]) nothing more is done either: the next step could land in the wrong app.
     */
    suspend fun <S> inOrder(steps: List<S>, opens: (S) -> Boolean, act: suspend (S) -> StepResult): List<StepResult> {
        val results = mutableListOf<StepResult>()
        for ((i, step) in steps.withIndex()) {
            val result = act(step)
            results += result
            if (!result.success) break
            if (result.unseen && opens(step) && i < steps.lastIndex) {
                results += StepResult(false, "So I didn't do the rest.")
                break
            }
        }
        return results
    }

    /** What to tell Rex after trying to open [label]; [there] is the sentence for when it really is in front. */
    fun report(label: String, landed: Landed, canSee: Boolean, there: String = "$label is open."): StepResult = when (landed.arrival) {
        Arrival.THERE -> StepResult(true, there)
        Arrival.ELSEWHERE -> StepResult(
            false,
            "I tried to open $label, but it didn't come up: " +
                (if (landed.front?.own == true) "XARVIS is still" else "${landed.front?.name?.ifBlank { null } ?: "another app"} is") + " in front.",
        )
        Arrival.UNSEEN -> StepResult(
            true,
            "I asked Android to open $label, but I couldn't check that it opened: " +
                (if (canSee) "I couldn't read the screen." else "XARVIS Hands is off, so I can't see the screen."),
            unseen = true,
        )
    }

    // ---- Alarms ----

    /** When [hour]:[minute] comes next after [now]. */
    fun nextAt(hour: Int, minute: Int, now: Long): Long = Calendar.getInstance().run {
        timeInMillis = now
        set(Calendar.HOUR_OF_DAY, hour); set(Calendar.MINUTE, minute); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        if (timeInMillis <= now) add(Calendar.DAY_OF_MONTH, 1)
        timeInMillis
    }

    /**
     * Android only tells which alarm rings next ([next], null: none). Ours is that one: THERE. None, or a later one: it
     * wasn't set. An earlier one hides ours: UNSEEN.
     */
    fun alarm(wanted: Long, next: Long?): Arrival = when {
        next == null || next > wanted + 60_000L -> Arrival.ELSEWHERE
        next > wanted - 60_000L -> Arrival.THERE
        else -> Arrival.UNSEEN
    }

    const val WAIT_MS = 6_000L
    const val POLL_MS = 300L
    const val QUICK_MS = 40L
    private const val QUICK_FOR_MS = 1_500L
}
