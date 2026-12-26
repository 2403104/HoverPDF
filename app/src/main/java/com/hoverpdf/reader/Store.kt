package com.hoverpdf.reader

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

class Recent(val uri: String, val name: String, val page: Int, val fraction: Float, val zoom: Float, val pages: Int)

/** Settings and reading positions that survive restarts. */
class Store(context: Context) {
    private val p = context.getSharedPreferences("reader", Context.MODE_PRIVATE)

    var mode: Mode
        get() = if (p.getString("mode", "HINDI") == "ENGLISH") Mode.ENGLISH else Mode.HINDI
        set(v) = p.edit().putString("mode", v.name).apply()

    fun dark(default: Boolean) = p.getBoolean("dark", default)
    fun setDark(v: Boolean) = p.edit().putBoolean("dark", v).apply()

    fun recents(): List<Recent> = runCatching {
        val a = JSONArray(p.getString("recents", "[]"))
        List(a.length()) { i ->
            val o = a.getJSONObject(i)
            Recent(o.getString("uri"), o.getString("name"), o.optInt("page"), o.optDouble("fraction", 0.0).toFloat(), o.optDouble("zoom", 1.0).toFloat(), o.optInt("pages"))
        }
    }.getOrDefault(emptyList())

    fun put(r: Recent) = write(listOf(r) + recents().filter { it.uri != r.uri })
    fun remove(uri: String) = write(recents().filter { it.uri != uri })

    private fun write(l: List<Recent>) {
        val a = JSONArray()
        for (r in l.take(30)) a.put(JSONObject().put("uri", r.uri).put("name", r.name).put("page", r.page)
            .put("fraction", r.fraction.toDouble()).put("zoom", r.zoom.toDouble()).put("pages", r.pages))
        p.edit().putString("recents", a.toString()).apply()
    }
}
