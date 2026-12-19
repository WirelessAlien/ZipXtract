/*
 *  Copyright (C) 2023  WirelessAlien <https://github.com/WirelessAlien>
 *
 *     This program is free software: you can redistribute it and/or modify
 *     it under the terms of the GNU General Public License as published by
 *     the Free Software Foundation, either version 3 of the License, or
 *     any later version.
 *
 *     This program is distributed in the hope that it will be useful,
 *     but WITHOUT ANY WARRANTY; without even the implied warranty of
 *     MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *     GNU General Public License for more details.
 *
 *     You should have received a copy of the GNU General Public License
 *     along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.wirelessalien.zipxtract.helper

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

class FileDbHelper private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DATABASE_NAME, null, DATABASE_VERSION) {

    companion object {
        const val DATABASE_NAME = "FileOperations.db"
        const val DATABASE_VERSION = 4

        const val TABLE_NAME = "file_operations"
        const val COLUMN_ID = "_id"
        const val COLUMN_JOB_ID = "job_id"
        const val COLUMN_FILE_PATH = "file_path"
        const val COLUMN_ITEM_NAME = "item_name"
        const val COLUMN_CREATED_AT = "created_at"
        const val INDEX_JOB_ID = "idx_file_operations_job_id"

        @Volatile
        private var instance: FileDbHelper? = null

        fun getInstance(context: Context): FileDbHelper {
            return instance ?: synchronized(this) {
                instance ?: FileDbHelper(context.applicationContext).also { instance = it }
            }
        }
    }

    override fun onCreate(db: SQLiteDatabase) {
        val createTable = "CREATE TABLE $TABLE_NAME (" +
                "$COLUMN_ID INTEGER PRIMARY KEY AUTOINCREMENT," +
                "$COLUMN_JOB_ID TEXT NOT NULL," +
                "$COLUMN_FILE_PATH TEXT NOT NULL," +
                "$COLUMN_ITEM_NAME TEXT," +
                "$COLUMN_CREATED_AT INTEGER NOT NULL DEFAULT 0" +
                ")"
        db.execSQL(createTable)
        db.execSQL("CREATE INDEX IF NOT EXISTS $INDEX_JOB_ID ON $TABLE_NAME ($COLUMN_JOB_ID)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE $TABLE_NAME ADD COLUMN $COLUMN_ITEM_NAME TEXT")
        }
        if (oldVersion < 3) {
            db.execSQL("CREATE INDEX IF NOT EXISTS $INDEX_JOB_ID ON $TABLE_NAME ($COLUMN_JOB_ID)")
        }
        if (oldVersion < 4) {
            db.execSQL("ALTER TABLE $TABLE_NAME ADD COLUMN $COLUMN_CREATED_AT INTEGER NOT NULL DEFAULT 0")
        }
    }
}