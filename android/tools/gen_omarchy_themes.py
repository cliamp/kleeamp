#!/usr/bin/env python3
"""Regenerate OmarchyThemes.kt from the themes Omarchy ships.

Reads every <theme>/colors.toml in the Omarchy theme directory (default
/usr/share/omarchy/themes) and writes the 32-role KleeampPalette table the
Android client uses. Every role is either read straight from colors.toml or
derived by one of the rules documented below; nothing is hand-tuned.

  python3 android/tools/gen_omarchy_themes.py
  python3 android/tools/gen_omarchy_themes.py --themes ~/.config/omarchy/themes
  python3 android/tools/gen_omarchy_themes.py --out /tmp/OmarchyThemes.kt
"""

from __future__ import annotations

import argparse
import colorsys
import glob
import math
import os
import tomllib
from pathlib import Path

DEFAULT_THEMES = "/usr/share/omarchy/themes"
ROLES = [
    "canvas", "ground", "groundScope", "groundLock", "panel", "panelRaised",
    "hairline", "hairlineRegion", "frameBorder",
    "ink", "inkBright", "inkSecondary", "inkTertiary", "inkFaint",
    "accent", "accentBright", "accentBevel", "onAccent", "accentWash",
    "amber", "destructive", "destructiveInk",
    "keyFace", "keyBorder", "keyBevel", "chipBorder", "track", "unlit", "peak",
    "artA", "artB", "artBorder",
]


# --- sRGB / oklab conversions -------------------------------------------------

def srgb_to_linear(c: float) -> float:
    c /= 255
    return c / 12.92 if c <= 0.04045 else ((c + 0.055) / 1.055) ** 2.4


def linear_to_srgb(c: float) -> float:
    c = max(0.0, min(1.0, c))
    return 12.92 * c if c <= 0.0031308 else 1.055 * (c ** (1 / 2.4)) - 0.055


def hex_rgb(h: str) -> tuple[int, int, int]:
    h = h.lstrip("#")
    return tuple(int(h[i:i + 2], 16) for i in (0, 2, 4))


def rgb_hex(rgb) -> str:
    return "#%02X%02X%02X" % tuple(
        int(round(max(0.0, min(1.0, c)) * 255)) for c in rgb
    )


def rgb_to_oklab(rgb) -> tuple[float, float, float]:
    r, g, b = (srgb_to_linear(c) for c in rgb)
    l = 0.4122214708 * r + 0.5363325363 * g + 0.0514459929 * b
    m = 0.2119034982 * r + 0.6806995451 * g + 0.1073969566 * b
    s = 0.0883024619 * r + 0.2817188376 * g + 0.6299787005 * b
    l_, m_, s_ = l ** (1 / 3), m ** (1 / 3), s ** (1 / 3)
    return (
        0.2104542553 * l_ + 0.7936177850 * m_ - 0.0040720468 * s_,
        1.9779984951 * l_ - 2.4285922050 * m_ + 0.4505937099 * s_,
        0.0259040371 * l_ + 0.7827717662 * m_ - 0.8086757660 * s_,
    )


def oklab_to_rgb(lab) -> tuple[float, float, float]:
    L, a, b = lab
    l_ = L + 0.3963377774 * a + 0.2158037573 * b
    m_ = L - 0.1055613458 * a - 0.0638541728 * b
    s_ = L - 0.0894841775 * a - 1.2914855480 * b
    l, m, s = l_ ** 3, m_ ** 3, s_ ** 3
    return (
        linear_to_srgb(4.0767416621 * l - 3.3077115913 * m + 0.2309699292 * s),
        linear_to_srgb(-1.2684380046 * l + 2.6097574011 * m - 0.3413193965 * s),
        linear_to_srgb(-0.0041960863 * l - 0.7034186147 * m + 1.7076147010 * s),
    )


def oklch(h: str) -> tuple[float, float, float]:
    L, a, b = rgb_to_oklab(hex_rgb(h))
    return L, math.hypot(a, b), math.degrees(math.atan2(b, a)) % 360


def oklch_hex(L: float, C: float, H: float) -> str:
    return rgb_hex(oklab_to_rgb(
        (L, C * math.cos(math.radians(H)), C * math.sin(math.radians(H)))
    ))


# --- colour operations --------------------------------------------------------

def mix(a: str, b: str, t: float) -> str:
    """Straight sRGB channel blend, the app's hairline/bevel language."""
    ca, cb = hex_rgb(a), hex_rgb(b)
    return rgb_hex([(x + (y - x) * t) / 255 for x, y in zip(ca, cb)])


def hsl(h: str) -> tuple[float, float, float]:
    r, g, b = (c / 255 for c in hex_rgb(h))
    return colorsys.rgb_to_hls(r, g, b)


def hsl_hex(h: float, l: float, s: float) -> str:
    r, g, b = colorsys.hls_to_rgb(h, max(0.0, min(1.0, l)), s)
    return rgb_hex((r, g, b))


def shift_lightness(h: str, delta: float) -> str:
    hue, l, s = hsl(h)
    return hsl_hex(hue, l + delta, s)


def luminance(h: str) -> float:
    r, g, b = (srgb_to_linear(c) for c in hex_rgb(h))
    return 0.2126 * r + 0.7152 * g + 0.0722 * b


def contrast(a: str, b: str) -> float:
    x, y = luminance(a), luminance(b)
    hi, lo = max(x, y), min(x, y)
    return (hi + 0.05) / (lo + 0.05)


def to_contrast(h: str, surface: str, target: float, up: bool | None = None) -> str:
    """Nudge oklch lightness only until `h` reaches `target` on `surface`."""
    L, C, H = oklch(h)
    if up is None:
        up = luminance(surface) < 0.5
    for _ in range(600):
        if contrast(oklch_hex(L, C, H), surface) >= target:
            break
        L += 0.0025 if up else -0.0025
        if not 0 <= L <= 1:
            break
    return oklch_hex(max(0.0, min(1.0, L)), C, H)


# --- palette ------------------------------------------------------------------

def palette(t: dict) -> dict[str, str | bool]:
    dark = t.get("mode", "dark") == "dark"
    bg = t["background"]
    dark_bg = t["dark_background"]
    darker = t["darker_background"]
    lighter = t["lighter_background"]
    fg = t["foreground"]
    bright_fg = t["bright_foreground"]

    panel = lighter
    accent_raw = t["accent"]
    accent = to_contrast(accent_raw, panel, 4.5)

    amber = to_contrast(t.get("orange") or t["yellow"], panel, 4.5)
    red = t["red"]
    destructive_ink = to_contrast(t.get("bright_red") or red, panel, 4.5)

    accent_bright = shift_lightness(accent_raw, 0.10 if dark else -0.08)
    accent_bevel = shift_lightness(accent_raw, -0.14)

    if dark:
        on_accent = darker if luminance(accent_raw) > 0.43 else to_contrast(
            fg, accent, 4.5, up=False
        )
        key_face = panel
        key_bevel = darker
    else:
        on_accent = fg
        key_face = bg
        key_bevel = mix(bg, fg, 0.13)

    return {
        "dark": dark,
        "canvas": darker,
        "ground": bg,
        "groundScope": dark_bg,
        "groundLock": darker,
        "panel": panel,
        "panelRaised": mix(bg, lighter, 0.60),
        "hairline": mix(bg, fg, 0.11),
        "hairlineRegion": mix(bg, fg, 0.18),
        "frameBorder": mix(bg, fg, 0.30),
        "ink": fg,
        "inkBright": bright_fg,
        "inkSecondary": to_contrast(t["dark_foreground"], panel, 5.8),
        "inkTertiary": to_contrast(t["muted"], panel, 5.2),
        "inkFaint": to_contrast(t["selection"], panel, 4.5),
        "accent": accent,
        "accentBright": accent_bright,
        "accentBevel": accent_bevel,
        "onAccent": on_accent,
        "accentWash": mix(bg, accent_raw, 0.16),
        "amber": amber,
        "destructive": red,
        "destructiveInk": destructive_ink,
        "keyFace": key_face,
        "keyBorder": mix(bg, fg, 0.24),
        "keyBevel": key_bevel,
        "chipBorder": mix(bg, fg, 0.19),
        "track": mix(bg, fg, 0.15),
        "unlit": mix(bg, accent_raw, 0.16),
        "peak": bright_fg,
        "artA": mix(bg, fg, 0.07),
        "artB": mix(bg, fg, 0.035),
        "artBorder": mix(bg, fg, 0.19),
    }


HEADER = """package stream.kleeamp.mobile.theme

import androidx.compose.ui.graphics.Color

/**
 * GENERATED from the colors.toml of every theme Omarchy ships in
 * /usr/share/omarchy/themes by tools/gen_omarchy_themes.py. Regenerate rather
 * than hand-edit.
 *
 * A colors.toml gives grounds, inks and a palette of hues; the app also needs
 * hairlines, bevels, chip borders and meter cells, so those are derived by
 * blending ground toward ink at fixed ratios. That keeps each theme internally
 * consistent and preserves the hairline-and-bevel language whatever colours it
 * is wearing.
 *
 * Several values are computed rather than read. accent, amber and destructiveInk
 * are nudged in oklch lightness only until they reach 4.5:1 against the panel,
 * because those roles carry text or glyphs on that surface. ink-on-accent comes
 * from the raw accent's own luminance: a pale accent takes the canvas, a darker
 * one takes the ink darkened to 4.5:1. Unlit meter cells are the ground blended
 * slightly toward the accent, so the brick grid belongs to the theme instead of
 * sitting on it as a grey overlay. The ink ramp comes from the theme's own
 * dark_foreground, muted and selection at 5.8:1, 5.2:1 and 4.5:1 on the panel.
 */
"""


def render(themes: dict[str, dict]) -> str:
    lines = [HEADER.rstrip(), "val OmarchyPalettes: Map<String, KleeampPalette> = mapOf("]
    names = sorted(themes)
    for index, name in enumerate(names):
        p = palette(themes[name])
        lines.append(f'    "{name}" to KleeampPalette(')
        lines.append(f"        dark = {'true' if p['dark'] else 'false'},")
        for role in ROLES:
            lines.append(f"        {role} = Color(0xFF{str(p[role]).lstrip('#').upper()}),")
        lines.append("    )" + ("," if index != len(names) - 1 else ""))
    lines.append(")")
    lines.append("")
    lines.append("/** Theme keys, alphabetical, as the settings list shows them. */")
    lines.append("val OmarchyThemeKeys: List<String> = OmarchyPalettes.keys.sorted()")
    return "\n".join(lines) + "\n"


def device_compatibles() -> set[str]:
    """The device-tree strings Omarchy uses to gate hardware-specific themes."""
    for source in ("/proc/device-tree/compatible", "/sys/firmware/devicetree/base/compatible"):
        try:
            data = Path(source).read_bytes()
        except OSError:
            continue
        return {
            part.decode(errors="replace").strip().lower()
            for part in data.split(b"\0")
            if part.strip()
        }
    return set()


def hardware_available(directory: str, compatibles: set[str]) -> bool:
    """A theme with a `hardware` file is only offered on matching machines."""
    hardware = Path(directory) / "hardware"
    if not hardware.is_file():
        return True
    try:
        wanted = {
            line.strip().lower()
            for line in hardware.read_text().splitlines()
            if line.strip()
        }
    except OSError:
        return False
    return bool(wanted & compatibles)


def load(themes_dir: str) -> dict[str, dict]:
    themes: dict[str, dict] = {}
    compatibles = device_compatibles()
    skipped: list[str] = []
    for directory in sorted(glob.glob(os.path.join(themes_dir, "*"))):
        name = os.path.basename(directory)
        if not hardware_available(directory, compatibles):
            skipped.append(name)
            continue
        path = os.path.join(directory, "colors.toml")
        if os.path.isfile(path):
            with open(path, "rb") as handle:
                themes[name] = tomllib.load(handle)
    if not themes:
        raise SystemExit(f"no colors.toml found under {themes_dir}")
    if skipped:
        print(f"skipped hardware-only themes: {', '.join(skipped)}")
    return themes


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--themes", default=os.environ.get("OMARCHY_THEMES", DEFAULT_THEMES))
    parser.add_argument(
        "--out",
        default=str(
            Path(__file__).resolve().parents[1]
            / "app/src/main/java/stream/kleeamp/mobile/theme/OmarchyThemes.kt"
        ),
    )
    args = parser.parse_args()

    themes = load(args.themes)
    with open(args.out, "w") as handle:
        handle.write(render(themes))
    print(f"wrote {args.out} ({len(themes)} themes)")


if __name__ == "__main__":
    main()
