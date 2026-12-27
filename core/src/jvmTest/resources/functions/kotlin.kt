package com.example.notes

import kotlin.math.max

@Suppress("unused")
class Notebook(private val name: String) : Base(name) {
    private val items = mutableListOf<String>()
    var counter = 0

    fun run() {
        if (items.isEmpty()) {
            return
        }
        for (item in items) {
            println(item)
        }
        when (counter) {
            1 -> println("one")
            else -> {}
        }
    }

    private suspend fun <K> collect(map: Map<K, String>,
                                   limit: Int): List<K> {
        return map.keys.toList()
    }

    companion object {
        const val LIMIT = 3
        fun create() = Notebook("x")
    }

    interface Listener {
        fun changed(what: String)
    }

    data class Point(val x: Int, val y: Int)

    enum class Kind { A, B }

    object Single {
        val value = 1
    }

    internal inline fun <reified T> cast(any: Any): T = any as T

    override fun toString(): String = name
}

fun top(level: Int): Int {
    val x = level * 2
    return x
}

val property: Int
    get() = 3
