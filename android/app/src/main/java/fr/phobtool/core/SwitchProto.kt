package fr.phobtool.core

import kotlin.math.roundToInt

/**
 * Protocole de la manette Switch Pro (et de la ProGCC en mode « Switch »), comme phobtool/switchpro.py.
 * Documentation : dekuNukem, Nintendo_Switch_Reverse_Engineering. Les sticks sont ramenés à l'échelle
 * GameCube (±100 en butée calibrée) pour garder le même sens aux seuils du snapback et à l'affichage.
 */
object SwitchProto {
    const val VID = 0x057E
    const val PID_PRO = 0x2009
    const val GC_SCALE = 100
    const val REPORT_LEN = 64
    private val NEUTRAL_RUMBLE = intArrayOf(0x00, 0x01, 0x40, 0x40, 0x00, 0x01, 0x40, 0x40)

    private val BTN_RIGHT = listOf(0x01 to "Y", 0x02 to "X", 0x04 to "B", 0x08 to "A", 0x40 to "Z", 0x80 to "R")
    private val BTN_SHARED = listOf(0x01 to "Minus", 0x02 to "S", 0x04 to "RS", 0x08 to "LS", 0x10 to "Home", 0x20 to "Capture")
    private val BTN_LEFT = listOf(0x01 to "Dd", 0x02 to "Du", 0x04 to "Dr", 0x08 to "Dl", 0x40 to "Lb", 0x80 to "L")

    data class AxisCal(val center: Int = 2048, val above: Int = 1400, val below: Int = 1400) {
        fun normalize(raw: Int): Double {
            val d = raw - center
            val span = if (d >= 0) above else below
            return if (span > 0) (d.toDouble() / span).coerceIn(-1.25, 1.25) else 0.0
        }
    }

    data class StickCal(val x: AxisCal, val y: AxisCal)

    val DEFAULT_CAL = StickCal(AxisCal(), AxisCal())

    class Input(val buttons: Set<String>, val lx: Int, val ly: Int, val rx: Int, val ry: Int)

    private fun u(b: ByteArray, i: Int) = b[i].toInt() and 0xFF

    /** deux valeurs de 12 bits rangées sur 3 octets */
    private fun triplet(b: ByteArray, o: Int) =
        (u(b, o) or ((u(b, o + 1) and 0x0F) shl 8)) to ((u(b, o + 1) shr 4) or (u(b, o + 2) shl 4))

    /** 9 octets de calibration. Stick gauche : max, centre, min. Stick droit : centre, min, max. */
    fun decodeStickCal(b: ByteArray, off: Int, left: Boolean): StickCal? {
        if (b.size < off + 9 || (0 until 9).all { u(b, off + it) == 0xFF }) return null
        val a = triplet(b, off); val c = triplet(b, off + 3); val d = triplet(b, off + 6)
        val (above, center, below) = if (left) Triple(a, c, d) else Triple(d, a, c)
        val cal = StickCal(AxisCal(center.first, above.first, below.first), AxisCal(center.second, above.second, below.second))
        val ok = listOf(cal.x, cal.y).all { it.center in 201..3899 && it.above in 201..2499 && it.below in 201..2499 }
        return if (ok) cal else null
    }

    fun parseInput(d: ByteArray, len: Int = d.size): Input? {
        if (len < 12 || (u(d, 0) != 0x30 && u(d, 0) != 0x21)) return null
        val b = HashSet<String>()
        for ((m, n) in BTN_RIGHT) if (u(d, 3) and m != 0) b += n
        for ((m, n) in BTN_SHARED) if (u(d, 4) and m != 0) b += n
        for ((m, n) in BTN_LEFT) if (u(d, 5) and m != 0) b += n
        val (lx, ly) = triplet(d, 6)
        val (rx, ry) = triplet(d, 9)
        return Input(b, lx, ly, rx, ry)
    }

    fun toGc(v: Double) = (v * GC_SCALE).roundToInt().coerceIn(-127, 127)

    fun makePad(i: Input, left: StickCal, right: StickCal, t: Double, offset: IntArray = IntArray(4), wireless: Boolean = false): PadState {
        val ax = toGc(left.x.normalize(i.lx)) - offset[0]
        val ay = toGc(left.y.normalize(i.ly)) - offset[1]
        val cx = toGc(right.x.normalize(i.rx)) - offset[2]
        val cy = toGc(right.y.normalize(i.ry)) - offset[3]
        return PadState(true, wireless, i.buttons, 128 + ax, 128 + ay, 128 + cx, 128 + cy,
            if ("L" in i.buttons) 255 else 0, if ("R" in i.buttons) 255 else 0, t,
            originSet = true, kind = "switchpro", raw12 = intArrayOf(i.lx, i.ly, i.rx, i.ry))
    }

    fun subcommand(counter: Int, cmd: Int, args: ByteArray = ByteArray(0)): ByteArray {
        val p = ByteArray(REPORT_LEN)
        p[0] = 0x01; p[1] = (counter and 0x0F).toByte()
        for (k in NEUTRAL_RUMBLE.indices) p[2 + k] = NEUTRAL_RUMBLE[k].toByte()
        p[10] = cmd.toByte()
        args.copyInto(p, 11)
        return p
    }

    fun spiReadArgs(addr: Int, length: Int) = byteArrayOf(
        (addr and 0xFF).toByte(), ((addr shr 8) and 0xFF).toByte(), ((addr shr 16) and 0xFF).toByte(),
        ((addr shr 24) and 0xFF).toByte(), length.toByte())

    /** réponse 0x21 à la sous-commande 0x10 : id en 14, adresse en 15..18, taille en 19, données en 20 */
    fun parseSpiReply(d: ByteArray, len: Int, addr: Int, length: Int): ByteArray? {
        if (len < 20 + length || u(d, 0) != 0x21 || u(d, 14) != 0x10) return null
        val a = u(d, 15) or (u(d, 16) shl 8) or (u(d, 17) shl 16) or (u(d, 18) shl 24)
        if (a != addr || u(d, 19) != length) return null
        return d.copyOfRange(20, 20 + length)
    }
}
