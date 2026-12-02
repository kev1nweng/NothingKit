# Sarasa Gothic SC for Nothing OS (KernelSU module)

Font files for NothingKit's "“更纱黑体”系统字体" feature:
[Sarasa Gothic SC](https://github.com/be5invis/Sarasa-Gothic) 1.0.44, hinted TTF, all ten weights
(SIL Open Font License 1.1).

Apps load system fonts by file path, and KernelSU unmounts module mounts in non-root apps, so
`post-fs-data.sh` copies the fonts to `/data/fonts/nothingkit/` (owned by root, labelled
`font_data_file` like updatable system fonts) before zygote starts. When Sarasa is chosen
(`persist.sys.nk_font=sarasa`) it also bind-mounts a rewritten copy of
`/system/etc/font_fallback.xml` (Sarasa for `sans-serif` only) so the
zygote preloads it.
NothingKit then adds a "Sarasa Gothic" card to 设置 → 显示 → 默认字体; choose it and reboot.
Uninstalling removes the copied fonts and the choice.

## General Sans + Sarasa (personal builds)

With [General Sans](https://www.fontshare.com/fonts/general-sans) OTFs in `fonts/`, `sans-serif`
becomes General Sans and Sarasa becomes the `zh-Hans` fallback ahead of Noto CJK: Latin letters and
digits from General Sans, Han characters and fullwidth punctuation from Sarasa. General Sans is
under the ITF Free Font License, which forbids redistributing or modifying it, so it is never
downloaded by `build.sh` or shipped in releases: download it from Fontshare yourself and build with
`GENERAL_SANS_DIR=<unzipped folder> ksu-sarasa-font/build.sh`; keep that zip to yourself.

## Requirements

- NothingKit with "“更纱黑体”系统字体" on, scoped to 系统设置.

## Build

```sh
ksu-sarasa-font/build.sh   # needs gh and 7z; writes sarasa-font.zip (≈240 MB, stored)
```
