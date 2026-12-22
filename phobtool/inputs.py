"""Toutes les sources de manettes réunies : adaptateur GameCube (ports 1 à 4) + manette Switch Pro / ProGCC
en mode Switch (5e entrée). Même interface que AdapterReader pour la fenêtre principale."""
from __future__ import annotations

import threading
from typing import Callable, Optional

from .adapter import AdapterReader, PadState
from .switchpro import SwitchProReader

SWITCH_PORT = 4
PORT_COUNT = 5


class InputHub:
    def __init__(self, on_state: Callable[[Optional[list[PadState]], str], None]):
        self._on_state = on_state
        self._lock = threading.Lock()
        self._gc: Optional[list[PadState]] = None
        self._gc_status = "Adaptateur GameCube non détecté"
        self._pro: Optional[PadState] = None
        self._pro_status = "Manette Switch Pro non détectée"
        self.adapter = AdapterReader(self._on_gc)
        self.switch = SwitchProReader(self._on_pro)

    # -- API identique à AdapterReader -------------------------------------
    def start(self) -> None:
        self.adapter.start()
        self.switch.start()

    def stop(self) -> None:
        self.adapter.stop()
        self.switch.stop()

    @property
    def running(self) -> bool:
        return self.adapter.running or self.switch.running

    def set_rumble(self, port: int, on: bool) -> None:
        if port < 4:
            self.adapter.set_rumble(port, on)

    def recenter(self, port: Optional[int] = None) -> None:
        if port is None or port < 4:
            self.adapter.recenter(port)
        if port is None or port == SWITCH_PORT:
            self.switch.recenter()

    @property
    def origins(self):
        return self.adapter.origins

    # -- fusion ------------------------------------------------------------
    def _on_gc(self, pads: Optional[list[PadState]], status: str) -> None:
        with self._lock:
            self._gc, self._gc_status = pads, status
        self._emit()

    def _on_pro(self, pad: Optional[PadState], status: str) -> None:
        with self._lock:
            self._pro, self._pro_status = pad, status
        self._emit()

    def _emit(self) -> None:
        with self._lock:
            gc, pro = self._gc, self._pro
            status = self._gc_status
            if pro is not None:
                status = f"{status} · {self._pro_status}"
        if gc is None and pro is None:
            self._on_state(None, status)
            return
        pads = list(gc) if gc is not None else [PadState() for _ in range(4)]
        pads.append(pro if pro is not None else PadState())
        self._on_state(pads, status)
