package com.skianime.app.data

import kotlin.math.max
import kotlin.math.min

internal fun jsUnescape(raw: String): String {
    val out = StringBuilder(raw.length)
    var i = 0
    while (i < raw.length) {
        val c = raw[i]
        if (c != '\\' || i + 1 >= raw.length) {
            out.append(c)
            i++
            continue
        }
        when (val next = raw[i + 1]) {
            'u' -> {
                val hex = raw.substring(i + 2, min(raw.length, i + 6))
                val code = hex.toIntOrNull(16)
                if (code != null && hex.length == 4) {
                    out.append(code.toChar())
                    i += 6
                } else {
                    out.append(c)
                    i++
                }
            }

            'n' -> {
                out.append('\n')
                i += 2
            }

            'r' -> {
                out.append('\r')
                i += 2
            }

            't' -> {
                out.append('\t')
                i += 2
            }

            'b' -> {
                out.append('\b')
                i += 2
            }

            'f' -> {
                out.append('\u000C')
                i += 2
            }

            else -> {
                out.append(next)
                i += 2
            }
        }
    }
    return out.toString()
}

internal fun jsonCalls(html: String): List<String> =
    JSON_CALL.findAll(html).map { jsUnescape(it.groupValues[1]) }.toList()

internal fun decodeEntities(value: String): String =
    value.replace("&quot;", "\"")
        .replace("&#039;", "'")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&nbsp;", " ")
        .replace(Regex("""&#(\d+);""")) { match ->
            match.groupValues[1].toIntOrNull()?.toChar()?.toString() ?: match.value
        }
        .replace("&amp;", "&")

internal fun stripTags(value: String): String =
    value.replace(TAG, " ").replace(WHITESPACE, " ").trim()

internal fun normalizeTitle(value: String): String =
    value.lowercase()
        .replace("&", " and ")
        .replace(Regex("""[^\p{L}\p{N}]+"""), " ")
        .replace(WHITESPACE, " ")
        .trim()

internal fun titleScore(a: String, b: String): Double {
    val left = normalizeTitle(a)
    val right = normalizeTitle(b)
    if (left.isEmpty() || right.isEmpty()) return 0.0
    if (left == right) return 1.0

    val distance = levenshtein(left, right)
    val similarity = 1.0 - distance.toDouble() / max(left.length, right.length)
    val containment = if (left.contains(right) || right.contains(left)) {
        min(left.length, right.length).toDouble() / max(left.length, right.length)
    } else {
        0.0
    }
    return max(similarity, containment * 0.92)
}

internal fun bestTitleScore(titles: List<String>, candidates: List<String>): Double {
    if (titles.isEmpty() || candidates.isEmpty()) return 0.0
    var best = 0.0
    for (title in titles) {
        for (candidate in candidates) {
            val score = titleScore(title, candidate)
            if (score > best) best = score
        }
    }
    return best
}

private fun levenshtein(a: String, b: String): Int {
    if (a.isEmpty()) return b.length
    if (b.isEmpty()) return a.length
    var previous = IntArray(b.length + 1) { it }
    var current = IntArray(b.length + 1)
    for (i in 1..a.length) {
        current[0] = i
        for (j in 1..b.length) {
            val cost = if (a[i - 1] == b[j - 1]) 0 else 1
            current[j] = minOf(
                previous[j] + 1,
                current[j - 1] + 1,
                previous[j - 1] + cost
            )
        }
        val swap = previous
        previous = current
        current = swap
    }
    return previous[b.length]
}

private val JSON_CALL = Regex(
    """JSON\.parse\('(.*?)'\)""",
    setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
)
private val TAG = Regex("""<[^>]+>""")
private val WHITESPACE = Regex("""\s+""")
