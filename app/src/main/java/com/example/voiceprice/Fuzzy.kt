package com.example.voiceprice

/** Close-name matching by spelling and by sound (English and Tamil script). */
object Fuzzy {
    private val tamil = mapOf('க' to "k", 'ங' to "n", 'ச' to "s", 'ஜ' to "s", 'ஞ' to "n", 'ட' to "t", 'ண' to "n",
        'த' to "t", 'ந' to "n", 'ன' to "n", 'ப' to "p", 'ம' to "m", 'ர' to "r", 'ற' to "r", 'ல' to "l", 'ள' to "l",
        'ழ' to "l", 'வ' to "v", 'ஷ' to "s", 'ஸ' to "s")

    private fun sound(s: String): String {
        var x = s.lowercase().replace("ph", "p").replace("sh", "s").replace("ch", "s").replace(Regex("c(?=[eiy])"), "s")
        x = x.map { c ->
            tamil[c] ?: when (c) {
                'c', 'g', 'q' -> "k"
                'd' -> "t"
                'b', 'f' -> "p"
                'j', 'z' -> "s"
                'w' -> "v"
                in 'a'..'z' -> if (c in "aeiouhy") "" else c.toString()
                in '0'..'9' -> c.toString()
                else -> ""
            }
        }.joinToString("")
        return x.replace(Regex("(.)\\1+"), "$1")
    }

    fun sameSound(a: String, b: String) = a.equals(b, true) || sound(a).let { it.length >= 2 && it == sound(b) }

    /** Every product named in one sentence, in the order spoken. */
    fun mentioned(q: String, rows: List<Pair<String, Double>>): List<Pair<String, Double>> {
        val w = q.split(" ", ",").filter { it.isNotBlank() }
        val out = mutableListOf<Pair<String, Double>>()
        var i = 0
        while (i < w.size) {
            var used = 1
            for (n in 4 downTo 1) {
                if (i + n > w.size) continue
                val part = w.subList(i, i + n).joinToString(" ")
                val hit = rows.firstOrNull { it.first.trim().equals(part, true) }
                    ?: rows.firstOrNull { sameSound(it.first.trim(), part) }
                if (hit != null) { out.add(hit); used = n; break }
            }
            i += used
        }
        return out.distinct()
    }

    private fun similarity(a: String, b: String): Double {
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1)
            cur[0] = i
            for (j in 1..b.length)
                cur[j] = minOf(cur[j - 1] + 1, prev[j] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            prev = cur
        }
        return 1.0 - prev[b.length].toDouble() / maxOf(a.length, b.length, 1)
    }

    /** 0..1: how close a name is to the query, by spelling and by sound. */
    fun score(query: String, name: String): Double {
        val q = query.lowercase().trim(); val n = name.lowercase().trim()
        if (q.length < 2 || n.isEmpty()) return 0.0
        val words = n.split(" ")
        var s = similarity(q, n)
        if (words.any { similarity(q, it) >= 0.75 }) s = maxOf(s, 0.75)
        val qs = sound(q)
        if (qs.length >= 2 && (sound(n) == qs || words.any { sound(it) == qs })) s = maxOf(s, 0.85)
        return s
    }

    fun matches(query: String, rows: List<Pair<String, Double>>): List<Pair<String, Double>> {
        val q = query.lowercase().trim()
        if (q.length < 2) return emptyList()
        val qs = sound(q)
        return rows.map { r ->
            val n = r.first.lowercase().trim()
            val words = n.split(" ")
            var score = similarity(q, n)
            if (q.length >= 3 && n.contains(q)) score = maxOf(score, 0.8)
            if (words.any { similarity(q, it) >= 0.75 }) score = maxOf(score, 0.75)
            if (qs.length >= 2 && (sound(n) == qs || words.any { sound(it) == qs })) score = maxOf(score, 0.85)
            r to score
        }.filter { it.second >= 0.6 }.sortedByDescending { it.second }.take(5).map { it.first }
    }
}
