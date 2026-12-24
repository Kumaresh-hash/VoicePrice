package com.example.voiceprice

import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.util.Locale

/** Add / update / delete products in the same SQLite file the Excel data was loaded into. */
object ProductRepo {
    /** True when spoken language is Tamil: use the Tamil item name column if the file has one. */
    @Volatile var tamilNames = false

    private class Info(val table: String, val name: String, val price: String, val alt: String? = null)

    fun fmt(d: Double) =
        if (d == Math.floor(d)) d.toLong().toString() else String.format(Locale.US, "%.2f", d)

    private fun info(db: SQLiteDatabase): Info? {
        val existing = db.rawQuery(
            "SELECT name FROM sqlite_master WHERE type='table' " +
                "AND name NOT LIKE 'sqlite_%' AND name NOT LIKE 'android_%' LIMIT 1", null
        ).use { if (it.moveToFirst()) it.getString(0) else null }
        val table: String = existing ?: run {
            db.execSQL("CREATE TABLE \"Products\" (\"Product\" TEXT, \"Price\" REAL)")
            "Products"
        }
        fun columns() = db.rawQuery("PRAGMA table_info(\"$table\")", null).use { c ->
            buildList { while (c.moveToNext()) add(c.getString(1) to c.getString(2).equals("REAL", true)) }
        }
        var cols = columns()
        // price per Unit = Latest Amount / Latest Qty, worked out once when the file is loaded
        val qty = cols.firstOrNull { it.second && it.first.contains("qty", true) }?.first
        val amount = cols.firstOrNull { it.second && it.first.contains("amount", true) }?.first
        if (qty != null && amount != null && cols.none { it.first.equals("Price_Per_Unit", true) }) {
            db.execSQL("ALTER TABLE \"$table\" ADD COLUMN \"Price_Per_Unit\" REAL")
            db.execSQL("UPDATE \"$table\" SET \"Price_Per_Unit\" = round(\"$amount\" * 1.0 / \"$qty\", 2) WHERE \"$qty\" > 0")
            cols = columns()
        }
        val pp = cols.firstOrNull { it.first.equals("Price_Per_Unit", true) }?.first
            ?: cols.firstOrNull { it.second && Regex("price|rate|mrp", RegexOption.IGNORE_CASE).containsMatchIn(it.first) }?.first
            ?: cols.firstOrNull { it.second }?.first
        val english = cols.firstOrNull { !it.second && it.first.contains("english", true) }?.first
        val local = cols.firstOrNull { !it.second && Regex("^(item|product|name)", RegexOption.IGNORE_CASE).containsMatchIn(it.first) }?.first
        val nn = (if (tamilNames) local ?: english else english ?: local) ?: cols.firstOrNull { !it.second }?.first
        if (pp == null || nn == null) return null
        val have = db.rawQuery("PRAGMA table_info(\"$table\")", null).use { c ->
            buildList { while (c.moveToNext()) add(c.getString(1).lowercase()) }
        }
        for ((col, type) in EXTRA) if (col.lowercase() !in have) db.execSQL("ALTER TABLE \"$table\" ADD COLUMN \"$col\" $type")
        return Info(table, nn, pp, listOfNotNull(english, local).firstOrNull { it != nn })
    }

    private inline fun <T> withDb(f: File, block: (SQLiteDatabase, Info) -> T): T {
        val db = SQLiteDatabase.openOrCreateDatabase(f, null)
        try {
            val i = info(db) ?: throw IllegalStateException("Could not find product and price columns in the file")
            return block(db, i)
        } finally {
            db.close()
        }
    }

    private fun rowsOf(db: SQLiteDatabase, i: Info): List<Pair<String, Double>> {
        val out = mutableListOf<Pair<String, Double>>()
        db.rawQuery(
            "SELECT \"${i.name}\", \"${i.price}\" FROM \"${i.table}\" " +
                "WHERE \"${i.name}\" IS NOT NULL AND \"${i.price}\" IS NOT NULL", null
        ).use { c -> while (c.moveToNext()) out.add(c.getString(0) to c.getDouble(1)) }
        return out
    }

    fun extraNames() = EXTRA.map { it.first }

    class GridData(val headers: List<String>, val rows: List<List<String>>, val hits: Int, val nameIdx: Int)

    private val EXTRA = listOf("Mfg_Date" to "TEXT", "Expiry_Date" to "TEXT", "Batch_No" to "TEXT", "Available_Qty" to "REAL", "Retail_Price" to "REAL")

    /** Name, price, mfg date, expiry date, batch no, quantity. */
    /**
     * Every column of the table for the grid. With a query, matches come first (exact, then contains; then
     * any word; then close spellings and sounds), checked against both English and Tamil names.
     */
    fun details(f: File, query: String = ""): GridData = withDb(f) { db, i ->
        db.rawQuery("SELECT * FROM \"${i.table}\" WHERE \"${i.name}\" IS NOT NULL", null).use { c ->
            val headers = c.columnNames.toList()
            val nameIdx = headers.indexOf(i.name)
            val altIdx = i.alt?.let { headers.indexOf(it) } ?: -1
            val rows = buildList<List<String>> {
                while (c.moveToNext()) add(List(c.columnCount) { k ->
                    if (c.getType(k) == android.database.Cursor.FIELD_TYPE_FLOAT) {
                        val n = c.getDouble(k)
                        if (headers[k].contains("date", true) && n in 30000.0..80000.0)
                            java.text.SimpleDateFormat("dd-MM-yyyy", Locale.US).format(java.util.Date((n.toLong() - 25569) * 86400000L))
                        else fmt(n)
                    } else c.getString(k) ?: ""
                })
            }
            val q = query.trim().lowercase()
            if (q.isEmpty()) GridData(headers, rows, 0, nameIdx)
            else {
                fun names(r: List<String>) = listOf(r[nameIdx], if (altIdx >= 0) r[altIdx] else "").map { it.lowercase() }
                var hits = rows.filter { r -> names(r).any { it.contains(q) } }
                    .sortedBy { r -> if (names(r).any { it == q }) 0 else 1 }
                if (hits.isEmpty()) {
                    val words = q.split(" ").filter { it.length >= 2 }
                    hits = rows.map { r -> r to words.count { w -> names(r).any { it.contains(w) } } }
                        .filter { it.second > 0 }.sortedByDescending { it.second }.map { it.first }
                }
                if (hits.isEmpty()) hits = rows.map { r -> r to names(r).maxOf { Fuzzy.score(q, it) } }
                    .filter { it.second >= 0.6 }.sortedByDescending { it.second }.map { it.first }
                GridData(headers, hits + rows.filter { it !in hits }, hits.size, nameIdx)
            }
        }
    }

    /** values: mfg, expiry, batch, quantity. With keepBlank, empty entries leave the old value. */
    fun setDetails(f: File, name: String, values: List<String>, keepBlank: Boolean) = withDb(f) { db, i ->
        EXTRA.forEachIndexed { k, (col, type) ->
            val v = values[k].trim()
            if (!(keepBlank && v.isEmpty())) db.execSQL(
                "UPDATE \"${i.table}\" SET \"$col\" = ? WHERE lower(\"${i.name}\") = lower(?)",
                arrayOf<Any?>(if (type == "REAL") v.toDoubleOrNull() else v.ifEmpty { null }, name))
        }
    }

    fun all(f: File) = withDb(f) { db, i -> rowsOf(db, i) }

    /** Exact match (ignoring case). With fuzzy=true, also accepts a single "contains" match. */
    fun find(f: File, name: String, fuzzy: Boolean): Pair<String, Double>? = withDb(f) { db, i ->
        val rows = rowsOf(db, i)
        val q = name.trim().lowercase()
        val exact = rows.firstOrNull { it.first.trim().lowercase() == q }
        if (exact != null) exact
        else if (fuzzy && q.length >= 3) {
            val c = rows.filter {
                val n = it.first.trim().lowercase()
                (n.length >= 3 && q.contains(n)) || n.contains(q)
            }
            if (c.size == 1) c[0] else null
        } else null
    }

    fun add(f: File, name: String, price: Double) = withDb(f) { db, i ->
        db.execSQL(
            "INSERT INTO \"${i.table}\" (\"${i.name}\", \"${i.price}\") VALUES (?, ?)",
            arrayOf<Any>(name, price)
        )
    }

    fun updatePrice(f: File, name: String, price: Double) = withDb(f) { db, i ->
        db.execSQL(
            "UPDATE \"${i.table}\" SET \"${i.price}\" = ? WHERE lower(\"${i.name}\") = lower(?)",
            arrayOf<Any>(price, name)
        )
    }

    fun delete(f: File, name: String) = withDb(f) { db, i ->
        db.execSQL(
            "DELETE FROM \"${i.table}\" WHERE lower(\"${i.name}\") = lower(?)",
            arrayOf<Any>(name)
        )
    }
}
