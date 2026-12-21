package com.example.voiceprice

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

object XlsxExport {
    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
    private fun text(s: String) = "<c t=\"inlineStr\"><is><t>${esc(s)}</t></is></c>"

    fun write(dbFile: File, out: OutputStream) {
        val db = SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY)
        db.use {
            val tables = mutableListOf<String>()
            db.rawQuery("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' AND name NOT LIKE 'android_%'", null)
                .use { c -> while (c.moveToNext()) tables.add(c.getString(0)) }
            ZipOutputStream(out).use { z ->
                fun put(path: String, xml: String) {
                    z.putNextEntry(ZipEntry(path)); z.write(xml.toByteArray()); z.closeEntry()
                }
                val pkg = "http://schemas.openxmlformats.org/package/2006"
                val doc = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
                val main = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
                val type = "application/vnd.openxmlformats-officedocument.spreadsheetml"
                put("[Content_Types].xml", "<Types xmlns=\"$pkg/content-types\"><Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/><Default Extension=\"xml\" ContentType=\"application/xml\"/><Override PartName=\"/xl/workbook.xml\" ContentType=\"$type.sheet.main+xml\"/>" +
                    tables.indices.joinToString("") { "<Override PartName=\"/xl/worksheets/sheet${it + 1}.xml\" ContentType=\"$type.worksheet+xml\"/>" } + "</Types>")
                put("_rels/.rels", "<Relationships xmlns=\"$pkg/relationships\"><Relationship Id=\"rId1\" Type=\"$doc/officeDocument\" Target=\"xl/workbook.xml\"/></Relationships>")
                put("xl/workbook.xml", "<workbook xmlns=\"$main\" xmlns:r=\"$doc\"><sheets>" +
                    tables.mapIndexed { i, t -> "<sheet name=\"${esc(t.take(31))}\" sheetId=\"${i + 1}\" r:id=\"rId${i + 1}\"/>" }.joinToString("") + "</sheets></workbook>")
                put("xl/_rels/workbook.xml.rels", "<Relationships xmlns=\"$pkg/relationships\">" +
                    tables.indices.joinToString("") { "<Relationship Id=\"rId${it + 1}\" Type=\"$doc/worksheet\" Target=\"worksheets/sheet${it + 1}.xml\"/>" } + "</Relationships>")
                tables.forEachIndexed { i, t ->
                    val x = StringBuilder("<worksheet xmlns=\"$main\"><sheetData>")
                    db.rawQuery("SELECT * FROM \"$t\"", null).use { c ->
                        x.append("<row>"); c.columnNames.forEach { x.append(text(it)) }; x.append("</row>")
                        while (c.moveToNext()) {
                            x.append("<row>")
                            for (k in 0 until c.columnCount) x.append(when (c.getType(k)) {
                                Cursor.FIELD_TYPE_NULL -> "<c/>"
                                Cursor.FIELD_TYPE_INTEGER, Cursor.FIELD_TYPE_FLOAT -> "<c><v>${c.getDouble(k)}</v></c>"
                                else -> text(c.getString(k))
                            })
                            x.append("</row>")
                        }
                    }
                    put("xl/worksheets/sheet${i + 1}.xml", x.append("</sheetData></worksheet>").toString())
                }
            }
        }
    }
}
