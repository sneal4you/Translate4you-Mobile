// Translating a message without breaking its formatting. No Android or Discord dependencies.
// Keep in step with the desktop version (Translate4you on PC: core.ts).
package com.github.sneal4you.translate4you

import java.net.URLEncoder
import java.util.regex.Pattern

class TranslatedLine(val text: String, val letters: Int, val source: String?)

/** Runs the translation of each line, possibly several at once, returning the results in the same order. */
typealias LineRunner = (List<() -> TranslatedLine>) -> List<TranslatedLine>

// Code blocks and spoiler marks split the text and stay where they are.
private val cuts = pattern("""```[\s\S]*?```|\|\|""")

// A quote, heading, list or small text mark at the start of a line.
private val linePrefix = pattern("""^[ \t]*(?:(?:>>>|>|-#|#{1,3}|[-*]|\d+\.)(?:[ \t]+|$))*""")
private val sentences = pattern("""[^.!?。！？]*[.!?。！？]+\s*|[^.!?。！？]+""")
private val marker = pattern("""@x(\d+)""", ignoreCase = true)
private val doubleSpaces = pattern(""" {2,}""")

// The request goes in the address: above this the service answers with an error.
private const val MAX_QUERY = 12_000
private const val HARD_CUT = 1000

fun encodedLength(text: String): Int = URLEncoder.encode(text, "UTF-8").length

private fun fits(text: String) = encodedLength(text) <= MAX_QUERY

/** Splits by sentences a text too long for a single request. */
internal fun splitForRequest(text: String): List<String> {
    if (fits(text)) return listOf(text)
    val parts = ArrayList<String>()
    var current = ""
    for (sentence in sentences.values(text)) {
        val pieces = ArrayList<String>()
        if (fits(sentence)) {
            pieces.add(sentence)
        } else {
            var start = 0
            while (start < sentence.length) {
                var end = minOf(start + HARD_CUT, sentence.length)
                if (end < sentence.length && Character.isHighSurrogate(sentence[end - 1])) end--
                pieces.add(sentence.substring(start, end))
                start = end
            }
        }
        for (piece in pieces) {
            if (current.isNotEmpty() && !fits(current + piece)) {
                parts.add(current)
                current = ""
            }
            current += piece
        }
    }
    if (current.isNotEmpty()) parts.add(current)
    return parts
}

/** The text between matches of [regex] at even positions and the matches themselves at odd ones. */
private fun splitKeeping(regex: Pattern, text: String): List<String> {
    val parts = ArrayList<String>()
    var last = 0
    val matcher = regex.matcher(text)
    while (matcher.find()) {
        parts.add(text.substring(last, matcher.start()))
        parts.add(matcher.group())
        last = matcher.end()
    }
    parts.add(text.substring(last))
    return parts
}

/** Applies [translate] to the text inside [value], leaving the surrounding spaces alone. */
private fun keepSpacing(value: String, translate: (String) -> String): String {
    val body = value.trim()
    if (countLetters(body) == 0) return value
    val start = value.indexOf(body)
    return value.substring(0, start) + translate(body) + value.substring(start + body.length)
}

/** Translates a whole sentence with markers in place of the protected elements, so it isn't chopped up. */
private fun translateBody(body: String, translate: (String) -> String): String {
    if (!marker.containsMatchIn(body)) {
        val tokens = ArrayList<String>()
        val withMarkers = inlineTokens.replaceEach(body) {
            tokens.add(it.group())
            " @x${tokens.size - 1} "
        }
        val marked = doubleSpaces.replaceAll(withMarkers, " ").trim()
        if (tokens.isEmpty()) return translate(body)
        val result = translate(marked)
        val returned = ArrayList<Int>()
        val found = marker.matcher(result)
        while (found.find()) returned.add(found.group(1).toIntOrNull() ?: -1)
        if (returned.size == tokens.size && returned.toHashSet().size == tokens.size && returned.all { it >= 0 && it < tokens.size }) {
            return marker.replaceEach(result) { tokens[it.group(1).toInt()] }
        }
    }
    // The service lost a marker: translate what lies between the elements instead.
    return splitKeeping(inlineTokens, body)
        .mapIndexed { index, part -> if (index % 2 == 1) part else keepSpacing(part, translate) }
        .joinToString("")
}

private fun translateLine(line: String, source: String, target: String, request: Requester): TranslatedLine {
    val start = linePrefix.matcher(line)
    val prefix = if (start.find()) start.group() else ""
    val rest = line.substring(prefix.length)
    if (countLetters(inlineTokens.replaceAll(rest, "")) == 0) return TranslatedLine(line, 0, null)
    var longest = 0
    var detected: String? = null
    val translate = { body: String ->
        val results = splitForRequest(body).map { request.request(it.trim(), source, target) }
        val letters = countLetters(body)
        if (letters > longest) {
            longest = letters
            detected = results[0].source
        }
        results.joinToString(" ") { it.text }
    }
    val translated = keepSpacing(rest) { translateBody(it, translate) }
    return TranslatedLine(prefix + translated, longest, detected)
}

/**
 * Translates line by line (services sometimes join them), respecting quotes, lists, code and spoilers.
 * The detected language is that of the part with the most letters.
 */
fun translateProtected(
    text: String,
    source: String,
    target: String,
    request: Requester,
    runner: LineRunner = { tasks -> tasks.map { it() } },
): Translation {
    val segments = splitKeeping(cuts, text)
    val tasks = ArrayList<() -> TranslatedLine>()
    var index = 0
    while (index < segments.size) {
        for (line in segments[index].split("\n")) tasks.add { translateLine(line, source, target, request) }
        index += 2
    }
    val results = runner(tasks)
    var next = 0
    val out = StringBuilder()
    segments.forEachIndexed { index, segment ->
        if (index % 2 == 1) {
            out.append(segment)
        } else {
            val lines = segment.split("\n").size
            out.append(results.subList(next, next + lines).joinToString("\n") { it.text })
            next += lines
        }
    }
    var longest = 0
    var detected: String? = null
    for (line in results) {
        if (line.letters > longest) {
            longest = line.letters
            detected = line.source
        }
    }
    return Translation(out.toString(), detected)
}
