package com.hoverpdf.reader

/** The two colour sets of the app, switched at run time without recreating anything. */
class Palette(val bg: Int, val surface: Int, val text: Int, val dim: Int, val accent: Int, val onAccent: Int, val card: Int, val line: Int) {
    companion object {
        private fun c(v: Long) = v.toInt()
        val LIGHT = Palette(c(0xFFF4F5F7), c(0xFFFFFFFF), c(0xFF15181D), c(0xFF5C6672), c(0xFF2563EB), c(0xFFFFFFFF), c(0xFFFFFFFF), c(0xFFD5DAE1))
        val DARK = Palette(c(0xFF0F1012), c(0xFF1A1C1F), c(0xFFE8EAED), c(0xFFA0A8B3), c(0xFF7DB0FF), c(0xFF0B1B33), c(0xFF25282D), c(0xFF3C424B))
    }
}
