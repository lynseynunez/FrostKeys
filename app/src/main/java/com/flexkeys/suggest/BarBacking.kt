package com.flexkeys.suggest

import android.graphics.Color

/**
 * What the keyboard paints behind the floating bar (the strip of empty window above the keys), chosen per app: an app that
 * ends its own content above the keyboard shows its plain window color there, which the keyboard can't see or match by itself.
 * Long-press the menu button to step through the choices for the app you're in; it's remembered by app.
 */
object BarBacking {
    val names = listOf("Transparent", "Black", "Dark grey", "White", "Same as keyboard")

    /** The color for a choice, or null for transparent. [keyboard] is the keyboard's own base color. */
    fun color(choice: Int, keyboard: Int): Int? = when (choice) {
        1 -> Color.BLACK
        2 -> 0xFF1F1F1F.toInt()
        3 -> Color.WHITE
        4 -> keyboard
        else -> null
    }

    /** Stored as one "package=choice" per line. */
    fun get(stored: String, pkg: String): Int {
        if (pkg.isEmpty()) return 0
        for (line in stored.lines()) {
            val i = line.indexOf('=')
            if (i > 0 && line.substring(0, i) == pkg) return line.substring(i + 1).trim().toIntOrNull()?.coerceIn(0, names.size - 1) ?: 0
        }
        return 0
    }

    fun set(stored: String, pkg: String, choice: Int): String {
        val rest = stored.lines().filter { it.isNotBlank() && it.substringBefore('=') != pkg }
        return (if (choice == 0) rest else rest + "$pkg=$choice").joinToString("\n")
    }
}
