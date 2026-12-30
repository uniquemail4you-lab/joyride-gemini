package inc.`fun`.joyride.skydive.jarvis

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Locale
import java.util.UUID
import java.net.URLEncoder
import java.net.URLDecoder
import kotlin.math.*

/**
 * Zero-network, deterministic computation & developer utilities (Claude Code-inspired)
 * so JARVIS never hallucinates math, conversions, hashes, regex matches, JSON formatting, or dates.
 */
internal object LocalComputeTools {

    /** Safe recursive-descent math parser supporting + - * / ^ % parentheses and standard functions. */
    fun evaluateMath(expression: String): Double {
        val clean = expression.replace(",", "").replace("×", "*").replace("÷", "/").trim()
        require(clean.isNotEmpty() && clean.length <= 256) { "Expression must be 1..256 chars" }
        var pos = 0

        fun skipWs() { while (pos < clean.length && clean[pos].isWhitespace()) pos++ }
        fun eat(ch: Char): Boolean {
            skipWs()
            if (pos < clean.length && clean[pos] == ch) { pos++; return true }
            return false
        }

        lateinit var parseExpr: () -> Double
        lateinit var parseTerm: () -> Double
        lateinit var parsePower: () -> Double
        lateinit var parseUnary: () -> Double
        lateinit var parsePrimary: () -> Double

        parseExpr = {
            var x = parseTerm()
            loop@ while (true) {
                when {
                    eat('+') -> x += parseTerm()
                    eat('-') -> x -= parseTerm()
                    else -> break@loop
                }
            }
            x
        }
        parseTerm = {
            var x = parsePower()
            loop@ while (true) {
                when {
                    eat('*') -> x *= parsePower()
                    eat('/') -> {
                        val d = parsePower()
                        require(d != 0.0) { "Division by zero" }
                        x /= d
                    }
                    eat('%') -> x %= parsePower()
                    else -> break@loop
                }
            }
            x
        }
        parsePower = {
            val base = parseUnary()
            if (eat('^')) base.pow(parsePower()) else base
        }
        parseUnary = {
            when {
                eat('+') -> parseUnary()
                eat('-') -> -parseUnary()
                else -> parsePrimary()
            }
        }
        parsePrimary = {
            skipWs()
            if (eat('(')) {
                val x = parseExpr()
                require(eat(')')) { "Missing closing ')'" }
                x
            } else if (pos < clean.length && (clean[pos].isDigit() || clean[pos] == '.')) {
                val start = pos
                while (pos < clean.length && (clean[pos].isDigit() || clean[pos] == '.')) pos++
                clean.substring(start, pos).toDouble()
            } else if (pos < clean.length && clean[pos].isLetter()) {
                val start = pos
                while (pos < clean.length && clean[pos].isLetter()) pos++
                val fn = clean.substring(start, pos).lowercase(Locale.ROOT)
                when (fn) {
                    "pi" -> PI
                    "e" -> E
                    else -> {
                        require(eat('(')) { "Expected '(' after function $fn" }
                        val arg = parseExpr()
                        require(eat(')')) { "Expected ')' after $fn argument" }
                        when (fn) {
                            "sqrt" -> sqrt(arg)
                            "abs" -> abs(arg)
                            "sin" -> sin(Math.toRadians(arg))
                            "cos" -> cos(Math.toRadians(arg))
                            "tan" -> tan(Math.toRadians(arg))
                            "ln" -> ln(arg)
                            "log" -> log10(arg)
                            "floor" -> floor(arg)
                            "ceil" -> ceil(arg)
                            "round" -> round(arg)
                            else -> throw IllegalArgumentException("Unknown function: $fn")
                        }
                    }
                }
            } else {
                throw IllegalArgumentException("Unexpected char at position $pos")
            }
        }

        val result = parseExpr()
        skipWs()
        require(pos == clean.length) { "Unexpected trailing input at position $pos" }
        require(result.isFinite()) { "Result is not finite" }
        return result
    }

    fun convertUnit(value: Double, fromRaw: String, toRaw: String): Double {
        val from = fromRaw.trim().lowercase(Locale.ROOT)
        val to = toRaw.trim().lowercase(Locale.ROOT)
        if (from == to) return value

        // Temperature
        val tempUnits = setOf("c", "celsius", "f", "fahrenheit", "k", "kelvin")
        if (from in tempUnits && to in tempUnits) {
            val c = when (from) {
                "c", "celsius" -> value
                "f", "fahrenheit" -> (value - 32.0) * 5.0 / 9.0
                else -> value - 273.15
            }
            return when (to) {
                "c", "celsius" -> c
                "f", "fahrenheit" -> c * 9.0 / 5.0 + 32.0
                else -> c + 273.15
            }
        }

        val length = mapOf("mm" to 0.001, "cm" to 0.01, "m" to 1.0, "km" to 1000.0, "in" to 0.0254, "ft" to 0.3048, "yd" to 0.9144, "mi" to 1609.344)
        if (from in length && to in length) return value * length.getValue(from) / length.getValue(to)

        val weight = mapOf("mg" to 0.001, "g" to 1.0, "kg" to 1000.0, "oz" to 28.349523125, "lb" to 453.59237, "ton" to 1_000_000.0)
        if (from in weight && to in weight) return value * weight.getValue(from) / weight.getValue(to)

        val data = mapOf("b" to 1.0, "kb" to 1024.0, "mb" to 1024.0.pow(2), "gb" to 1024.0.pow(3), "tb" to 1024.0.pow(4))
        if (from in data && to in data) return value * data.getValue(from) / data.getValue(to)

        val speed = mapOf("ms" to 1.0, "kmh" to 1.0 / 3.6, "mph" to 0.44704)
        if (from in speed && to in speed) return value * speed.getValue(from) / speed.getValue(to)

        throw IllegalArgumentException("Unsupported conversion: $from → $to")
    }

    fun textTool(op: String, input: String, extra: String = ""): JSONObject {
        val result = JSONObject().put("op", op)
        when (op.lowercase(Locale.ROOT)) {
            "sha256" -> {
                val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
                result.put("output", digest.joinToString("") { "%02x".format(it) })
            }
            "base64_encode" -> result.put("output", Base64.getEncoder().encodeToString(input.toByteArray(Charsets.UTF_8)))
            "base64_decode" -> result.put("output", String(Base64.getDecoder().decode(input.trim()), Charsets.UTF_8))
            "url_encode" -> result.put("output", URLEncoder.encode(input, "UTF-8"))
            "url_decode" -> result.put("output", URLDecoder.decode(input, "UTF-8"))
            "uuid" -> result.put("output", UUID.randomUUID().toString())
            "word_count" -> {
                val words = input.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
                result.put("words", words.size).put("chars", input.length).put("lines", input.lines().size)
            }
            "json_pretty" -> result.put("output", JSONObject(input).toString(2))
            "regex_find" -> {
                require(extra.isNotBlank() && extra.length <= 160) { "Pattern required (max 160 chars)" }
                val matches = JSONArray()
                Regex(extra).findAll(input.take(50_000)).take(50).forEach { matches.put(it.value) }
                result.put("count", matches.length()).put("matches", matches)
            }
            "date_diff_days" -> {
                val a = LocalDate.parse(input.trim())
                val b = LocalDate.parse(extra.trim())
                result.put("days", Duration.between(a.atStartOfDay(), b.atStartOfDay()).toDays())
            }
            "time_in_zone" -> {
                val zone = ZoneId.of(extra.ifBlank { "Asia/Kolkata" })
                val now = ZonedDateTime.now(zone)
                result.put("zone", zone.id).put("formatted", now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss z")))
            }
            "add_days" -> {
                val base = if (input.isBlank()) LocalDate.now() else LocalDate.parse(input.trim())
                val days = extra.toLong()
                result.put("date", base.plusDays(days).toString()).put("day_of_week", base.plusDays(days).dayOfWeek.name)
            }
            "now" -> {
                val z = ZonedDateTime.now()
                result.put("iso", LocalDateTime.now().toString()).put("zone", z.zone.id).put("day_of_week", z.dayOfWeek.name)
            }
            else -> throw IllegalArgumentException("Unknown text/dev op: $op")
        }
        return result
    }
}
