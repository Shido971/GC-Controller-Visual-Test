package fr.phobtool.core

/** État d'une manette lue via l'adaptateur GameCube officiel (WUP-028). */
data class PadState(
    val connected: Boolean = false,
    val wireless: Boolean = false,
    val buttons: Set<String> = emptySet(),
    val ax: Int = 128,
    val ay: Int = 128,
    val cx: Int = 128,
    val cy: Int = 128,
    val l: Int = 0,
    val r: Int = 0,
    /** horodatage de réception en secondes (horloge monotone) */
    val t: Double = 0.0,
    /** neutre de la manette (« origine »), mesuré au branchement comme le fait la console */
    val ox: Int = 128,
    val oy: Int = 128,
    val ocx: Int = 128,
    val ocy: Int = 128,
    val originSet: Boolean = false,
    /** "gc" (adaptateur GameCube) ou "switchpro" */
    val kind: String = "gc",
    /** Switch Pro : valeurs brutes 12 bits des sticks (lx, ly, rx, ry) */
    val raw12: IntArray? = null,
) {
    fun pressed(vararg names: String) = names.all { it in buttons }

    /** coordonnées centrées sur le neutre de la manette (-128..127), Y vers le haut, comme les voit un jeu */
    val aX get() = (ax - ox).coerceIn(-128, 127)
    val aY get() = (ay - oy).coerceIn(-128, 127)
    val cX get() = (cx - ocx).coerceIn(-128, 127)
    val cY get() = (cy - ocy).coerceIn(-128, 127)

    /** valeurs brutes centrées sur 128, sans correction du neutre */
    val rawAX get() = ax - 128
    val rawAY get() = ay - 128
    val rawCX get() = cx - 128
    val rawCY get() = cy - 128
    val originOffset get() = intArrayOf(ox - 128, oy - 128, ocx - 128, ocy - 128)

    fun melee(stick: Char): Pair<Double, Double> {
        val (x, y) = if (stick == 'A') aX to aY else cX to cY
        fun conv(v: Int) = Math.round(v.coerceIn(-80, 80) * 0.0125 * 10000.0) / 10000.0
        return conv(x) to conv(y)
    }

    companion object {
        const val ORIGIN_RESET_HOLD_S = 3.0
        const val ORIGIN_MIN = 32
        const val ORIGIN_MAX = 224

        private val B1 = listOf(0x01 to "A", 0x02 to "B", 0x04 to "X", 0x08 to "Y",
            0x10 to "Dl", 0x20 to "Dr", 0x40 to "Dd", 0x80 to "Du")
        private val B2 = listOf(0x01 to "S", 0x02 to "Z", 0x04 to "R", 0x08 to "L")

        /** Rapport de 37 octets : 0x21 puis 4 x [status, b1, b2, sx, sy, cx, cy, l, r]. */
        fun parseReport(d: ByteArray, len: Int = d.size, t: Double = 0.0): List<PadState>? {
            if (len < 37 || (d[0].toInt() and 0xFF) != 0x21) return null
            return (0 until 4).map { i ->
                val o = 1 + 9 * i
                fun u(k: Int) = d[o + k].toInt() and 0xFF
                val kind = (u(0) shr 4) and 0x3
                if (kind == 0) PadState(t = t) else {
                    val btn = HashSet<String>()
                    for ((m, n) in B1) if (u(1) and m != 0) btn += n
                    for ((m, n) in B2) if (u(2) and m != 0) btn += n
                    PadState(true, kind == 2, btn, u(3), u(4), u(5), u(6), u(7), u(8), t)
                }
            }
        }
    }
}

/**
 * Neutre de chaque manette, comme la console (et Dolphin) : mesuré quand la manette apparaît, remesuré par
 * X+Y+Start tenu 3 s. Une manette d'origine n'envoie pas 128 au repos : sans ce neutre ses sticks paraissent
 * décalés et ne « reviennent » jamais au centre (le test de snapback n'aboutit pas).
 */
class OriginTracker {
    private val origin = arrayOfNulls<IntArray>(4)
    private val wasConnected = BooleanArray(4)
    private val comboSince = arrayOfNulls<Double>(4)
    @Volatile private var request = BooleanArray(4)

    fun recenter(port: Int = -1) {
        val r = request.copyOf()
        for (i in 0 until 4) if (port < 0 || port == i) r[i] = true
        request = r
    }

    private fun plausible(p: PadState) = listOf(p.ax, p.ay, p.cx, p.cy).all { it in PadState.ORIGIN_MIN..PadState.ORIGIN_MAX }

    fun apply(pads: List<PadState>, now: Double): List<PadState> = pads.mapIndexed { i, p ->
        if (i >= 4) return@mapIndexed p
        if (!p.connected) {
            origin[i] = null; wasConnected[i] = false; comboSince[i] = null
            return@mapIndexed p
        }
        if (!wasConnected[i] || request[i]) {
            origin[i] = null; wasConnected[i] = true
            if (request[i]) request = request.copyOf().also { it[i] = false }
        }
        if (p.pressed("X", "Y", "S")) {
            val since = comboSince[i]
            if (since == null) comboSince[i] = now
            else if (since != Double.POSITIVE_INFINITY && now - since >= PadState.ORIGIN_RESET_HOLD_S) {
                origin[i] = null; comboSince[i] = Double.POSITIVE_INFINITY
            }
        } else comboSince[i] = null
        if (origin[i] == null && plausible(p)) origin[i] = intArrayOf(p.ax, p.ay, p.cx, p.cy)
        val o = origin[i] ?: return@mapIndexed p
        p.copy(ox = o[0], oy = o[1], ocx = o[2], ocy = o[3], originSet = true)
    }
}
