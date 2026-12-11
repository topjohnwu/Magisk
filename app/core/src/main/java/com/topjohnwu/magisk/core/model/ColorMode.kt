package com.topjohnwu.magisk.core.model

enum class ColorMode(val value: Int) {
    MONET_SYSTEM(0),
    MONET_LIGHT(1),
    MONET_DARK(2),
    SYSTEM(3),
    LIGHT(4),
    DARK(5),
    CLASSIC_SYSTEM(6),
    CLASSIC_LIGHT(7),
    CLASSIC_DARK(8);

    val isMonet: Boolean
        get() = value in 0..2

    val isClassic: Boolean
        get() = value in 6..8

    fun isDark(systemDark: Boolean): Boolean = when (this) {
        MONET_LIGHT, LIGHT, CLASSIC_LIGHT -> false
        MONET_DARK, DARK, CLASSIC_DARK -> true
        MONET_SYSTEM, SYSTEM, CLASSIC_SYSTEM -> systemDark
    }

    fun toUiIndex(isDynamicColorSupported: Boolean): Int {
        return if (isDynamicColorSupported) {
            value.coerceIn(0, entries.lastIndex)
        } else {
            (value - 3).coerceIn(0, entries.lastIndex - 3)
        }
    }

    companion object {
        fun fromValue(value: Int): ColorMode {
            return entries.firstOrNull { it.value == value } ?: MONET_SYSTEM
        }

        fun fromUiIndex(index: Int, isDynamicColorSupported: Boolean): ColorMode {
            val targetValue = if (isDynamicColorSupported) index else index + 3
            return fromValue(targetValue)
        }
    }
}
