package com.example.voiceprice

import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.util.Locale

/** Add / update / delete products in the same SQLite file the Excel data was loaded into. */
object ProductRepo {
    private class Info(val table: String, val name: String, val price: String)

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
        var p: String? = null
        var n: String? = null
        db.rawQuery("PRAGMA table_info(\"$table\")", null).use { c ->
            while (c.moveToNext()) {
                val col = c.getString(1)
                val real = c.getString(2).equals("REAL", true)
                if (real && p == null) p = col
                if (!real && n == null) n = col
            }
        }
        val pp = p
        val nn = n
        return if (pp != null && nn != null) Info(table, nn, pp) else null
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
