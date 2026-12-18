package com.elena.explorer

import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject

/** A favourite folder kept on THIS phone only, for one source ("local" or a paired device id). */
data class Fav(val src: String, val path: String, val name: String)

object Favs {
    val list = MutableStateFlow(load())

    private fun load(): List<Fav> = try {
        val a = JSONArray(Prefs.favsJson)
        (0 until a.length()).map {
            val o = a.getJSONObject(it)
            Fav(o.getString("s"), o.getString("p"), o.optString("n", nameOf(o.getString("p"))))
        }
    } catch (e: Exception) {
        emptyList()
    }

    private fun persist(l: List<Fav>) {
        val a = JSONArray()
        l.forEach { a.put(JSONObject().put("s", it.src).put("p", it.path).put("n", it.name)) }
        Prefs.favsJson = a.toString()
        list.value = l
    }

    fun forSource(src: String): List<Fav> = list.value.filter { it.src == src }

    fun isFav(src: String, path: String) = list.value.any { it.src == src && it.path == path }

    @Synchronized
    fun add(src: String, path: String, name: String) {
        if (isFav(src, path)) return
        persist(list.value + Fav(src, path, name.ifBlank { nameOf(path).ifBlank { path } }))
    }

    @Synchronized
    fun remove(src: String, path: String) {
        persist(list.value.filterNot { it.src == src && it.path == path })
    }
}
