package fr.phobtool

import fr.phobtool.core.Cal
import fr.phobtool.core.CalState
import fr.phobtool.core.CalibrationTracker
import fr.phobtool.core.PadState
import fr.phobtool.core.RateMeter
import fr.phobtool.core.SnapbackDetector
import fr.phobtool.core.SnapbackResult
import fr.phobtool.fw.Board
import fr.phobtool.fw.FirmwareException
import fr.phobtool.fw.IntelHexImage
import fr.phobtool.fw.PicobootProto
import fr.phobtool.fw.TeensyModel
import fr.phobtool.fw.Uf2Image
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/** Tests JVM de la logique (sans matériel). Mêmes scénarios que tests/test_core.py. */
class LogicTest {
    private fun expect(c: Boolean, msg: () -> String = { "échec" }) { if (!c) throw AssertionError(msg()) }

    // ------------------------------------------------------------ adaptateur
    @Test fun parseReport() {
        val r = ByteArray(37); r[0] = 0x21
        byteArrayOf(0x14, 0x01, 0x09, 0xFF.toByte(), 0x80.toByte(), 0x80.toByte(), 0x00, 200.toByte(), 3).copyInto(r, 1)
        byteArrayOf(0x20, 0x80.toByte(), 0x02, 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0, 0).copyInto(r, 19)
        val p = PadState.parseReport(r)!!
        expect(p[0].connected && !p[0].wireless)
        expect(p[0].buttons == setOf("A", "S", "L")) { "${p[0].buttons}" }
        expect(p[0].aX == 127 && p[0].aY == 0 && p[0].cY == -128)
        expect(!p[1].connected)
        expect(p[2].wireless && p[2].buttons == setOf("Du", "Z"))
        r[0] = 0x22
        expect(PadState.parseReport(r) == null)
    }

    // ----------------------------------------------------------- calibration
    /** Machine d'états de calibration du firmware PhobGCC (phobGCC.h / stick.h). */
    private class FirmwareSim(val stick: Char, val inactive: Set<Int> = emptySet()) {
        var step = -1
        var undoOk = false
        fun start() { step = 0 }
        private fun skipInactive(dir: Int) {
            while (step in 32 until 44 && Cal.NOTCH_ADJ_ORDER[step - 32] in inactive) step += dir
        }
        fun advance() {
            step++; undoOk = step >= 2 && step != 32; skipInactive(1)
            if (step >= 44) step = -1
        }
        fun undo() {
            if (!undoOk) return
            val s = step
            step = when {
                s % 2 == 0 && s < 32 && s != 0 -> s - 2
                s % 2 == 1 && s < 32 && s != 0 -> maxOf(s - 3, 0)
                s > 32 -> s - 1
                else -> s
            }
            skipInactive(-1)
        }
        fun skip() { if (step in 0 until 32) { step = 32; skipInactive(1) } }
        fun pad(buttons: Set<String> = emptySet()): PadState {
            var x = 0.0; var y = 0.0
            if (step in 0 until 32) {
                val p = Cal.CAL_ORDER[step]
                if (p % 2 == 1) Cal.notchTarget(p / 2).let { x = it.first; y = it.second }
            } else if (step >= 32) {
                val (a, b) = Cal.notchTarget(Cal.NOTCH_ADJ_ORDER[step - 32])
                x = a * cos(0.05) - b * sin(0.05); y = a * sin(0.05) + b * cos(0.05)
            }
            val ox = x.roundToInt() + 128; val oy = y.roundToInt() + 128
            return if (stick == 'A') PadState(true, false, buttons, 128, 128, ox, oy)
            else PadState(true, false, buttons, ox, oy, 128, 128)
        }
    }

    private val frozenPad = PadState(true, false, emptySet(), 255, 255, 255, 255, 59, 59)

    /** A+X+Y puis L/R : le firmware gèle aussitôt sa sortie 2 s, le combo complet n'apparaît jamais. */
    private fun enterCal(tr: CalibrationTracker, sim: FirmwareSim, last: String? = null) {
        repeat(20) { tr.feed(sim.pad(setOf("A", "X", "Y"))) }
        if (last != null) repeat(3) { tr.feed(sim.pad(setOf("A", "X", "Y", last))) }
        sim.start()
        repeat(250) { tr.feed(frozenPad) }
        repeat(5) { tr.feed(sim.pad()) }
    }

    private fun startCal(stick: Char, inactive: Set<Int> = emptySet()): Pair<FirmwareSim, CalibrationTracker> {
        val sim = FirmwareSim(stick, inactive)
        val tr = CalibrationTracker(); tr.arm(stick)
        enterCal(tr, sim)
        expect(tr.state == CalState.MEASURE && tr.step == 0) { "${tr.state} ${tr.step}" }
        return sim to tr
    }

    @Test fun calibrationNeedsFreeze() {
        val sim = FirmwareSim('C', emptySet())
        val tr = CalibrationTracker(); tr.arm('C')
        repeat(200) { tr.feed(sim.pad(setOf("A", "X", "Y", "R"))) }
        expect(tr.state == CalState.UNLOCK && tr.error != null)
        repeat(300) { tr.feed(PadState(true, false, emptySet(), 218, 168, 128, 128)) }
        expect(tr.state == CalState.UNLOCK && tr.step == -1)
        enterCal(tr, sim)
        expect(tr.state == CalState.MEASURE && tr.step == 0 && tr.error == null)
        run(sim, tr, List(44) { "A" }); expect(tr.state == CalState.DONE)
    }

    @Test fun calibrationFreezeWithoutCombo() {
        val tr = CalibrationTracker(); tr.arm('A')
        repeat(250) { tr.feed(frozenPad) }
        expect(tr.state == CalState.UNLOCK)
        tr.safeOff = true; tr.arm('A')
        repeat(250) { tr.feed(frozenPad) }
        expect(tr.state == CalState.ARMED)
    }

    @Test fun calibrationWrongStickFollowed() {
        val sim = FirmwareSim('A', emptySet())
        val tr = CalibrationTracker(); tr.arm('C')
        enterCal(tr, sim, last = "L")
        expect(tr.stick == 'A' && tr.state == CalState.MEASURE && tr.notice != null)
        run(sim, tr, List(44) { "A" }); expect(tr.state == CalState.DONE)
    }

    private fun run(sim: FirmwareSim, tr: CalibrationTracker, script: List<String>) {
        for (act in script) {
            for (f in 0 until 3) {
                tr.feed(sim.pad(setOf(act)))
                if (f == 0) when (act) { "A" -> sim.advance(); "Z" -> sim.undo(); "S" -> sim.skip() }
            }
            repeat(3) { tr.feed(sim.pad()) }
            // fin du firmware : vérifiée par l'appelant (le suivi attend >20 trames de cible au neutre)
            if (sim.step != -1) expect(sim.step == tr.step) { "firmware ${sim.step} / suivi ${tr.step} (${tr.state}) après $act" }
        }
    }

    @Test fun calibrationFullA() { val (s, t) = startCal('A'); run(s, t, List(44) { "A" }); expect(t.state == CalState.DONE) }
    @Test fun calibrationFullC() { val (s, t) = startCal('C'); run(s, t, List(44) { "A" }); expect(t.state == CalState.DONE) }

    @Test fun calibrationUndoSkip() {
        val (s, t) = startCal('A')
        run(s, t, List(7) { "A" } + "Z" + List(4) { "A" } + listOf("Z", "Z") + List(3) { "A" } + "S" + List(3) { "A" } + "Z" + List(10) { "A" })
        expect(t.state == CalState.DONE)
    }

    @Test fun calibrationOctagonalGate() {
        val (s, t) = startCal('A', setOf(1, 3, 5, 7, 9, 11, 13, 15))
        run(s, t, List(35) { "A" })
        expect(t.state == CalState.ADJUST && Cal.stepNotch(t.step) == 14)
        run(s, t, listOf("A"))
        repeat(30) { t.feed(s.pad()) }
        expect(t.state == CalState.DONE)
    }

    // -------------------------------------------------------------- snapback
    private fun feedAll(samples: List<fr.phobtool.core.Sample>): Pair<SnapbackDetector, List<SnapbackResult>> {
        val d = SnapbackDetector()
        val out = samples.mapNotNull { d.feed(it.t, it.x, it.y) }
        return d to out
    }

    @Test fun snapbackBad() {
        val (d, res) = feedAll(SnapbackDetector.simulateRelease(start = 100.0, overshoot = 0.45))
        expect(res.size == 1)
        val r = res[0]
        expect(r.axis == 'x' && r.direction == "droite" && r.overshoot < -22 && !r.passed && r.crossings >= 1)
        expect(r.samplePeriodMs in 0.9..1.1 && r.samples[0].t <= r.t0 - 0.02)
        expect(d.state == "waiting")
    }

    @Test fun snapbackGoodAndDirections() {
        var res = feedAll(SnapbackDetector.simulateRelease(start = -100.0, overshoot = 0.1)).second
        expect(res.isNotEmpty() && res[0].direction == "gauche" && res[0].passed && res[0].overshoot > 0)
        res = feedAll(SnapbackDetector.simulateRelease(start = 95.0, axis = 'y', overshoot = 0.15)).second
        expect(res.isNotEmpty() && res[0].axis == 'y' && res[0].direction == "haut" && res[0].passed)
    }

    @Test fun snapbackNeeds64AndHeldElsewhereCancels() {
        expect(feedAll(SnapbackDetector.simulateRelease(start = 50.0, overshoot = 0.5)).second.isEmpty())
        val d = SnapbackDetector()
        var t = 0.0
        for (v in List(20) { 100 } + listOf(80, 60) + List(300) { 60 }) { expect(d.feed(t, v, 0) == null); t += 0.001 }
        expect(d.state != "recording")
    }

    @Test fun snapbackLowRate() {
        val res = feedAll(SnapbackDetector.simulateRelease(start = 100.0, overshoot = 0.45, rateHz = 125.0, afterMs = 200.0)).second
        expect(res.size == 1 && res[0].samplePeriodMs in 7.5..8.5)
        val m = RateMeter(); for (i in 0 until 100) m.tick(i / 125.0)
        expect(m.hz in 124.0..126.0)
    }

    // ------------------------------------------------------------------ UF2
    private fun uf2(pages: List<Long>, family: Long = Uf2Image.RP2040_FAMILY): ByteArray {
        val bb = ByteBuffer.allocate(512 * pages.size).order(ByteOrder.LITTLE_ENDIAN)
        pages.forEachIndexed { i, addr ->
            bb.putInt(Uf2Image.MAGIC0.toInt()); bb.putInt(Uf2Image.MAGIC1.toInt()); bb.putInt(Uf2Image.FLAG_FAMILY_ID.toInt())
            bb.putInt(addr.toInt()); bb.putInt(256); bb.putInt(i); bb.putInt(pages.size); bb.putInt(family.toInt())
            repeat(476) { bb.put((i + 1).toByte()) }
            bb.putInt(Uf2Image.MAGIC_END.toInt())
        }
        return bb.array()
    }

    @Test fun uf2ParseAndSectors() {
        val img = Uf2Image.parse(uf2(listOf(0x10000000L, 0x10000100L, 0x10001000L)))
        expect(img.blocks == 3 && img.payloadBytes == 768)
        val sec = img.sectors()
        expect(sec.size == 2 && sec[0].first == 0x10000000L && sec[1].first == 0x10001000L)
        expect(sec[0].second[0] == 1.toByte() && sec[0].second[256] == 2.toByte() && sec[0].second[512] == 0xFF.toByte())
        for (bad in listOf(uf2(listOf(0x10000000L), family = 0x12345678L), uf2(listOf(0x10000000L)).copyOf(700),
                uf2(listOf(0x20000000L)))) {
            try { Uf2Image.parse(bad); expect(false) { "aurait dû échouer" } } catch (_: FirmwareException) {}
        }
    }

    @Test fun picobootCommandLayout() {
        val c = PicobootProto.command(7, PicobootProto.PC_WRITE, PicobootProto.u32s(0x10001000L, 4096), 4096)
        val b = ByteBuffer.wrap(c).order(ByteOrder.LITTLE_ENDIAN)
        expect(c.size == 32)
        expect(b.getInt(0).toLong() and 0xFFFFFFFFL == PicobootProto.MAGIC)
        expect(b.getInt(4) == 7 && c[8] == 0x05.toByte() && c[9] == 8.toByte() && b.getShort(10) == 0.toShort())
        expect(b.getInt(12) == 4096 && b.getInt(16) == 0x10001000 && b.getInt(20) == 4096)
        val r = PicobootProto.command(1, PicobootProto.PC_REBOOT, PicobootProto.u32s(0, PicobootProto.SRAM_END_RP2040, 500), 0)
        expect(r[9] == 12.toByte() && ByteBuffer.wrap(r).order(ByteOrder.LITTLE_ENDIAN).getInt(20) == 0x20042000)
    }

    // ---------------------------------------------------------------- Teensy
    private fun hexLine(type: Int, addr: Int, data: ByteArray): String {
        val b = byteArrayOf(data.size.toByte(), (addr shr 8).toByte(), addr.toByte(), type.toByte()) + data
        val sum = (-(b.sumOf { it.toInt() and 0xFF })) and 0xFF
        return ":" + (b + sum.toByte()).joinToString("") { "%02X".format(it) }
    }

    @Test fun intelHexTeensy4Offset() {
        val text = listOf(
            hexLine(4, 0, byteArrayOf(0x60, 0x00)),
            hexLine(0, 0x0000, ByteArray(16) { it.toByte() }),
            hexLine(0, 0x1400, ByteArray(4) { 0x11 }),
            hexLine(1, 0, ByteArray(0))).joinToString("\n")
        val img = IntelHexImage.parse(text, TeensyModel.TEENSY40)
        expect(img.byteCount == 20 && img.image[5] == 5.toByte() && img.image[0x1400] == 0x11.toByte())
        val blocks = img.blocks()
        expect(blocks.size == 2) { "${blocks.size} blocs" }
        expect(blocks[1][0] == 0x00.toByte() && blocks[1][1] == 0x14.toByte() && blocks[1][64] == 0x11.toByte())
        expect(blocks[0].size == 1024 + 64)
        val boot = img.bootPacket()
        expect(boot[0] == 0xFF.toByte() && boot[2] == 0xFF.toByte() && boot[3] == 0.toByte())
        try {
            IntelHexImage.parse(listOf(hexLine(4, 0, byteArrayOf(0x00, 0x10)), hexLine(0, 0, ByteArray(4)),
                hexLine(1, 0, ByteArray(0))).joinToString("\n"), TeensyModel.TEENSY32)
            expect(false) { "adresse hors mémoire non détectée" }
        } catch (_: FirmwareException) {}
        try { IntelHexImage.parse(":0400000001020304F0\n", TeensyModel.TEENSY40); expect(false) } catch (_: FirmwareException) {}
    }

    @Test fun boardClassify() {
        expect(Board.classify("phobgcc_rp2040_v0.31.uf2") == Board.RP2040)
        expect(Board.classify("PhobGCC_Teensy4_0_v0.28.hex") == Board.TEENSY40)
        expect(Board.classify("PhobGCC_Teensy3_2_v0.28.hex") == Board.TEENSY32)
        expect(Board.classify("notes.txt") == Board.UNKNOWN)
    }

    private fun oem(ax: Int, ay: Int, btn: Set<String> = emptySet()) = PadState(true, false, btn, ax, ay, 140, 118, 30, 25)
    private fun others() = List(3) { PadState() }

    @Test fun originOemController() {
        val o = fr.phobtool.core.OriginTracker()
        var p = o.apply(listOf(oem(141, 117)) + others(), 0.0)[0]
        expect(p.originSet && p.aX == 0 && p.aY == 0 && p.cX == 0 && p.cY == 0 && p.rawAX == 13)
        p = o.apply(listOf(oem(231, 117)) + others(), 0.1)[0]
        expect(p.aX == 90 && p.aY == 0)
        for (k in 0 until 40) p = o.apply(listOf(oem(135, 120, setOf("X", "Y", "S"))) + others(), 0.1 * k)[0]
        expect(p.originOffset[0] == 7 && p.originOffset[1] == -8) { p.originOffset.toList().toString() }
        o.apply(others() + PadState(), 5.0)
        p = o.apply(listOf(oem(250, 128)) + others(), 5.1)[0]
        expect(!p.originSet)
        p = o.apply(listOf(oem(130, 126)) + others(), 5.2)[0]
        expect(p.originSet && p.aX == 0)
        o.recenter(0)
        p = o.apply(listOf(oem(132, 126)) + others(), 6.0)[0]
        expect(p.originOffset[0] == 4 && p.originOffset[1] == -2)
    }

    @Test fun snapbackOemOffset() {
        fun runWith(correct: Boolean): SnapbackResult? {
            val o = fr.phobtool.core.OriginTracker(); val d = SnapbackDetector()
            var t = 0.0; var res: SnapbackResult? = null
            fun frame(v: Int) {
                var p = PadState(true, false, emptySet(), 148 + v, 128, 128, 128, 0, 0, t)
                if (correct) p = o.apply(listOf(p) + others(), t)[0]
                res = res ?: d.feed(t, if (correct) p.aX else p.rawAX, if (correct) p.aY else p.rawAY)
                t += 0.001
            }
            repeat(50) { frame(0) }; repeat(100) { frame(95) }
            for (v in listOf(60, 20, -15, -30, -12, 6, -3, 0)) repeat(4) { frame(v) }
            repeat(200) { frame(0) }
            return res
        }
        expect(runWith(false) == null)
        val r = runWith(true)
        expect(r != null && r.overshoot == -30 && !r.passed) { r.toString() }
    }

    private fun pack12(a: Int, b: Int) = byteArrayOf((a and 0xFF).toByte(), (((a shr 8) and 0x0F) or ((b and 0x0F) shl 4)).toByte(), ((b shr 4) and 0xFF).toByte())

    @Test fun switchProProtocol() {
        val sp = fr.phobtool.core.SwitchProto
        // calibration d'usine : gauche = max, centre, min ; droite = centre, min, max
        val fac = pack12(1500, 1450) + pack12(2100, 1950) + pack12(1400, 1350) +
            pack12(2000, 2050) + pack12(1320, 1280) + pack12(1300, 1250)
        val l = sp.decodeStickCal(fac, 0, true)!!
        val r = sp.decodeStickCal(fac, 9, false)!!
        expect(l.x.center == 2100 && l.x.above == 1500 && l.x.below == 1400 && l.y.center == 1950)
        expect(r.x.center == 2000 && r.x.above == 1300 && r.x.below == 1320 && r.y.above == 1250)
        expect(sp.decodeStickCal(ByteArray(9) { -1 }, 0, true) == null)
        // rapport 0x30 : A, +, ZL ; stick gauche à mi-course à droite, C-stick à mi-course en bas
        val rep = ByteArray(64); rep[0] = 0x30; rep[3] = 0x08; rep[4] = 0x02; rep[5] = 0x80.toByte()
        pack12(2100 + 750, 1950).copyInto(rep, 6); pack12(2000, 2050 - 640).copyInto(rep, 9)
        val pad = sp.makePad(sp.parseInput(rep)!!, l, r, 1.0)
        expect(pad.kind == "switchpro" && pad.aX == 50 && pad.aY == 0 && pad.cX == 0 && pad.cY == -50) { "${pad.aX} ${pad.cY}" }
        expect(pad.buttons.containsAll(listOf("A", "S", "L")) && pad.l == 255 && pad.r == 0)
        expect(pad.raw12!!.toList() == listOf(2850, 1950, 2000, 1410))
        // sous-commande et réponse SPI
        val sub = sp.subcommand(3, 0x10, sp.spiReadArgs(0x603D, 0x12))
        expect(sub.size == 64 && sub[0] == 0x01.toByte() && sub[1] == 3.toByte() && sub[10] == 0x10.toByte() &&
            sub[11] == 0x3D.toByte() && sub[12] == 0x60.toByte() && sub[15] == 0x12.toByte())
        val reply = ByteArray(64); reply[0] = 0x21; reply[13] = 0x90.toByte(); reply[14] = 0x10
        sp.spiReadArgs(0x603D, 0x12).copyInto(reply, 15); fac.copyInto(reply, 20)
        expect(sp.parseSpiReply(reply, 64, 0x603D, 0x12)!!.contentEquals(fac))
        expect(sp.parseSpiReply(reply, 64, 0x8010, 0x12) == null)
    }

    private fun feedFor(tr: CalibrationTracker, t0: Double, seconds: Double, make: () -> PadState): Double {
        val n = (seconds * 125).toInt()
        for (k in 0 until n) tr.feed(make().copy(t = t0 + k / 125.0))
        return t0 + n / 125.0
    }

    @Test fun safeModeUnlockAndRelock() {
        val sim = FirmwareSim('C', emptySet())
        val tr = CalibrationTracker(); tr.arm('C')
        expect(tr.state == CalState.UNLOCK)
        var t = feedFor(tr, 1.0, 1.0) { sim.pad(setOf("A", "X", "Y", "S")) }
        t = feedFor(tr, t, 2.0) { frozenPad }
        expect(tr.state == CalState.SAFE_FROZEN)
        t = feedFor(tr, t, 0.1) { sim.pad() }
        expect(tr.state == CalState.ARMED && tr.safeOff == true && tr.guidance().title.startsWith("2."))
        t = feedFor(tr, t, 0.2) { sim.pad(setOf("A", "X", "Y")) }
        sim.start()
        t = feedFor(tr, t, 2.0) { frozenPad }
        repeat(5) { tr.feed(sim.pad()) }
        expect(tr.state == CalState.MEASURE && tr.step == 0) { "${tr.state}" }
        // déjà désactivée : A+X+Y+Start (Start invisible) la réactive, gel de 4 s
        val tr2 = CalibrationTracker(); tr2.arm('A')
        var u = feedFor(tr2, 1.0, 0.3) { PadState(true, false, setOf("A", "X", "Y")) }
        u = feedFor(tr2, u, 4.0) { frozenPad }
        feedFor(tr2, u, 0.1) { PadState(true) }
        expect(tr2.state == CalState.UNLOCK && tr2.safeOff == false && tr2.error!!.contains("réactivée"))
        // appui trop long : gel de 2 s puis un rapport normal puis gel de 4 s
        val tr3 = CalibrationTracker(); tr3.arm('A')
        var v = feedFor(tr3, 1.0, 1.0) { PadState(true, false, setOf("A", "X", "Y", "S")) }
        v = feedFor(tr3, v, 2.0) { frozenPad }
        v = feedFor(tr3, v, 0.008) { PadState(true, false, setOf("A", "X", "Y", "S")) }
        v = feedFor(tr3, v, 4.0) { frozenPad }
        feedFor(tr3, v, 0.1) { PadState(true) }
        expect(tr3.state == CalState.UNLOCK && tr3.safeOff == false)
        tr.controllerChanged(); tr.arm('A'); expect(tr.state == CalState.UNLOCK)
    }
}
