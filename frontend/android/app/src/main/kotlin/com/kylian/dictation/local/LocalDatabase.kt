package com.kylian.dictation.local

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/** Local SQLite storage for on-device history and personal dictionary. Audio is never persisted. */
class LocalDatabase(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE history (
                id TEXT PRIMARY KEY,
                created_at TEXT NOT NULL,
                raw_text TEXT NOT NULL,
                final_text TEXT NOT NULL,
                delivery_status TEXT
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX idx_history_created_at ON history(created_at DESC)")
        db.execSQL(
            """
            CREATE TABLE vocabulary (
                id TEXT PRIMARY KEY,
                term TEXT NOT NULL,
                normalized_key TEXT NOT NULL UNIQUE,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX idx_vocabulary_created_at ON vocabulary(created_at ASC)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    companion object {
        private const val DB_NAME = "kylian_local.db"
        private const val DB_VERSION = 1
    }
}
