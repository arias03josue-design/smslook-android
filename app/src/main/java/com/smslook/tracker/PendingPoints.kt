package com.smslook.tracker

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONObject

class PendingPoints(context: Context) : SQLiteOpenHelper(context, "gps-points.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE points (id INTEGER PRIMARY KEY, route TEXT NOT NULL, " +
                "time TEXT NOT NULL, payload TEXT NOT NULL, UNIQUE(route, time))"
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    fun add(route: String, point: JSONObject) {
        val time = point.getString("createdAt")
        val value = ContentValues().apply {
            put("route", route)
            put("time", time)
            put("payload", point.toString())
        }
        writableDatabase.insertWithOnConflict("points", null, value, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun first(route: String): JSONObject? = readableDatabase.query(
        "points", arrayOf("payload"), "route = ?", arrayOf(route), null, null, "id", "1"
    ).use { rows -> if (rows.moveToFirst()) JSONObject(rows.getString(0)) else null }

    fun remove(route: String, point: JSONObject) {
        writableDatabase.delete("points", "route = ? AND time = ?", arrayOf(route, point.getString("createdAt")))
    }

    fun clear(route: String) {
        writableDatabase.delete("points", "route = ?", arrayOf(route))
    }
}
