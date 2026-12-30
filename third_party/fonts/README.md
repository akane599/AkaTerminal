# Bundled fonts

AkaSSH bundles UI typefaces under `app/src/main/res/font/` and a default terminal typeface under `app/src/main/assets/fonts/`. Full license texts for every bundled font live in this folder and are packaged into the APK under `app/src/main/assets/licenses/` (`OFL-Archivo.txt`, `OFL-JetBrainsMono.txt`, and `LICENSE-NerdFonts.txt`) to satisfy SIL Open Font License 1.1 Condition 2 and third-party glyph attribution requirements.

## UI fonts (`app/src/main/res/font/`)

The app's UI fonts in `app/src/main/res/font/` are static instances of two variable fonts, both under the SIL Open Font License 1.1 (`OFL-Archivo.txt` and `OFL-JetBrainsMono.txt`).

| File | Source | Instance |
|---|---|---|
| `archivo_regular.ttf` | Archivo[wdth,wght].ttf, google/fonts `ofl/archivo` | wght 400, wdth 100 |
| `archivo_medium.ttf` | same | wght 500, wdth 100 |
| `archivo_semibold.ttf` | same | wght 600, wdth 100 |
| `archivo_semiexpanded_semibold.ttf` | same | wght 650, wdth 112 |
| `jetbrains_mono_regular.ttf` | JetBrainsMono[wght].ttf, google/fonts `ofl/jetbrainsmono` | wght 400 |
| `jetbrains_mono_semibold.ttf` | same | wght 600 |

Made on 2026-11-05 with fontTools: `fonttools varLib.instancer --static <font> wght=… wdth=…`, then `pyftsubset --layout-features='*' --unicodes='U+0000-024F,U+0300-036F,U+2000-206F,U+20AC,U+2122,U+2190-21FF,U+2212,U+2318,U+2325,U+2387,U+238B,U+23CE,U+2500-257F,U+25A0-25FF,U+2713'` (Latin, Latin Extended-A/B incl. Turkish, punctuation, arrows, box drawing, geometric shapes).

Under OFL the instances are Modified Versions; they keep the upstream names and copyright notices in their `name` tables and are distributed inside the APK alongside the full OFL 1.1 license texts in `assets/licenses/`.

## Default terminal font (`app/src/main/assets/fonts/font.ttf`)

| Field | Value |
|---|---|
| Asset path | `app/src/main/assets/fonts/font.ttf` |
| SFNT family / full name | `JetBrainsMono NF` (`JetBrainsMono Nerd Font` / `JetBrainsMono NF Regular`) |
| SFNT version string | `Version 2.304; ttfautohint (v1.8.4.7-5d5b);Nerd Fonts 3.2.1` |
| Upstream release | https://github.com/ryanoasis/nerd-fonts/releases/tag/v3.2.1 (`JetBrainsMono.zip` / `JetBrainsMonoNerdFont-Regular.ttf`) |
| Size (bytes) | `2285836` |
| SHA-256 | `a2f4268a1719b95d1f1448376173a42317919cb598423f18ea327eaca13dd916` |
| Base font license | SIL Open Font License 1.1 (`OFL-JetBrainsMono.txt`, Copyright 2020 The JetBrains Mono Project Authors) |
| Patcher & glyph-set notices | MIT + third-party glyph-set licenses (`LICENSE-NerdFonts.txt`, Nerd Fonts `v3.2.1`) |

`font.ttf` is the Nerd Fonts `v3.2.1` patched build of JetBrains Mono v2.304 containing the standard Nerd Fonts icon collections (Seti-UI + Custom, Devicons, Font Awesome, Font Awesome Extension, Material Design Icons, Weather Icons, Octicons, Powerline, Powerline Extra Symbols, IEC Power Symbols, Font Logos, Pomicons, and Codicons). See `LICENSE-NerdFonts.txt` and upstream `https://github.com/ryanoasis/nerd-fonts/blob/v3.2.1/license-audit.md` for per-glyph-set licensing details.
