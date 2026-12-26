package com.topjohnwu.magisk.terminal

/** Coordinates are one based. Legacy mouse reports contain raw bytes, not UTF-8 text. */
object TerminalMouseEncoder {
    fun encode(
        button: Int,
        column: Int,
        row: Int,
        release: Boolean = false,
        motion: Boolean = false,
        modifiers: Int = 0,
        protocol: Int = 0,
    ): ByteArray {
        if (column < 1 || row < 1) return byteArrayOf()
        val code = button or modifiers or (if (motion) 32 else 0)
        if (protocol == 1006) {
            return "\u001b[<$code;$column;$row${if (release) 'm' else 'M'}".toByteArray()
        }
        val legacyCode = (if (release) 3 or modifiers else code) + 32
        if (protocol == 1015) return "\u001b[$legacyCode;$column;${row}M".toByteArray()
        if (protocol == 1005) {
            if (column > 2015 || row > 2015) return byteArrayOf()
            return ("\u001b[M" + String(Character.toChars(legacyCode)) +
                String(Character.toChars(column + 32)) + String(Character.toChars(row + 32))).toByteArray()
        }
        if (column > 223 || row > 223) return byteArrayOf()
        return byteArrayOf(27, 91, 77, legacyCode.toByte(), (column + 32).toByte(), (row + 32).toByte())
    }
}
