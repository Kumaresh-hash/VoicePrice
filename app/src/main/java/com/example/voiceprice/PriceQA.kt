package com.example.voiceprice

import android.database.sqlite.SQLiteDatabase
import java.util.Locale

object PriceQA {
    private fun clean(s: String) =
        s.lowercase().replace(Regex("[^a-z0-9. ]"), " ").replace(Regex("\\s+"), " ").trim()
    private fun fmt(d: Double) =
        if (d == Math.floor(d)) d.toLong().toString() else String.format(Locale.US, "%.2f", d)

    fun answer(dbPath: String, question: String): String {
        val db = SQLiteDatabase.openDatabase(dbPath, null, SQLiteDatabase.OPEN_READONLY)
        db.use {
            val table = db.rawQuery("SELECT name FROM sqlite_master WHERE type='table' " +
                "AND name NOT LIKE 'sqlite_%' AND name NOT LIKE 'android_%' LIMIT 1", null)
                .use { c -> if (c.moveToFirst()) c.getString(0) else null } ?: return "No data loaded."

            var pCol: String? = null
            var nCol: String? = null
            db.rawQuery("PRAGMA table_info(\"$table\")", null).use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(1)
                    val real = c.getString(2).equals("REAL", true)
                    if (real && pCol == null) pCol = name
                    if (!real && nCol == null) nCol = name
                }
            }
            val price = pCol ?: return "I could not find a price column."
            val name = nCol ?: return "I could not find a product column."

            val rows = mutableListOf<Pair<String, Double>>()
            db.rawQuery("SELECT \"$name\", \"$price\" FROM \"$table\" " +
                "WHERE \"$name\" IS NOT NULL AND \"$price\" IS NOT NULL", null).use { c ->
                while (c.moveToNext()) rows.add(c.getString(0) to c.getDouble(1))
            }
            if (rows.isEmpty()) return "The file has no products."

            val q = clean(question)
            fun has(p: String) = Regex("\\b($p)\\b").containsMatchIn(q)
            fun list(r: List<Pair<String, Double>>) =
                r.take(10).joinToString(", ") { "${it.first} ${fmt(it.second)}" } +
                    if (r.size > 10) " and ${r.size - 10} more" else ""

            val num = Regex("(\\d+(\\.\\d+)?)").find(q)?.value?.toDoubleOrNull()
            if (num != null && has("under|below|less than|cheaper than")) {
                val r = rows.filter { it.second < num }
                return if (r.isEmpty()) "No product is below ${fmt(num)}." else "${r.size} products: ${list(r)}."
            }
            if (num != null && has("above|over|more than|greater than|costlier than")) {
                val r = rows.filter { it.second > num }
                return if (r.isEmpty()) "No product is above ${fmt(num)}." else "${r.size} products: ${list(r)}."
            }

            val matches = rows.filter {
                val n = clean(it.first)
                n.isNotEmpty() && Regex("\\b" + Regex.escape(n) + "\\b").containsMatchIn(q)
            }
            if (matches.isNotEmpty() && !has("highest|lowest|cheapest|average|total|how many")) {
                return matches.joinToString(", ") { "${it.first} costs ${fmt(it.second)}" } + "."
            }

            return when {
                has("highest|costliest|most expensive|maximum|max|biggest|largest") ->
                    rows.maxByOrNull { it.second }!!.let { "${it.first} is the highest at ${fmt(it.second)}." }
                has("lowest|cheapest|least expensive|minimum|min|smallest") ->
                    rows.minByOrNull { it.second }!!.let { "${it.first} is the lowest at ${fmt(it.second)}." }
                has("average|avg|mean") -> "The average price is ${fmt(rows.map { it.second }.average())}."
                has("total|sum") -> "The total price is ${fmt(rows.sumOf { it.second })}."
                has("how many|count|number of") -> "There are ${rows.size} products."
                has("list|all|every|show|read") -> list(rows) + "."
                else -> "Sorry, I did not understand. Try: price of ${rows[0].first}, cheapest product, or products under 100."
            }
        }
    }
}
