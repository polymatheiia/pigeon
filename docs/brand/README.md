# Pigeon logo

A standing pigeon in profile, filled with a gradient (slate-blue tail, blue, teal, magenta head and neck). No letter, no background.

| File | Use |
|---|---|
| `svg/pigeon.svg` | The logo. Gradient, transparent background, 1024 square. Master for everything else. |
| `svg/pigeon-white.svg`, `svg/pigeon-black.svg` | Single-colour versions. |
| `svg/app-icon-light.svg`, `svg/app-icon-dark.svg` | Bird on a full-bleed white / near-black square (`#14161C`). Let the platform round the corners. |
| `png/pigeon-{1024,512,256,128,64,48,32,16}.png` | The logo, transparent. |
| `png/app-icon-{light,dark}-{1024,512}.png` | App icon rasters. The 512 light one is the Play Store icon size. |
| `png/pigeon-{white,black}-512.png` | Single-colour rasters. |
| `favicon.ico` | 16, 32 and 48 px. |
| `android/ic_pigeon_foreground.xml` | Adaptive-icon foreground layer, 108dp, gradient, bird inside the 66dp safe zone. |
| `android/ic_pigeon_monochrome.xml` | Same shape in white: monochrome / themed-icon layer, or a foreground over a coloured background. |
| `android/ic_stat_pigeon.xml` | 24dp white notification small icon. |
| `build-logo.py` | Regenerates every file above (needs `rsvg-convert` and ImageMagick). |

Gradient stops, tail to head: `#4D5F94` 0, `#3B8FB5` 0.35, `#2FB3A3` 0.6, `#B0449C` 1. It runs from the bird's bottom-left to its top-right corner.

## Provenance

The outline is derived from "Pigeon silhouette design, pigeon logo, pigeon black icon" by Rashel on Vecteezy (https://www.vecteezy.com/vector-art/46333854-pigeon-silhouette-design-pigeon-logo-pigeon-black-icon), a Pro asset. The wing lines, neck marks and eye were redrawn. Vecteezy's licence allows logo use with a Pro licence but forbids redistributing the content or modified content as source files, so do not publish this folder in a public repo without a licence check. `source/pigeon-trace.svg` is the raw trace.
