"""Suivi en direct de la calibration PhobGCC.

Reproduit la logique du firmware (common/stick.h, common/phobGCC.h, v0.29+) :

* Combo de départ (hors safe mode) : A+X+Y+L = stick analogique, A+X+Y+R = C-stick.
* Phase 1 – mesure, 32 étapes : étape paire = stick au neutre, étape impaire =
  stick poussé dans une encoche. Ordre défini par _calOrder. A (ou L/R) valide,
  Z annule, Start saute directement à la phase 2 (réutilise les points mémorisés).
* Phase 2 – ajustement des encoches (12 encoches, _notchAdjOrder) : X/Y tournent
  l'angle de l'encoche, B le réinitialise, A passe à la suivante. Les encoches
  tertiaires non mesurées sont sautées par le firmware.

Pendant toute la calibration le firmware affiche la position cible sur
*l'autre* stick. On s'en sert pour se resynchroniser : l'appli n'a pas besoin
de deviner, elle lit ce que la manette lui montre.

Entrée en calibration : le firmware appelle freezeSticks(2000) dès que le combo
est complet. Pendant 2 s la manette envoie alors les 4 axes à 255 et aucun bouton.
C'est la seule preuve fiable que la calibration a démarré : le combo complet
n'apparaît presque jamais dans les rapports (la sortie est gelée dans la même
boucle), et une manette en safe mode ou d'origine ne gèle rien du tout.
"""
from __future__ import annotations

import math
from dataclasses import dataclass
from typing import Optional

from .adapter import PadState

NO_OF_NOTCHES = 16
NO_OF_CAL_POINTS = 32
NO_OF_ADJ_NOTCHES = 12
CAL_ORDER = [0, 1, 8, 9, 16, 17, 24, 25, 4, 5, 12, 13, 20, 21, 28, 29,
             2, 3, 6, 7, 10, 11, 14, 15, 18, 19, 22, 23, 26, 27, 30, 31]
NOTCH_ADJ_ORDER = [2, 6, 10, 14, 1, 3, 5, 7, 9, 11, 13, 15]
MAX_STICK_ANGLE = 0.4886921906  # 28°

NOTCH_NAMES = {
    0: "droite", 1: "encoche droite-haut (tertiaire)", 2: "diagonale haut-droite",
    3: "encoche haut-droite (tertiaire)", 4: "haut", 5: "encoche haut-gauche (tertiaire)",
    6: "diagonale haut-gauche", 7: "encoche gauche-haut (tertiaire)", 8: "gauche",
    9: "encoche gauche-bas (tertiaire)", 10: "diagonale bas-gauche",
    11: "encoche bas-gauche (tertiaire)", 12: "bas", 13: "encoche bas-droite (tertiaire)",
    14: "diagonale bas-droite", 15: "encoche droite-bas (tertiaire)",
}
ARROWS = {0: "→", 2: "↗", 4: "↑", 6: "↖", 8: "←", 10: "↙", 12: "↓", 14: "↘"}


def notch_angle(n: int) -> float:
    return n * math.pi / 8


def notch_target_xy(n: int) -> tuple[float, float]:
    """Position affichée par le firmware pour l'encoche n (calcStickValues)."""
    a = notch_angle(n)
    x = 100 * math.atan2(math.sin(MAX_STICK_ANGLE) * math.cos(a), math.cos(MAX_STICK_ANGLE)) / MAX_STICK_ANGLE
    y = 100 * math.atan2(math.sin(MAX_STICK_ANGLE) * math.sin(a), math.cos(MAX_STICK_ANGLE)) / MAX_STICK_ANGLE
    return x, y


def step_notch(step: int) -> Optional[int]:
    """Encoche visée à une étape (None = neutre)."""
    if 0 <= step < NO_OF_CAL_POINTS:
        p = CAL_ORDER[step]
        return p // 2 if p % 2 else None
    if NO_OF_CAL_POINTS <= step < NO_OF_CAL_POINTS + NO_OF_ADJ_NOTCHES:
        return NOTCH_ADJ_ORDER[step - NO_OF_CAL_POINTS]
    return None


def nearest_notch(x: float, y: float) -> int:
    a = math.atan2(y, x) % (2 * math.pi)
    return int(round(a / (math.pi / 8))) % NO_OF_NOTCHES


# étape de phase 1 où l'encoche n est mesurée
PHASE1_STEP_FOR_NOTCH = {CAL_ORDER[i] // 2: i for i in range(NO_OF_CAL_POINTS) if CAL_ORDER[i] % 2}
PHASE2_STEP_FOR_NOTCH = {n: NO_OF_CAL_POINTS + k for k, n in enumerate(NOTCH_ADJ_ORDER)}

IDLE, ARMED, FROZEN, MEASURE, ADJUST, DONE = "idle", "armed", "frozen", "measure", "adjust", "done"
UNLOCK, SAFE_FROZEN = "unlock", "safe_frozen"   # sécurité (safe mode) à désactiver avant la calibration
TARGET_CENTER_RADIUS = 25     # en dessous : la cible affichée est le neutre
TARGET_NOTCH_RADIUS = 60      # au-dessus : la cible affichée est une encoche
FREEZE_MIN = 250              # freezeSticks : les 4 axes sont envoyés à 255
COMBO_MEMORY = 1.5            # s : boutons du combo vus récemment avant le gel
CONFIRM_TIMEOUT = 0.6         # s : combo complet tenu sans gel = la manette n'a pas réagi
FALLBACK_RATE = 125.0         # Hz, pour dater les trames sans horodatage
# Sécurité (safe mode, active au branchement) : A+X+Y+Start tenu la désactive et gèle les sorties 2 s ;
# s'il est déjà désactivé, A+X+Y+Start la réactive et gèle 4 s. La durée du gel dit donc dans quel sens.
SAFE_UNLOCK_MAX_FREEZE = 3.0  # s
SAFE_NO_REACTION = 6.0        # s : A+X+Y+Start tenu sans gel


def is_frozen(pad: PadState) -> bool:
    """Signature de freezeSticks() du firmware PhobGCC."""
    return min(pad.ax, pad.ay, pad.cx, pad.cy) >= FREEZE_MIN and not pad.buttons


@dataclass
class Guidance:
    state: str
    step: int
    title: str
    detail: str
    target_xy: Optional[tuple[float, float]]   # cible en unités firmware (±100)
    progress: float                            # 0..1


class CalibrationTracker:
    def __init__(self, stick: str = "A"):
        self.stick = stick           # "A" = stick analogique, "C" = C-stick
        self.state = IDLE
        self.step = -1
        self._prev_buttons: frozenset = frozenset()
        self._last_target_kind: Optional[str] = None   # "center" | "notch"
        self._target_xy: Optional[tuple[float, float]] = None
        self._frozen_frames = 0
        self._center_frames = 0
        self._frames = 0
        self._seen: dict[str, float] = {}       # bouton -> dernier instant où il était tenu
        self._combo_since: Optional[float] = None
        self.error: Optional[str] = None        # combo sans réaction de la manette
        self.notice: Optional[str] = None       # ex. : stick corrigé d'après le combo réellement utilisé
        self.safe_off: Optional[bool] = None    # sécurité désactivée ? (None = inconnu)
        self._freeze_t0 = 0.0
        self._unlock_end: Optional[float] = None   # fin du gel qui vient de désactiver la sécurité
        self._safe_since: Optional[float] = None

    # ------------------------------------------------------------------
    def arm(self, stick: str) -> None:
        """Démarre le suivi : d'abord la sécurité, sauf si on l'a déjà vue se désactiver."""
        self.stick = stick
        self.state = ARMED if self.safe_off else UNLOCK
        self.step = -1
        self._last_target_kind = None
        self._center_frames = 0
        self._seen = {}
        self._combo_since = None
        self._safe_since = None
        self.error = None
        self.notice = None

    def controller_changed(self) -> None:
        """Manette débranchée ou changée : sa sécurité est de nouveau active."""
        self.safe_off = None

    def reset(self) -> None:
        self.state = IDLE
        self.step = -1

    @property
    def combo(self) -> tuple[str, ...]:
        return ("A", "X", "Y", "L") if self.stick == "A" else ("A", "X", "Y", "R")

    def _other_stick(self, pad: PadState) -> tuple[int, int]:
        # le firmware affiche sa cible en valeurs absolues (centre 128) : pas de correction du neutre
        return pad.raw_c_xy if self.stick == "A" else pad.raw_a_xy

    # ------------------------------------------------------------------
    def _now(self, pad: PadState) -> float:
        t = getattr(pad, "t", 0.0) or 0.0
        return t if t > 0 else self._frames / FALLBACK_RATE

    def _recent(self, name: str, now: float) -> bool:
        t = self._seen.get(name)
        return t is not None and now - t <= COMBO_MEMORY

    def _freeze_is_safe_toggle(self, now: float) -> bool:
        """Gel précédé de A+X+Y+Start (et pas de L/R plus récent) : bascule de la sécurité."""
        if not self._recent("S", now):
            return False
        ts = self._seen["S"]
        return ts >= max(self._seen.get("L", -1e9), self._seen.get("R", -1e9))

    def _arm_step(self, pad: PadState, now: float) -> None:
        if is_frozen(pad):
            # gel du firmware juste après A+X+Y : calibration (… +L/R, 2 s) ou bascule de la sécurité
            # (… +Start : 2 s si elle se désactive, 4 s si elle se réactive). Le dernier bouton n'apparaît pas
            # toujours dans les rapports (la sortie est gelée aussitôt) : la durée du gel tranche à la fin.
            back_to_back = self._unlock_end is not None and now - self._unlock_end < 0.3
            if not back_to_back and not all(self._recent(b, now) for b in ("A", "X", "Y")):
                return
            self._freeze_t0 = now
            if back_to_back:
                # A+X+Y+Start encore tenu à la fin du gel de 2 s : le firmware réactive aussitôt la sécurité
                self.state = SAFE_FROZEN
                self._unlock_end = None
                return
            self.error = None
            if self._freeze_is_safe_toggle(now):
                self.state = SAFE_FROZEN
                return
            tl, tr = self._seen.get("L", -1e9), self._seen.get("R", -1e9)
            if self._recent("L", now) or self._recent("R", now):
                real = "A" if tl > tr else "C"
                if real != self.stick:
                    self.notice = ("Combo du {} détecté : c'est lui que la manette calibre, l'appli suit "
                                   "ce stick.".format("stick analogique" if real == "A" else "C-stick"))
                    self.stick = real
            self.state = FROZEN
            self._frozen_frames = 0
            return
        if self._unlock_end is not None and now > self._unlock_end:
            self._unlock_end = None      # la manette a de nouveau répondu normalement après le gel
        for b in pad.buttons:
            self._seen[b] = now
        if self.state == UNLOCK:
            if pad.pressed("A", "X", "Y", "S"):
                if self._safe_since is None:
                    self._safe_since = now
                elif now - self._safe_since > SAFE_NO_REACTION:
                    self.error = ("La manette ne réagit pas à A+X+Y+Start : vérifie que c'est bien une PhobGCC, "
                                  "et que L et R ne sont pas enfoncés.")
            else:
                self._safe_since = None
            # combo de calibration tenu sans gel : la sécurité est encore active
            if pad.pressed("A", "X", "Y") and ("L" in pad.buttons or "R" in pad.buttons):
                if self._combo_since is None:
                    self._combo_since = now
                elif now - self._combo_since > CONFIRM_TIMEOUT:
                    self.error = ("La manette n'a pas réagi au combo de calibration : sa sécurité est active. "
                                  "Désactive-la d'abord.")
            else:
                self._combo_since = None
            return
        if pad.pressed(*self.combo):
            if self._combo_since is None:
                self._combo_since = now
            elif now - self._combo_since > CONFIRM_TIMEOUT:
                # la sécurité est sans doute active (manette rebranchée, ou jamais désactivée)
                self.safe_off = None
                self.state = UNLOCK
                self._combo_since = None
                self.error = ("La manette n'a pas réagi au combo de calibration : sa sécurité est active. "
                              "Désactive-la d'abord.")
        else:
            self._combo_since = None

    def _freeze_ended(self, pad: PadState, down: frozenset, now: float) -> None:
        relocked = now - self._freeze_t0 > SAFE_UNLOCK_MAX_FREEZE
        self._unlock_end = now if (self.state == SAFE_FROZEN and not relocked) else None
        self._seen = {}
        self._combo_since = None
        self._safe_since = None
        if relocked:
            self.safe_off = False
            self.state = UNLOCK
            self.notice = None
            self.error = ("La sécurité était déjà désactivée : cet appui sur A+X+Y+Start l'a réactivée (sticks "
                          "figés 4 secondes). Recommence, et relâche dès que les sticks se figent.")
        elif self.state == SAFE_FROZEN:
            self.safe_off = True
            self.state = ARMED
            self.notice = "✔ Sécurité désactivée."
            self.error = None
        else:
            # gel de 2 s après le combo de calibration : la calibration a démarré, la cible est le neutre
            self.safe_off = True
            self.state = MEASURE
            self.step = 0
            self._last_target_kind = "center"
            self._track(pad, down)

    def feed(self, pad: PadState) -> Guidance:
        self._frames += 1
        now = self._now(pad)
        held = pad.buttons
        down = held - self._prev_buttons
        self._prev_buttons = held

        if self.state in (ARMED, UNLOCK):
            self._arm_step(pad, now)
        elif self.state in (SAFE_FROZEN, FROZEN):
            self._frozen_frames += 1
            if not is_frozen(pad):
                self._freeze_ended(pad, down, now)
        elif self.state in (MEASURE, ADJUST):
            if not is_frozen(pad):
                self._track(pad, down)

        return self.guidance()

    def _track(self, pad: PadState, down: frozenset) -> None:
        ox, oy = self._other_stick(pad)
        r = math.hypot(ox, oy)
        kind = None
        if r < TARGET_CENTER_RADIUS:
            kind = "center"
        elif r > TARGET_NOTCH_RADIUS:
            kind = "notch"
        if kind:
            self._target_xy = (float(ox), float(oy))

        # indices fournis par les boutons
        if "S" in down and self.state == MEASURE:
            self.state = ADJUST
            self.step = NO_OF_CAL_POINTS
            self._last_target_kind = None
            return
        if "Z" in down:
            if self.state == MEASURE and self.step > 0:
                self.step = max(0, self.step - (2 if self.step % 2 == 0 else 3))
            elif self.state == ADJUST and self.step > NO_OF_CAL_POINTS:
                self.step -= 1
            self._last_target_kind = None
            return
        advanced = bool(down & {"A", "L", "R"})

        if self.state == MEASURE:
            if kind == "notch":
                n = nearest_notch(ox, oy)
                if self._last_target_kind == "notch" and self.step % 2 == 1 and advanced is False \
                        and PHASE1_STEP_FOR_NOTCH.get(n) != self.step:
                    # deux encoches de suite sans neutre : on est passé en phase 2
                    self.state = ADJUST
                    self.step = PHASE2_STEP_FOR_NOTCH.get(n, NO_OF_CAL_POINTS)
                elif self.step == NO_OF_CAL_POINTS - 1 and advanced:
                    self.state = ADJUST
                    self.step = PHASE2_STEP_FOR_NOTCH.get(n, NO_OF_CAL_POINTS)
                else:
                    self.step = PHASE1_STEP_FOR_NOTCH.get(n, self.step)
                self._last_target_kind = "notch"
            elif kind == "center":
                if self._last_target_kind == "notch" and self.step % 2 == 1:
                    self.step += 1
                self._last_target_kind = "center"
            if self.step >= NO_OF_CAL_POINTS:
                self.state = ADJUST
        elif self.state == ADJUST:
            if kind == "notch":
                self._center_frames = 0
                n = nearest_notch(ox, oy)
                if n in PHASE2_STEP_FOR_NOTCH:
                    self.step = PHASE2_STEP_FOR_NOTCH[n]
            elif kind == "center":
                # en phase 2 la cible n'est jamais au neutre : le firmware a terminé
                # (cas où les dernières encoches tertiaires ont été sautées)
                self._center_frames += 1
                if self._center_frames > 20:
                    self.state = DONE
                    return
            if advanced:
                last = self.step == NO_OF_CAL_POINTS + NO_OF_ADJ_NOTCHES - 1
                self.step += 1
                if last or self.step >= NO_OF_CAL_POINTS + NO_OF_ADJ_NOTCHES:
                    self.state = DONE

    # ------------------------------------------------------------------
    def guidance(self) -> Guidance:
        name = "stick analogique" if self.stick == "A" else "C-stick"
        other = "C-stick" if self.stick == "A" else "stick analogique"
        combo = "+".join(self.combo)
        if self.state == IDLE:
            return Guidance(IDLE, -1, "Prêt", "Choisis le stick à calibrer puis clique sur « Démarrer ».", None, 0.0)
        if self.state == UNLOCK:
            title = "1. Désactive la sécurité de la manette"
            detail = ("Maintiens A+X+Y+Start jusqu'à ce que les sticks se figent (1 à 3 secondes), "
                      "puis relâche tout de suite.\n"
                      f"Si la sécurité est déjà désactivée, lance directement la calibration avec {combo}.")
            if self.error:
                return Guidance(UNLOCK, -1, "⚠ " + title, self.error + "\n" + detail, None, 0.0)
            return Guidance(UNLOCK, -1, title, detail, None, 0.0)
        if self.state == SAFE_FROZEN:
            return Guidance(SAFE_FROZEN, -1, "La manette a réagi à A+X+Y+Start",
                            "Relâche les boutons. L'appli vérifie si la sécurité est désactivée…", None, 0.0)
        if self.state == ARMED:
            if self.error:
                return Guidance(ARMED, -1, "⚠ La manette n'a pas réagi", self.error +
                                f"\nRelâche tout, puis appuie de nouveau sur {combo}.", None, 0.0)
            return Guidance(ARMED, -1, f"2. Lance la calibration du {name}",
                            (self.notice + "\n" if self.notice else "") +
                            f"Sur la manette, appuie en même temps sur {combo}.\n"
                            "L'appli attend que la manette confirme (sticks figés 2 secondes) avant de te guider.",
                            None, 0.0)
        if self.state == FROZEN:
            return Guidance(FROZEN, -1, f"Calibration du {name} confirmée par la manette",
                            (self.notice + "\n" if self.notice else "") +
                            f"Relâche tous les boutons et laisse le {name} au neutre.", None, 0.0)
        if self.state == DONE:
            return Guidance(DONE, self.step, "Calibration terminée ✔",
                            "Le firmware a enregistré les points et les angles d'encoches. "
                            "Vérifie le résultat dans l'onglet test ou avec Visual Controller Test.", None, 1.0)

        notch = step_notch(self.step)
        total = NO_OF_CAL_POINTS + NO_OF_ADJ_NOTCHES
        prog = min(1.0, max(0.0, self.step / total))
        target = notch_target_xy(notch) if notch is not None else (0.0, 0.0)
        if self.state == MEASURE:
            if notch is None:
                title = f"Mesure {self.step + 1}/32 – neutre"
                detail = (f"Lâche le {name} pour qu'il revienne au centre, puis appuie sur A.\n"
                          "Z = annuler la dernière mesure · Start = sauter à l'ajustement des encoches.")
            else:
                arrow = ARROWS.get(notch, "")
                title = f"Mesure {self.step + 1}/32 – {NOTCH_NAMES[notch]} {arrow}"
                tert = notch % 2 == 1
                detail = (f"Pousse le {name} à fond dans l'encoche {NOTCH_NAMES[notch]} "
                          f"(cible affichée sur le {other}), maintiens-le et appuie sur A.")
                if tert:
                    detail += ("\nEncoche tertiaire : si ta gate n'en a pas, laisse le stick au neutre "
                               "et appuie sur A – elle sera ignorée.")
            return Guidance(MEASURE, self.step, title, detail, target, prog)

        k = self.step - NO_OF_CAL_POINTS + 1
        ideal = notch * 22.5 if notch is not None else 0.0
        title = f"Ajustement {k}/12 – {NOTCH_NAMES.get(notch, '?')} {ARROWS.get(notch, '')}"
        detail = (f"Bloque le {name} dans cette encoche. X/Y font tourner l'angle de sortie "
                  f"(objectif ≈ {ideal:.1f}°), B le remet à la valeur mesurée, A valide et passe à la suivante.")
        return Guidance(ADJUST, self.step, title, detail, target, prog)
