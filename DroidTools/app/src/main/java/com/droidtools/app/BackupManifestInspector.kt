package com.droidtools.app

import android.database.sqlite.SQLiteDatabase
import java.io.File

/** Read-only inspector for an existing, unencrypted Apple backup Manifest.db. */
object BackupManifestInspector {
    fun inspect(file: File): String {
        require(file.isFile && file.length() > 0L) { "Файл Manifest.db пуст или недоступен." }
        val db = SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
        try {
            val integrity = db.rawQuery("PRAGMA integrity_check", null).use { c -> if (c.moveToFirst()) c.getString(0) else "нет результата" }
            if (!integrity.equals("ok", true)) return "SQLite integrity_check: " + integrity + "\nФайл не изменён."
            val tables = mutableSetOf<String>()
            db.rawQuery("SELECT name FROM sqlite_master WHERE type='table'", null).use { c -> while (c.moveToNext()) tables += c.getString(0) }
            if (!tables.contains("Files")) return "Таблица Files не найдена. Возможно, выбран не Manifest.db резервной копии Apple.\nЦелостность SQLite: OK"
            val columns = mutableSetOf<String>()
            db.rawQuery("PRAGMA table_info(Files)", null).use { c -> val ix = c.getColumnIndex("name"); while (c.moveToNext()) if (ix >= 0) columns += c.getString(ix) }
            if (!columns.contains("domain")) return "В таблице Files нет поля domain.\nЦелостность SQLite: OK"
            val total = db.rawQuery("SELECT COUNT(*) FROM Files", null).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
            val poster = db.rawQuery("SELECT COUNT(*) FROM Files WHERE domain = ?", arrayOf("AppDomain-com.apple.PosterBoard")).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
            val posterDb = db.rawQuery("SELECT COUNT(*) FROM Files WHERE domain = ? AND relativePath LIKE ?", arrayOf("AppDomain-com.apple.PosterBoard", "%PBFPosterExtensionDataStoreSQLiteDatabase.sqlite3%")).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
            return "Manifest.db прочитана успешно\nSQLite integrity_check: OK\nТаблиц: " + tables.size + "\nЗаписей в Files: " + total + "\nФайлов PosterBoard: " + poster + "\nЗаписей базы PosterBoard: " + posterDb + "\n\nРежим: только чтение. Файл и iPhone не изменялись."
        } finally { db.close() }
    }
}