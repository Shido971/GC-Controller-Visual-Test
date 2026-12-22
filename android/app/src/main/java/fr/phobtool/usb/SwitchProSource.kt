package fr.phobtool.usb

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.os.SystemClock
import fr.phobtool.core.PadState
import fr.phobtool.core.SwitchProto

/**
 * Manette Switch Pro (ou ProGCC en mode « Switch ») branchée en USB OTG. Même séquence que la version PC :
 * commandes 0x80 (handshake USB), lecture SPI de la calibration des sticks, rapports 0x30.
 * L'interface est réservée pendant la lecture : Android ne voit plus la manette comme une manette de jeu.
 */
class SwitchProSource(context: Context, private val onState: (PadState?, String) -> Unit) {
    companion object {
        fun isSwitchPro(d: UsbDevice) = d.vendorId == SwitchProto.VID && d.productId == SwitchProto.PID_PRO
    }

    private val ctx = context.applicationContext
    @Volatile private var running = false
    private var thread: Thread? = null
    @Volatile private var recenterRequested = false
    private var offset = IntArray(4)
    private var counter = 0
    private val refused = HashSet<String>()
    var name = "Switch Pro"
        private set

    fun start() {
        if (running) return
        running = true
        thread = Thread({ loop() }, "switch-pro").also { it.isDaemon = true; it.start() }
    }

    fun stop() {
        running = false
        thread?.join(1500)
        thread = null
    }

    /** prend la position actuelle des sticks comme neutre (sticks lâchés) */
    fun recenter() { recenterRequested = true }

    private class Open(val conn: UsbDeviceConnection, val itf: UsbInterface, val inEp: UsbEndpoint, val outEp: UsbEndpoint)

    private fun open(dev: UsbDevice): Open? {
        val m = UsbAccess.manager(ctx)
        if (!m.hasPermission(dev)) {
            if (dev.deviceName in refused) return null
            onState(null, "Autorise l'accès à la manette Switch Pro (fenêtre Android)")
            if (!UsbAccess.requestBlocking(ctx, dev, 60)) {
                refused += dev.deviceName
                onState(null, "Accès à la manette Switch Pro refusé (rebranche-la pour réessayer)")
                return null
            }
        }
        for (k in 0 until dev.interfaceCount) {
            val itf = dev.getInterface(k)
            if (itf.interfaceClass != UsbConstants.USB_CLASS_HID) continue
            var inEp: UsbEndpoint? = null
            var outEp: UsbEndpoint? = null
            for (i in 0 until itf.endpointCount) {
                val e = itf.getEndpoint(i)
                if (e.direction == UsbConstants.USB_DIR_IN) inEp = e else outEp = e
            }
            if (inEp == null || outEp == null) continue
            val conn = m.openDevice(dev) ?: return null
            if (!conn.claimInterface(itf, true)) { conn.close(); return null }
            name = dev.productName?.trim()?.ifEmpty { null } ?: "Switch Pro"
            return Open(conn, itf, inEp, outEp)
        }
        return null
    }

    private fun write(o: Open, data: ByteArray) = o.conn.bulkTransfer(o.outEp, data, data.size, 100)

    private fun read(o: Open, buf: ByteArray, timeoutMs: Int) = o.conn.bulkTransfer(o.inEp, buf, buf.size, timeoutMs)

    private fun cmd80(o: Open, sub: Int): Boolean {
        val p = ByteArray(SwitchProto.REPORT_LEN); p[0] = 0x80.toByte(); p[1] = sub.toByte()
        write(o, p)
        val buf = ByteArray(SwitchProto.REPORT_LEN)
        val end = SystemClock.uptimeMillis() + 120
        while (SystemClock.uptimeMillis() < end) {
            val n = read(o, buf, 20)
            if (n >= 2 && (buf[0].toInt() and 0xFF) == 0x81 && (buf[1].toInt() and 0xFF) == sub) return true
        }
        return false
    }

    private fun subcmd(o: Open, cmd: Int, args: ByteArray = ByteArray(0)): Pair<ByteArray, Int>? {
        counter = (counter + 1) and 0x0F
        write(o, SwitchProto.subcommand(counter, cmd, args))
        val buf = ByteArray(SwitchProto.REPORT_LEN)
        val end = SystemClock.uptimeMillis() + 300
        while (SystemClock.uptimeMillis() < end) {
            val n = read(o, buf, 20)
            if (n > 14 && (buf[0].toInt() and 0xFF) == 0x21 && (buf[14].toInt() and 0xFF) == cmd) return buf.copyOf() to n
        }
        return null
    }

    private fun spi(o: Open, addr: Int, length: Int): ByteArray? {
        repeat(3) {
            val r = subcmd(o, 0x10, SwitchProto.spiReadArgs(addr, length)) ?: return@repeat
            SwitchProto.parseSpiReply(r.first, r.second, addr, length)?.let { return it }
        }
        return null
    }

    private fun init(o: Open): Pair<SwitchProto.StickCal, SwitchProto.StickCal> {
        if (cmd80(o, 0x01)) {
            cmd80(o, 0x02); cmd80(o, 0x03); cmd80(o, 0x02)
            val p = ByteArray(SwitchProto.REPORT_LEN); p[0] = 0x80.toByte(); p[1] = 0x04
            write(o, p)
            SystemClock.sleep(20)
        }
        var left: SwitchProto.StickCal? = null
        var right: SwitchProto.StickCal? = null
        spi(o, 0x8010, 0x16)?.let { user ->
            if ((user[0].toInt() and 0xFF) == 0xB2 && (user[1].toInt() and 0xFF) == 0xA1) left = SwitchProto.decodeStickCal(user, 2, true)
            if ((user[11].toInt() and 0xFF) == 0xB2 && (user[12].toInt() and 0xFF) == 0xA1) right = SwitchProto.decodeStickCal(user, 13, false)
        }
        spi(o, 0x603D, 0x12)?.let { fac ->
            left = left ?: SwitchProto.decodeStickCal(fac, 0, true)
            right = right ?: SwitchProto.decodeStickCal(fac, 9, false)
        }
        subcmd(o, 0x03, byteArrayOf(0x30))
        subcmd(o, 0x30, byteArrayOf(0x01))
        return (left ?: SwitchProto.DEFAULT_CAL) to (right ?: SwitchProto.DEFAULT_CAL)
    }

    private fun loop() {
        var lastAbsent = false
        while (running) {
            val dev = UsbAccess.find(ctx, ::isSwitchPro)
            if (dev == null) {
                refused.clear()
                if (!lastAbsent) onState(null, "Manette Switch Pro non détectée")
                lastAbsent = true
                SystemClock.sleep(1000); continue
            }
            lastAbsent = false
            val o = open(dev)
            if (o == null) { SystemClock.sleep(1500); continue }
            try {
                val (left, right) = init(o)
                onState(null, "$name : connexion…")
                val buf = ByteArray(SwitchProto.REPORT_LEN)
                var lastReport = SystemClock.uptimeMillis()
                while (running) {
                    val n = read(o, buf, 100)
                    val t = SystemClock.elapsedRealtimeNanos() / 1e9
                    val inp = if (n > 0 && (buf[0].toInt() and 0xFF) == 0x30) SwitchProto.parseInput(buf, n) else null
                    if (inp == null) {
                        if (SystemClock.uptimeMillis() - lastReport > 2000) break
                        continue
                    }
                    lastReport = SystemClock.uptimeMillis()
                    if (recenterRequested) {
                        recenterRequested = false
                        val base = SwitchProto.makePad(inp, left, right, t)
                        offset = intArrayOf(base.ax - 128 + offset[0], base.ay - 128 + offset[1],
                            base.cx - 128 + offset[2], base.cy - 128 + offset[3])
                    }
                    onState(SwitchProto.makePad(inp, left, right, t, offset), "$name connectée (USB)")
                }
                onState(null, "$name déconnectée")
            } catch (e: Exception) {
                onState(null, "$name : erreur (${e.message})")
            } finally {
                try { o.conn.releaseInterface(o.itf) } catch (_: Exception) {}
                o.conn.close()
            }
            SystemClock.sleep(500)
        }
    }
}
