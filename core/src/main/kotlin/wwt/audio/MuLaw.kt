package wwt.audio

/** G.711 mu-law: one byte per sample, the format of the background pack. */
object MuLaw {
    private val TABLE = ShortArray(256) {
        val u = it.inv() and 0xFF
        val exponent = (u shr 4) and 7
        val magnitude = ((((u and 0x0F) shl 3) + 0x84) shl exponent) - 0x84
        (if (u and 0x80 != 0) -magnitude else magnitude).toShort()
    }

    fun decode(bytes: ByteArray): ShortArray = ShortArray(bytes.size) { TABLE[bytes[it].toInt() and 0xFF] }
}
