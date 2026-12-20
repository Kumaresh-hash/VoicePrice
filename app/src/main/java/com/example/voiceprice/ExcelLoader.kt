package com.example.voiceprice

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.util.zip.ZipInputStream

object ExcelLoader {

    fun load(input: InputStream, dbFile: File): String {
        val sheets = readXlsx(input)
        dbFile.delete()
        val db = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        val schema = StringBuilder()
        try {
            for ((sheetName, rows) in sheets) {
                if (rows.isEmpty()) continue
                val table = clean(sheetName)
                val cols = uniqueNames(rows[0])
                val data = rows.drop(1)
                val numeric = cols.indices.map { c ->
                    val vals = data.mapNotNull { it.getOrNull(c) }.filter { it.isNotBlank() }
                    vals.isNotEmpty() && vals.all { it.toDoubleOrNull() != null }
                }
                db.execSQL("CREATE TABLE \"$table\" (" +
                    cols.indices.joinToString(",") { "\"${cols[it]}\" ${if (numeric[it]) "REAL" else "TEXT"}" } + ")")
                db.beginTransaction()
                try {
                    for (r in data) {
                        val cv = ContentValues()
                        cols.indices.forEach { c ->
                            val v = r.getOrNull(c)
                            when {
                                v.isNullOrBlank() -> cv.putNull(cols[c])
                                numeric[c] -> cv.put(cols[c], v.toDouble())
                                else -> cv.put(cols[c], v)
                            }
                        }
                        db.insert("\"$table\"", null, cv)
                    }
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() }

                schema.append("Table \"$table\" (${data.size} rows): ")
                    .append(cols.indices.joinToString(", ") { "${cols[it]} ${if (numeric[it]) "REAL" else "TEXT"}" })
                    .append("\n")
            }
        } finally { db.close() }
        return schema.toString()
    }

    private fun clean(s: String): String {
        val x = s.trim().replace(Regex("[^A-Za-z0-9_]"), "_")
        return if (x.isEmpty() || x[0].isDigit()) "c_$x" else x
    }

    private fun uniqueNames(header: List<String>): List<String> {
        val seen = mutableMapOf<String, Int>()
        return header.mapIndexed { i, h ->
            var n = clean(if (h.isBlank()) "col${i + 1}" else h)
            val k = n.lowercase()
            val cnt = seen.getOrDefault(k, 0)
            seen[k] = cnt + 1
            if (cnt > 0) n = "${n}_$cnt"
            n
        }
    }

    private fun readXlsx(input: InputStream): Map<String, List<List<String>>> {
        val files = mutableMapOf<String, ByteArray>()
        ZipInputStream(input).use { z ->
            var e = z.nextEntry
            while (e != null) { files[e.name] = z.readBytes(); e = z.nextEntry }
        }
        val shared = files["xl/sharedStrings.xml"]?.let { parseShared(it) } ?: emptyList()

        val rels = mutableMapOf<String, String>()
        parse(files["xl/_rels/workbook.xml.rels"]!!) { p ->
            if (p.eventType == XmlPullParser.START_TAG && p.name == "Relationship")
                rels[p.getAttributeValue(null, "Id")] = p.getAttributeValue(null, "Target")
        }
        val result = linkedMapOf<String, List<List<String>>>()
        parse(files["xl/workbook.xml"]!!) { p ->
            if (p.eventType == XmlPullParser.START_TAG && p.name == "sheet") {
                val name = p.getAttributeValue(null, "name")
                val rid = p.getAttributeValue(null, "id")
                    ?: p.getAttributeValue("http://schemas.openxmlformats.org/officeDocument/2006/relationships", "id")
                val target = rels[rid] ?: return@parse
                val path = if (target.startsWith("/")) target.drop(1) else "xl/$target"
                files[path]?.let { result[name] = parseSheet(it, shared) }
            }
        }
        return result
    }

    private fun parse(bytes: ByteArray, onEvent: (XmlPullParser) -> Unit) {
        val p = Xml.newPullParser()
        p.setInput(ByteArrayInputStream(bytes), null)
        while (p.eventType != XmlPullParser.END_DOCUMENT) { onEvent(p); p.next() }
    }

    private fun parseShared(bytes: ByteArray): List<String> {
        val list = mutableListOf<String>()
        val sb = StringBuilder(); var inT = false
        parse(bytes) { p ->
            when (p.eventType) {
                XmlPullParser.START_TAG -> { if (p.name == "si") sb.clear(); if (p.name == "t") inT = true }
                XmlPullParser.TEXT -> if (inT) sb.append(p.text)
                XmlPullParser.END_TAG -> { if (p.name == "t") inT = false; if (p.name == "si") list.add(sb.toString()) }
            }
        }
        return list
    }

    private fun parseSheet(bytes: ByteArray, shared: List<String>): List<List<String>> {
        val rows = mutableListOf<List<String>>()
        var row = mutableListOf<String>()
        var col = 0; var type = ""; var capture = false
        val sb = StringBuilder()
        parse(bytes) { p ->
            when (p.eventType) {
                XmlPullParser.START_TAG -> when (p.name) {
                    "row" -> row = mutableListOf()
                    "c" -> {
                        type = p.getAttributeValue(null, "t") ?: ""
                        col = colIndex(p.getAttributeValue(null, "r") ?: "A1")
                        sb.clear()
                    }
                    "v", "t" -> capture = true
                }
                XmlPullParser.TEXT -> if (capture) sb.append(p.text)
                XmlPullParser.END_TAG -> when (p.name) {
                    "v", "t" -> capture = false
                    "c" -> {
                        val value = if (type == "s") shared.getOrElse(sb.toString().toIntOrNull() ?: -1) { "" } else sb.toString()
                        while (row.size < col) row.add("")
                        row.add(value)
                    }
                    "row" -> rows.add(row)
                }
            }
        }
        return rows
    }

    private fun colIndex(ref: String): Int {
        var n = 0
        for (ch in ref) { if (ch.isLetter()) n = n * 26 + (ch.uppercaseChar() - 'A' + 1) else break }
        return n - 1
    }
}
