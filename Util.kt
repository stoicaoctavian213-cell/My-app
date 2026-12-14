package com.apple.siri.clean

import kotlin.math.pow

fun cyr(s: String): Boolean = s.any { it in 'а'..'я' || it in 'А'..'Я' || it == 'ё' || it == 'Ё' }

object Fuzzy {
    fun norm(s: String) = s.lowercase().replace('ё', 'е').trim()

    private fun stem(w: String): String = when {
        w.length > 5 -> w.dropLast(2)
        w.length > 3 -> w.dropLast(1)
        else -> w
    }

    /** "маме" -> "Мама", "Ивану" -> "Иван Петров": сравнение по основам слов. */
    fun matches(query: String, candidate: String): Boolean {
        val c = norm(candidate)
        val words = norm(query).split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return false
        return words.all { c.contains(stem(it)) }
    }
}

/** Числа словами -> цифры («двадцать пять минут» -> «25 минут», «twenty five» -> «25»). */
object Digits {
    private val units = mapOf(
        "ноль" to 0, "один" to 1, "одну" to 1, "одна" to 1, "одно" to 1, "два" to 2, "две" to 2, "три" to 3, "четыре" to 4,
        "пять" to 5, "шесть" to 6, "семь" to 7, "восемь" to 8, "девять" to 9,
        "zero" to 0, "one" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5, "six" to 6, "seven" to 7, "eight" to 8, "nine" to 9
    )
    private val teens = mapOf(
        "десять" to 10, "одиннадцать" to 11, "двенадцать" to 12, "тринадцать" to 13, "четырнадцать" to 14, "пятнадцать" to 15,
        "шестнадцать" to 16, "семнадцать" to 17, "восемнадцать" to 18, "девятнадцать" to 19,
        "ten" to 10, "eleven" to 11, "twelve" to 12, "thirteen" to 13, "fourteen" to 14, "fifteen" to 15,
        "sixteen" to 16, "seventeen" to 17, "eighteen" to 18, "nineteen" to 19
    )
    private val tens = mapOf(
        "двадцать" to 20, "тридцать" to 30, "сорок" to 40, "пятьдесят" to 50, "шестьдесят" to 60, "семьдесят" to 70,
        "восемьдесят" to 80, "девяносто" to 90,
        "twenty" to 20, "thirty" to 30, "forty" to 40, "fifty" to 50, "sixty" to 60, "seventy" to 70, "eighty" to 80, "ninety" to 90
    )
    private val tok = Regex("\\p{L}+|\\d+|[^\\p{L}\\d]+")

    private fun unit(w: String?) = if (w == null) null else units[w]
    private fun small(w: String?) = if (w == null) null else (units[w] ?: teens[w] ?: tens[w])

    fun convert(s: String): String {
        val parts = tok.findAll(s).map { it.value }.toList()
        val out = StringBuilder()
        var i = 0
        fun word(k: Int) = parts.getOrNull(k)?.lowercase()
        fun gap(k: Int) = parts.getOrNull(k)?.let { it.isNotEmpty() && it.all { c -> c == ' ' || c == '-' } } == true
        while (i < parts.size) {
            val w = parts[i].lowercase()
            if (w == "полтора" || w == "полторы") { out.append("1.5"); i++; continue }
            val v = if (w == "сто" || w == "hundred") 100 else small(w)
            if (v == null) { out.append(parts[i]); i++; continue }
            var total: Int = v
            var j = i + 1
            if (v == 100) {
                if (gap(j) && word(j + 1) in tens) {
                    total += tens[word(j + 1)]!!; j += 2
                    if (gap(j) && unit(word(j + 1)) != null) { total += unit(word(j + 1))!!; j += 2 }
                } else if (gap(j) && (word(j + 1) in teens || (word(j + 1) in units && word(j + 1) != "ноль"))) {
                    total += small(word(j + 1))!!; j += 2
                }
            } else if (v >= 20) {
                if (gap(j) && unit(word(j + 1)).let { it != null && it > 0 }) { total += unit(word(j + 1))!!; j += 2 }
            }
            out.append(total)
            i = j
        }
        return out.toString()
    }
}

/** Небольшой калькулятор: + - * / ^ скобки и проценты. */
object Calc {
    private val triggers = listOf("сколько будет", "посчитай", "вычисли", "рассчитай", "calculate", "compute", "what is", "what's", "сколько")

    fun tryEval(q: String): String? {
        var l = Digits.convert(q.lowercase()).replace('×', '*').replace('÷', '/').replace('−', '-')
        val trig = triggers.any { l.contains(it) }
        val pct = Regex("(\\d+(?:[.,]\\d+)?)\\s*(?:процент\\w*|%)\\s*(?:от|of)\\s*(\\d+(?:[.,]\\d+)?)").find(l)
        if (pct != null) {
            val a = pct.groupValues[1].replace(',', '.').toDouble()
            val b = pct.groupValues[2].replace(',', '.').toDouble()
            return fmt(a * b / 100.0)
        }
        l = l.replace(Regex("(умножить|умножь|помножить)\\s*(на)?"), "*")
            .replace(Regex("(разделить|поделить|делить|раздели|подели)\\s*(на)?"), "/")
            .replace(Regex("\\b(times|multiplied by)\\b"), "*")
            .replace(Regex("\\b(divided by|over)\\b"), "/")
            .replace(Regex("(?<!\\p{L})(плюс|plus)(?!\\p{L})"), "+")
            .replace(Regex("(?<!\\p{L})(минус|minus)(?!\\p{L})"), "-")
            .replace(Regex("(в степени|power of|to the power)"), "^")
            .replace(Regex("(?<=\\d)\\s*[xх]\\s*(?=\\d)"), "*")
        val cleaned = l.replace(Regex("[^0-9+\\-*/^().,%]"), "")
            .replace(',', '.')
        if (!cleaned.any { it.isDigit() }) return null
        val hasOp = cleaned.any { it in "+*/^%" } || Regex("\\d-\\d").containsMatchIn(cleaned)
        if (!hasOp) return null
        val pureMath = Regex("^[\\d\\s+\\-*/^().,%xх×÷=]+$").matches(q.trim())
        if (!trig && !pureMath) return null
        return try {
            val p = Parser(cleaned.trimEnd('=', '.', '+', '-', '*', '/', '^'))
            val v = p.parse()
            if (v.isNaN() || v.isInfinite()) null else fmt(v)
        } catch (e: Exception) { null }
    }

    private fun fmt(v: Double): String {
        val r = Math.round(v * 1_000_000.0) / 1_000_000.0
        return if (r == Math.floor(r) && Math.abs(r) < 1e15) r.toLong().toString() else r.toString()
    }

    private class Parser(val s: String) {
        var i = 0
        fun parse(): Double { val v = expr(); if (i != s.length) throw IllegalStateException(); return v }
        fun expr(): Double {
            var v = term()
            while (i < s.length && (s[i] == '+' || s[i] == '-')) { val op = s[i++]; val r = term(); v = if (op == '+') v + r else v - r }
            return v
        }
        fun term(): Double {
            var v = pow()
            while (i < s.length && (s[i] == '*' || s[i] == '/')) {
                val op = s[i++]; val r = pow()
                v = if (op == '*') v * r else v / r
            }
            return v
        }
        fun pow(): Double {
            val b = unary()
            if (i < s.length && s[i] == '^') { i++; return b.pow(pow()) }
            return b
        }
        fun unary(): Double {
            if (i < s.length && s[i] == '-') { i++; return -unary() }
            if (i < s.length && s[i] == '+') { i++; return unary() }
            return postfix()
        }
        fun postfix(): Double {
            var v = primary()
            while (i < s.length && s[i] == '%') { i++; v /= 100.0 }
            return v
        }
        fun primary(): Double {
            if (i < s.length && s[i] == '(') {
                i++; val v = expr()
                if (i < s.length && s[i] == ')') i++
                return v
            }
            val st = i
            while (i < s.length && (s[i].isDigit() || s[i] == '.')) i++
            if (st == i) throw IllegalStateException()
            return s.substring(st, i).toDouble()
        }
    }
}
