# NothingKit fonts (KernelSU module)

Font files for NothingKit's "Custom system fonts" (自定义系统字体) feature, two choices:

- **Sarasa Gothic** (更纱黑体): [Sarasa Gothic SC](https://github.com/be5invis/Sarasa-Gothic) 1.0.44,
  hinted TTF, all ten weights, for everything. Its curly quotes and middle dot (‘ ’ “ ” · • ‧) are
  full-width, as CJK text sets them, which left a CJK-wide gap after apostrophes in English
  (I’ ve); `proportional_quotes.py` copies Sarasa UI SC's proportional ones in, as stock Android
  draws them (from Roboto). Sarasa UI itself is not used: its digits are tabular.
- **Vellum** (素笺): [Geist Serif](https://github.com/vercel/geist-font) for Latin letters and digits,
  [Noto Serif SC](https://github.com/google/fonts/tree/main/ofl/notoserifsc) (variable, wght 200–900)
  for Chinese. Geist Serif ships only a Regular; `embolden.py` (FontForge) derives Medium, SemiBold
  and Bold by growing outlines with an elliptical nib, so stems thicken about three times as much
  as the hairlines (Bold: stems ×1.65, hairlines ×1.3), then maps baselines, x-height and cap height
  back to Regular's.

All fonts are under the SIL Open Font License 1.1.

Apps load system fonts by file path, and KernelSU unmounts module mounts in non-root apps, so
`post-fs-data.sh` copies the fonts to `/data/fonts/nothingkit/` (owned by root, labelled like system
fonts) before zygote starts. When a choice is set (`persist.sys.nk_font=sarasa` or `vellum`) it also
bind-mounts a rewritten copy of `/system/etc/font_fallback.xml` so the zygote preloads it: for
Sarasa, `sans-serif` is Sarasa; for Vellum, `sans-serif` is Geist Serif and Noto Serif SC is a
`zh-Hans` fallback ahead of Noto Sans CJK.
NothingKit adds both cards to 设置 → 显示 → 默认字体; choose one and reboot.
Uninstalling removes the copied fonts and the choice.

## Requirements

- NothingKit with "Custom system fonts" on, scoped to 系统设置.

## Build

```sh
ksu-sarasa-font/build.sh   # needs gh, 7z and fontforge; writes sarasa-font.zip (≈270 MB, stored)
```
