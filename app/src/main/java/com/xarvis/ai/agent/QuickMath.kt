package com.xarvis.ai.agent

import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.util.Locale

/** Sums, percentages and unit changes worked out on the phone: exact, and no brain to get them wrong. */
object QuickMath {
    private const val N = """(-?\d[\d,]*(?:\.\d+)?)"""
    private val ASK = Regex("""(?i)^(?:(?:hey |ok(?:ay)? )?(?:xarvis|jarvis)[, ]+)?(?:please )?(?:what(?:'s| is)|how much is|calculate|work out|solve|convert|how many)?\s*(.+?)\s*(?:=|equals)?\s*[?.!]*$""")
    private val PERCENT = Regex("""(?i)^$N ?(?:%|percent) (?:of|from) $N$""")
    private val CHANGE = Regex("""(?i)^$N ?(plus|minus|\+|-) ?$N ?(?:%|percent)$""")
    private val CONVERT = Regex("""(?i)^$N ?([a-z°²³ ]+?) (?:to|in|into|as) ([a-z°²³ ]+)$""")
    private val HOW_MANY = Regex("""(?i)^([a-z²³ ]+?) (?:(?:are |is )?(?:there )?in|is|are|make) $N ?([a-z²³ ]+)$""")
    private val OFF = Regex("""(?i)^$N ?(?:%|percent) (?:off|discount on|less than) $N$""")
    private val ROOT = Regex("""(?i)^(?:the )?(?:square )?root of $N$""")

    /** The answer in one line, or null when [message] isn't a plain sum or unit change. */
    fun answer(message: String): String? {
        val q = ASK.matchEntire(message.trim())?.groupValues?.get(1) ?: return null
        PERCENT.matchEntire(q)?.let { m ->
            val r = num(m, 1).multiply(num(m, 2)).divide(HUNDRED, MathContext.DECIMAL64)
            return "${show(num(m, 1))}% of ${show(num(m, 2))} is ${show(r)}."
        }
        OFF.matchEntire(q)?.let { m ->
            val cut = num(m, 1).multiply(num(m, 2)).divide(HUNDRED, MathContext.DECIMAL64)
            return "${show(num(m, 1))}% off ${show(num(m, 2))} is ${show(num(m, 2) - cut)} (you save ${show(cut)})."
        }
        ROOT.matchEntire(q)?.let { m ->
            val v = num(m, 1)
            if (v.signum() < 0) return "A negative number has no ordinary square root, sir."
            val r = BigDecimal(kotlin.math.sqrt(v.toDouble())).round(MathContext(12))
            val exact = r.multiply(r).compareTo(v) == 0
            return "The square root of ${show(v)} is ${if (exact) "" else "about "}${show(r)}."
        }
        CHANGE.matchEntire(q)?.let { m ->
            val part = num(m, 1).multiply(num(m, 3)).divide(HUNDRED, MathContext.DECIMAL64)
            val plus = m.groupValues[2] == "+" || m.groupValues[2].equals("plus", true)
            return "${show(num(m, 1))} ${if (plus) "plus" else "minus"} ${show(num(m, 3))}% is ${show(if (plus) num(m, 1) + part else num(m, 1) - part)}."
        }
        CONVERT.matchEntire(q)?.let { m -> convert(num(m, 1), m.groupValues[2], m.groupValues[3])?.let { return it } }
        HOW_MANY.matchEntire(q)?.let { m -> convert(num(m, 2), m.groupValues[3], m.groupValues[1])?.let { return it } }
        return sum(q)
    }

    private val HUNDRED = BigDecimal(100)
    private fun num(m: MatchResult, i: Int) = BigDecimal(m.groupValues[i].replace(",", ""))

    /** Up to 4 decimals, no trailing zeros, thousands with commas. */
    private fun show(v: BigDecimal): String {
        val r = (if (v.abs() < BigDecimal.ONE && v.signum() != 0) v.round(MathContext(4)) else v.setScale(4, RoundingMode.HALF_UP)).stripTrailingZeros()
        return String.format(Locale.US, "%,.${maxOf(0, r.scale())}f", r)
    }

    // ---- units ----

    private class U(val kind: String, val factor: Double, val name: String)

    private val UNITS: Map<String, U> = buildMap {
        fun unit(kind: String, factor: Double, name: String, vararg words: String) = words.forEach { put(it, U(kind, factor, name)) }
        unit("length", 0.001, "mm", "mm", "millimetre", "millimetres", "millimeter", "millimeters")
        unit("length", 0.01, "cm", "cm", "centimetre", "centimetres", "centimeter", "centimeters")
        unit("length", 1.0, "m", "m", "metre", "metres", "meter", "meters", "mtr")
        unit("length", 1000.0, "km", "km", "kms", "kilometre", "kilometres", "kilometer", "kilometers")
        unit("length", 0.0254, "inches", "inch", "inches")
        unit("length", 0.3048, "feet", "ft", "foot", "feet")
        unit("length", 0.9144, "yards", "yard", "yards")
        unit("length", 1609.344, "miles", "mile", "miles")
        unit("weight", 0.001, "g", "g", "gram", "grams")
        unit("weight", 1.0, "kg", "kg", "kgs", "kilo", "kilos", "kilogram", "kilograms")
        unit("weight", 1000.0, "tonnes", "tonne", "tonnes", "metric ton", "metric tons")
        unit("weight", 0.45359237, "pounds", "lb", "lbs", "pound", "pounds")
        unit("weight", 0.028349523125, "ounces", "oz", "ounce", "ounces")
        unit("area", 1.0, "m²", "sqm", "sq m", "m²", "m2", "square metre", "square metres", "square meter", "square meters")
        unit("area", 0.09290304, "sq ft", "sqft", "sq ft", "ft²", "ft2", "square foot", "square feet")
        unit("volume", 0.001, "ml", "ml", "millilitre", "millilitres", "milliliter", "milliliters")
        unit("volume", 1.0, "litres", "l", "litre", "litres", "liter", "liters", "ltr")
        unit("volume", 1000.0, "m³", "m³", "m3", "cubic metre", "cubic metres", "cubic meter", "cubic meters")
        unit("volume", 3.785411784, "US gallons", "gallon", "gallons", "us gallon", "us gallons")
        unit("pressure", 1.0, "bar", "bar", "bars")
        unit("pressure", 0.0689475729, "psi", "psi")
        unit("temperature", 0.0, "°C", "c", "°c", "celsius", "degrees celsius", "degree celsius", "centigrade")
        unit("temperature", 0.0, "°F", "f", "°f", "fahrenheit", "degrees fahrenheit", "degree fahrenheit")
    }

    private fun convert(v: BigDecimal, from: String, to: String): String? {
        val a = UNITS[from.trim().lowercase()] ?: return null
        val b = UNITS[to.trim().lowercase()] ?: return null
        if (a.kind != b.kind) return null
        val x = v.toDouble()
        val r = when {
            a.kind != "temperature" -> x * a.factor / b.factor
            a.name == b.name -> x
            b.name == "°F" -> x * 9 / 5 + 32
            else -> (x - 32) * 5 / 9
        }
        val digits = if (a.kind == "temperature") 1 else if (kotlin.math.abs(r) >= 100) 2 else 4
        val shown = if (kotlin.math.abs(r) < 1 && r != 0.0) BigDecimal(r).round(MathContext(4)) else BigDecimal(r).setScale(digits, RoundingMode.HALF_UP)
        return "${show(v)} ${a.name} is ${show(shown)} ${b.name}."
    }

    // ---- sums ----

    private val WORDS = listOf(
        """\bplus\b""" to "+", """\bminus\b""" to "-", """\b(?:times|multiplied by|into)\b""" to "*", """\b(?:divided by|over)\b""" to "/",
        """(?<=[\d)]) ?[x×] ?(?=[\d(-])""" to "*", "÷" to "/", """(?<=\d),(?=\d{3}(?:\D|$))""" to "", "−" to "-",
    )

    private fun sum(q: String): String? {
        var e = q.lowercase()
        for ((from, to) in WORDS) e = e.replace(Regex(from), to)
        e = e.replace(" ", "")
        if (!Regex("""[\d.+\-*/()]+""").matches(e) || !Regex("""\d[)]*[+\-*/]""").containsMatchIn(e)) return null
        if (Regex("""^\d{1,4}[-/]\d{1,2}[-/]\d{1,4}$""").matches(e)) return null // a date
        if (Regex("""^\+?\d[\d-]{7,}$""").matches(e) && e.count { it == '-' } >= 1 && ' ' !in q.trim()) return null // a phone number
        val p = Parser(e)
        val r = runCatching { p.expr().also { check(p.done) } }.getOrElse { return if (p.byZero) "You can't divide by zero, sir." else null }
        return "${q.trim()} = ${show(r)}"
    }

    private class Parser(val s: String) {
        var i = 0
        var byZero = false
        val done get() = i == s.length
        fun expr(): BigDecimal {
            var v = term()
            while (i < s.length && s[i] in "+-") v = if (s[i++] == '+') v + term() else v - term()
            return v
        }
        private fun term(): BigDecimal {
            var v = atom()
            while (i < s.length && s[i] in "*/") {
                if (s[i++] == '*') { v = v.multiply(atom(), MathContext.DECIMAL128); continue }
                val d = atom()
                if (d.signum() == 0) { byZero = true; error("by zero") }
                v = v.divide(d, MathContext.DECIMAL128)
            }
            return v
        }
        private fun atom(): BigDecimal {
            if (s[i] == '-') { i++; return atom().negate() }
            if (s[i] == '(') { i++; return expr().also { check(s[i++] == ')') } }
            val from = i
            while (i < s.length && (s[i].isDigit() || s[i] == '.')) i++
            return BigDecimal(s.substring(from, i))
        }
    }
}
