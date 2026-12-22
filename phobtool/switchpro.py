"""Manette Switch Pro (et ProGCC en mode « Switch ») en USB ou Bluetooth, via hidapi.

Protocole documenté par dekuNukem (Nintendo_Switch_Reverse_Engineering), même séquence que SDL :
* USB : commandes « propriétaires » 0x80 (état, handshake, 3 Mbit/s, plus de timeout) ;
* sous-commandes en rapport 0x01 : lecture SPI de la calibration des sticks, mode de rapport 0x30 ;
* rapports 0x30 toutes les 8 ms (USB) / 15 ms (Bluetooth) : boutons + sticks sur 12 bits.

Les sticks sont ramenés à l'échelle GameCube (±100 en butée calibrée) pour que les seuils du test
de snapback et l'affichage gardent le même sens qu'avec une manette GameCube.
"""
from __future__ import annotations

import threading
import time
from dataclasses import dataclass
from typing import Callable, Optional

from .adapter import PadState

VID = 0x057E
PIDS = {0x2009: "Switch Pro"}
GC_SCALE = 100              # butée calibrée -> ±100, comme une manette GameCube
NEUTRAL_RUMBLE = [0x00, 0x01, 0x40, 0x40, 0x00, 0x01, 0x40, 0x40]
USB_REPORT_LEN = 64

# octet 3 / 4 / 5 du rapport 0x30 -> noms (mêmes noms que la GameCube quand l'équivalent existe)
BTN_RIGHT = {0x01: "Y", 0x02: "X", 0x04: "B", 0x08: "A", 0x40: "Z", 0x80: "R"}      # R -> Z, ZR -> R
BTN_SHARED = {0x01: "Minus", 0x02: "S", 0x04: "RS", 0x08: "LS", 0x10: "Home", 0x20: "Capture"}
BTN_LEFT = {0x01: "Dd", 0x02: "Du", 0x04: "Dr", 0x08: "Dl", 0x40: "Lb", 0x80: "L"}  # ZL -> L

SWITCH_LABELS = {"A": "A", "B": "B", "X": "X", "Y": "Y", "S": "+", "Minus": "−", "Z": "R", "R": "ZR",
                 "L": "ZL", "Lb": "L", "Home": "Home", "Capture": "Capture", "LS": "L3", "RS": "R3"}


# ------------------------------------------------------------------ protocole (testable sans manette)
@dataclass
class AxisCal:
    center: int = 2048
    above: int = 1400       # amplitude au-dessus du centre
    below: int = 1400       # amplitude en dessous

    def normalize(self, raw: int) -> float:
        d = raw - self.center
        span = self.above if d >= 0 else self.below
        return max(-1.25, min(1.25, d / span)) if span > 0 else 0.0


@dataclass
class StickCal:
    x: AxisCal
    y: AxisCal


DEFAULT_CAL = StickCal(AxisCal(), AxisCal())


def _triplet(b: bytes, o: int) -> tuple[int, int]:
    """Deux valeurs de 12 bits rangées sur 3 octets."""
    return b[o] | ((b[o + 1] & 0x0F) << 8), (b[o + 1] >> 4) | (b[o + 2] << 4)


def decode_stick_cal(b: bytes, left: bool) -> Optional[StickCal]:
    """9 octets de calibration (SPI 0x603D / 0x6046, ou 0x8012 / 0x801D pour celle de l'utilisateur).
    Stick gauche : max au-dessus, centre, min en dessous. Stick droit : centre, min, max."""
    if len(b) < 9 or all(v == 0xFF for v in b[:9]):
        return None
    a, c, d = _triplet(b, 0), _triplet(b, 3), _triplet(b, 6)
    if left:
        above, center, below = a, c, d
    else:
        center, below, above = a, c, d
    cal = StickCal(AxisCal(center[0], above[0], below[0]), AxisCal(center[1], above[1], below[1]))
    ok = all(200 < ax.center < 3900 and 200 < ax.above < 2500 and 200 < ax.below < 2500 for ax in (cal.x, cal.y))
    return cal if ok else None


def parse_input_report(d: bytes) -> Optional[dict]:
    """Rapport 0x30 (ou 0x21, qui commence pareil) -> boutons + sticks bruts 12 bits."""
    if len(d) < 12 or d[0] not in (0x30, 0x21):
        return None
    btn = {n for m, n in BTN_RIGHT.items() if d[3] & m}
    btn |= {n for m, n in BTN_SHARED.items() if d[4] & m}
    btn |= {n for m, n in BTN_LEFT.items() if d[5] & m}
    lx, ly = _triplet(d, 6)
    rx, ry = _triplet(d, 9)
    return {"buttons": frozenset(btn), "lx": lx, "ly": ly, "rx": rx, "ry": ry}


def to_gc(v: float) -> int:
    return max(-127, min(127, round(v * GC_SCALE)))


def make_pad(rep: dict, left: StickCal, right: StickCal, t: float, offset=(0, 0, 0, 0),
             wireless: bool = False) -> PadState:
    ax = to_gc(left.x.normalize(rep["lx"])) - offset[0]
    ay = to_gc(left.y.normalize(rep["ly"])) - offset[1]
    cx = to_gc(right.x.normalize(rep["rx"])) - offset[2]
    cy = to_gc(right.y.normalize(rep["ry"])) - offset[3]
    b = rep["buttons"]
    p = PadState(True, wireless, b, 128 + ax, 128 + ay, 128 + cx, 128 + cy,
                 255 if "L" in b else 0, 255 if "R" in b else 0, t)
    p.origin_set = True
    p.kind = "switchpro"
    p.raw12 = (rep["lx"], rep["ly"], rep["rx"], rep["ry"])
    return p


def subcommand(counter: int, cmd: int, args: bytes | list[int] = b"") -> bytes:
    pkt = bytes([0x01, counter & 0x0F] + NEUTRAL_RUMBLE + [cmd]) + bytes(args)
    return pkt + bytes(USB_REPORT_LEN - len(pkt))


def spi_read_args(addr: int, length: int) -> bytes:
    return addr.to_bytes(4, "little") + bytes([length])


def parse_spi_reply(d: bytes, addr: int, length: int) -> Optional[bytes]:
    """Réponse 0x21 à la sous-commande 0x10 : ack en 13, id en 14, adresse en 15..18, taille en 19."""
    if len(d) < 20 + length or d[0] != 0x21 or d[14] != 0x10:
        return None
    if int.from_bytes(d[15:19], "little") != addr or d[19] != length:
        return None
    return bytes(d[20:20 + length])


# ------------------------------------------------------------------ lecture
def _hid():
    try:
        import hid  # type: ignore  (paquet « hidapi »)
        return hid
    except Exception:
        return None


class SwitchProReader:
    """Thread de lecture. `on_state(PadState | None, statut)`."""

    def __init__(self, on_state: Callable[[Optional[PadState], str], None]):
        self._on_state = on_state
        self._stop = threading.Event()
        self._thread: Optional[threading.Thread] = None
        self._counter = 0
        self._offset = (0, 0, 0, 0)
        self._recenter = False
        self.name = "Switch Pro"

    def start(self) -> None:
        if self._thread and self._thread.is_alive():
            return
        self._stop.clear()
        self._thread = threading.Thread(target=self._run, name="switch-pro", daemon=True)
        self._thread.start()

    def stop(self) -> None:
        self._stop.set()
        if self._thread:
            self._thread.join(timeout=2.0)
        self._thread = None

    @property
    def running(self) -> bool:
        return bool(self._thread and self._thread.is_alive())

    def recenter(self) -> None:
        """Prend la position actuelle des sticks comme neutre (sticks lâchés)."""
        self._recenter = True

    # -- protocole --------------------------------------------------------
    def _write(self, dev, data: bytes) -> None:
        dev.write(list(data))

    def _read(self, dev, timeout_ms: int) -> bytes:
        return bytes(dev.read(USB_REPORT_LEN, timeout_ms) or b"")

    def _cmd80(self, dev, sub: int, timeout: float = 0.12) -> bool:
        self._write(dev, bytes([0x80, sub]) + bytes(USB_REPORT_LEN - 2))
        end = time.monotonic() + timeout
        while time.monotonic() < end:
            d = self._read(dev, 20)
            if len(d) >= 2 and d[0] == 0x81 and d[1] == sub:
                return True
        return False

    def _subcmd(self, dev, cmd: int, args: bytes = b"", timeout: float = 0.3) -> Optional[bytes]:
        self._counter = (self._counter + 1) & 0x0F
        self._write(dev, subcommand(self._counter, cmd, args))
        end = time.monotonic() + timeout
        while time.monotonic() < end:
            d = self._read(dev, 20)
            if len(d) > 14 and d[0] == 0x21 and d[14] == cmd:
                return d
        return None

    def _spi(self, dev, addr: int, length: int) -> Optional[bytes]:
        for _ in range(3):
            r = self._subcmd(dev, 0x10, spi_read_args(addr, length))
            data = parse_spi_reply(r, addr, length) if r else None
            if data is not None:
                return data
        return None

    def _init(self, dev) -> tuple[StickCal, StickCal, bool]:
        usb = self._cmd80(dev, 0x01)                 # état : ne répond qu'en USB
        if usb:
            self._cmd80(dev, 0x02)                   # handshake
            self._cmd80(dev, 0x03)                   # 3 Mbit/s
            self._cmd80(dev, 0x02)
            self._write(dev, bytes([0x80, 0x04]) + bytes(USB_REPORT_LEN - 2))  # plus de timeout USB
            time.sleep(0.02)
        left = right = None
        user = self._spi(dev, 0x8010, 0x16)          # calibration de l'utilisateur, si elle existe
        if user:
            if user[0:2] == b"\xB2\xA1":
                left = decode_stick_cal(user[2:11], left=True)
            if user[11:13] == b"\xB2\xA1":
                right = decode_stick_cal(user[13:22], left=False)
        fac = self._spi(dev, 0x603D, 0x12)           # calibration d'usine
        if fac:
            left = left or decode_stick_cal(fac[0:9], left=True)
            right = right or decode_stick_cal(fac[9:18], left=False)
        self._subcmd(dev, 0x03, b"\x30")             # rapports complets 0x30
        self._subcmd(dev, 0x30, b"\x01")             # LED du joueur 1
        return left or DEFAULT_CAL, right or DEFAULT_CAL, not usb

    def _open(self, hid):
        for info in hid.enumerate(VID, 0):
            pid = info.get("product_id")
            if pid in PIDS:
                dev = hid.device()
                try:
                    dev.open_path(info["path"])
                except (OSError, IOError):
                    continue
                prod = (info.get("product_string") or "").strip()
                self.name = prod or PIDS[pid]
                return dev
        return None

    def _run(self) -> None:
        hid = _hid()
        if hid is None:
            self._on_state(None, "hidapi absent (pip install hidapi)")
            return
        last = ""
        while not self._stop.is_set():
            dev = self._open(hid)
            if dev is None:
                if last != "absent":
                    self._on_state(None, "Manette Switch Pro non détectée")
                    last = "absent"
                self._stop.wait(1.5)
                continue
            try:
                left, right, wireless = self._init(dev)
                last = ""
                self._on_state(None, f"{self.name} : connexion…")
                silent_since = time.monotonic()
                while not self._stop.is_set():
                    d = self._read(dev, 100)
                    now = time.perf_counter()
                    rep = parse_input_report(d) if d else None
                    if rep is None or d[0] != 0x30:
                        if time.monotonic() - silent_since > 2.0:
                            raise OSError("plus de rapports")
                        continue
                    silent_since = time.monotonic()
                    if self._recenter:
                        self._recenter = False
                        base = make_pad(rep, left, right, now)
                        self._offset = tuple(v + o for v, o in zip(
                            (base.ax - 128, base.ay - 128, base.cx - 128, base.cy - 128), self._offset))
                    pad = make_pad(rep, left, right, now, self._offset, wireless)
                    self._on_state(pad, f"{self.name} connectée ({'Bluetooth' if wireless else 'USB'})")
            except (OSError, IOError, ValueError) as e:
                self._on_state(None, f"{self.name} déconnectée ({e})")
                self._stop.wait(1.0)
            finally:
                try:
                    dev.close()
                except Exception:
                    pass
