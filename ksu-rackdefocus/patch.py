#!/usr/bin/env python3
"""
Patches a SurfaceFlinger binary so KawaseBlurDualFilterV2 draws RackDefocus (see README.md).

Every patch site is found by content, never by a fixed offset, and must match exactly once;
anything unexpected aborts without writing, so an OS update can only lead to "no patch".

    patch.py <stock surfaceflinger> <output>
"""
import lzma
import struct
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
# Replaced in place (no longer than the stock text)…
SHADERS = [("quarter.sksl", "sf_quarter.sksl"), ("half.sksl", "sf_half.sksl"), ("stretch.sksl", "sf_genie.sksl")]
# …and moved: the up-sample shader is replaced by a longer one placed after the first segment.
MOVED = ("upsample.sksl", "sf_gather.sksl")


def fail(msg):
    sys.exit(f"patch.py: {msg}; nothing written")


def unique(data, needle, what):
    first = data.find(needle)
    if first < 0:
        fail(f"{what} not found")
    if data.find(needle, first + 1) >= 0:
        fail(f"{what} found more than once")
    return first


def sections(elf):
    shoff, = struct.unpack_from("<Q", elf, 0x28)
    shentsize, shnum, shstrndx = struct.unpack_from("<HHH", elf, 0x3A)
    raw = [struct.unpack_from("<IIQQQQIIQQ", elf, shoff + i * shentsize) for i in range(shnum)]
    names = raw[shstrndx][4]
    out = {}
    for s in raw:
        name = elf[names + s[0]:elf.index(b"\0", names + s[0])].decode()
        out[name] = s
    return out


def symbol(elf, wanted):
    """(address, size) of the function whose mangled name starts with [wanted], from .gnu_debugdata."""
    secs = sections(elf)
    if ".gnu_debugdata" not in secs:
        fail("no .gnu_debugdata (MiniDebugInfo)")
    s = secs[".gnu_debugdata"]
    mini = lzma.decompress(elf[s[4]:s[4] + s[5]])
    ms = sections(mini)
    symtab, strtab = ms[".symtab"], ms[".strtab"]
    hits = []
    for off in range(symtab[4], symtab[4] + symtab[5], 24):
        name_off, info, _, _, value, size = struct.unpack_from("<IBBHQQ", mini, off)
        name = mini[strtab[4] + name_off:mini.index(b"\0", strtab[4] + name_off)]
        if name.startswith(wanted) and info & 0xF == 2:  # STT_FUNC
            hits.append((value, size))
    if len(hits) != 1:
        fail(f"{wanted.decode()}: {len(hits)} symbols")
    return hits[0]


def vaddr_to_offset(elf, vaddr):
    phoff, = struct.unpack_from("<Q", elf, 0x20)
    phentsize, phnum = struct.unpack_from("<HH", elf, 0x36)
    for i in range(phnum):
        p_type, _, off, va, _, filesz, _, _ = struct.unpack_from("<IIQQQQQQ", elf, phoff + i * phentsize)
        if p_type == 1 and va <= vaddr < va + filesz:
            return vaddr - va + off
    fail(f"vaddr {vaddr:#x} not in a LOAD segment")


def offset_to_vaddr(elf, off):
    phoff, = struct.unpack_from("<Q", elf, 0x20)
    phentsize, phnum = struct.unpack_from("<HH", elf, 0x36)
    for i in range(phnum):
        p_type, _, p_off, va, _, filesz, _, _ = struct.unpack_from("<IIQQQQQQ", elf, phoff + i * phentsize)
        if p_type == 1 and p_off <= off < p_off + filesz:
            return off - p_off + va
    fail(f"offset {off:#x} not in a LOAD segment")


def first_load(elf):
    """(phdr offset, p_offset, p_vaddr, p_filesz, next LOAD's vaddr) of the first LOAD segment."""
    phoff, = struct.unpack_from("<Q", elf, 0x20)
    phentsize, phnum = struct.unpack_from("<HH", elf, 0x36)
    loads = []
    for i in range(phnum):
        ph = phoff + i * phentsize
        p_type, flags, p_off, va, _, filesz, memsz, _ = struct.unpack_from("<IIQQQQQQ", elf, ph)
        if p_type == 1:
            loads.append((va, ph, p_off, filesz, memsz, flags))
    loads.sort()
    va, ph, p_off, filesz, memsz, flags = loads[0]
    if filesz != memsz or flags != 4:  # PF_R only
        fail("first LOAD segment isn't plain read-only")
    return ph, p_off, va, filesz, loads[1][0]


def section_range(elf, name):
    s = sections(elf)[name]
    return s[4], s[3], s[5]  # sh_offset, sh_addr, sh_size


def fmov_imm(insn):
    """imm8 and Rd if [insn] is `fmov Sd, #imm`, else None."""
    if insn & 0xFFE01FE0 == 0x1E201000:
        return (insn >> 13) & 0xFF, insn & 0x1F
    return None


IMM_1_0, IMM_2_5, IMM_3_0, IMM_3_5, IMM_10_0 = 0x70, 0x04, 0x08, 0x0C, 0x24


# Step 6, per compiler output: (build, [(stock instruction, replacement or None to keep)]).
# Both leave: radius in uInverseDistanceStretchedX, crop left / top in uInverseDistanceStretchedY /
# uDistanceStretchedY, maxAmountX in uDistanceStretchedX, mappedChildBounds right / bottom in
# uDistDiffX / Y. x20 = the effect, at LayerSettings + 0x2a8.
NOP = 0xD503201F
SUB_X9 = 0xD10A2289  # sub x9, x20, #0x288 (LayerSettings + 0x20)
LDR_RADIUS = 0xBD405130  # ldr s16, [x9, #0x50]
LDR_AMOUNT = 0xBD401282  # ldr s2, [x20, #0x10] (maxAmountX)
LDP_CROP = 0x2D510D31  # ldp s17, s3, [x9, #0x88] (left, top)
STRETCH_VARIANTS = [
    ("Phone (3)", [
        (0x2D401A85, None),  # ldp s5, s6, [x20]
        (0x2D3E03A1, None),  # stp s1, s0, [x29, #-0x10]
        (0x52A7F008, SUB_X9),  # mov w8, #1.0
        (0xB81E43A8, LDR_RADIUS),  # stur w8, [x29, #-0x1c]
        (0x1E242842, LDR_AMOUNT),  # fadd s2, s2, s4
        (0x1E242863, LDP_CROP),  # fadd s3, s3, s4
        (0x2D3F17A6, None),  # stp s6, s5, [x29, #-8]
        (0xB90023E8, 0xBD0023F1),  # str w8, [sp, #0x20] → str s17
        (0x1E221882, 0xBD402280),  # fdiv s2 → ldr s0, [x20, #0x20] (right)
        (0x1E231883, 0xBD402681),  # fdiv s3 → ldr s1, [x20, #0x24] (bottom)
        (0x2D431E84, None),  # ldp s4, s7, [x20, #0x18]
        (0xAA1603F4, None),  # mov x20, x22
        (0xF8408E88, None),  # ldr x8, [x20, #8]!
        (0x1E251884, None),  # fdiv s4, s4, s5
        (0x1E3E1005, None),  # fmov s5, #-1.0
        (0x1E252840, 0xBC1E43B0),  # fadd s0 → stur s16, [x29, #-0x1c]
        (0x1E252861, NOP),  # fadd s1
    ]),
    ("Phone (3a) Lite", [
        (0x2D3D03A1, None),  # stp s1, s0, [x29, #-0x18]
        (0x2D401A85, None),  # ldp s5, s6, [x20]
        (0x1E3E1000, 0xBD402281),  # fmov s0 → ldr s1, [x20, #0x20] (right): x20 moves on below
        (0x52A7F008, SUB_X9),  # mov w8, #1.0
        (0x1E242842, LDR_AMOUNT),  # fadd s2, s2, s4
        (0x1E242863, LDP_CROP),  # fadd s3, s3, s4
        (0x2D3E17A6, None),  # stp s6, s5, [x29, #-0x10]
        (0xB81DC3A8, LDR_RADIUS),  # stur w8, [x29, #-0x24]
        (0x1E221882, 0xBC1DC3B0),  # fdiv s2 → stur s16, [x29, #-0x24]
        (0xB9002BE8, 0xBD002BF1),  # str w8, [sp, #0x28] → str s17
        (0x1E231883, 0xBD402680),  # fdiv s3 → ldr s0, [x20, #0x24] (bottom: the other order here)
        (0x2D431E84, None),  # ldp s4, s7, [x20, #0x18]
        (0xAA1603F4, None),  # mov x20, x22
        (0x1E202841, NOP),  # fadd s1
        (0xF8408E88, None),  # ldr x8, [x20, #8]!
        (0x1E251884, None),  # fdiv s4, s4, s5
        (0x1E202860, NOP),  # fadd s0
    ]),
]


def main():
    if len(sys.argv) != 3:
        sys.exit(__doc__)
    elf = bytearray(Path(sys.argv[1]).read_bytes())
    if elf[:4] != b"\x7fELF" or elf[4] != 2 or struct.unpack_from("<H", elf, 0x12)[0] != 183:
        fail("not an aarch64 ELF")

    # 1. The three V2 shaders, replaced in place (padded with spaces to the same length).
    for stock_name, new_name in SHADERS:
        stock = (HERE / "stock" / stock_name).read_bytes()
        new = (HERE / "sksl" / new_name).read_bytes()
        at = unique(elf, b"\0" + stock + b"\0", f"stock {stock_name}") + 1
        if len(new) > len(stock):
            fail(f"{new_name} is {len(new)} bytes, longer than the stock {len(stock)}")
        elf[at:at + len(stock)] = new + b" " * (len(stock) - len(new))

    # 1b. The gather shader doesn't fit the stock text's space. The static initializer builds the
    #     SkString as SkString(text, len): `adrp xN; add xN, xN, #lo; …; mov w1, #len`. Point it at
    #     a copy placed in the zero padding after the first (read-only) LOAD segment, which is
    #     grown to cover it.
    stock = (HERE / "stock" / MOVED[0]).read_bytes()
    new = (HERE / "sksl" / MOVED[1]).read_bytes()
    old_at = unique(elf, b"\0" + stock + b"\0", f"stock {MOVED[0]}") + 1
    old_va = offset_to_vaddr(elf, old_at)
    text_off, text_va, text_size = section_range(elf, ".text")
    words = struct.unpack_from(f"<{text_size // 4}I", elf, text_off)
    refs = []
    for n in range(len(words) - 6):
        w = words[n]
        if w & 0x9F000000 != 0x90000000:  # adrp
            continue
        rd = w & 0x1F
        pc = text_va + 4 * n
        imm = ((w >> 29) & 3) | (((w >> 5) & 0x7FFFF) << 2)
        if imm & (1 << 20):
            imm -= 1 << 21
        page = (pc & ~0xFFF) + (imm << 12)
        add = words[n + 1]
        if add & 0xFFC00000 != 0x91000000 or add & 0x1F != rd or (add >> 5) & 0x1F != rd:
            continue
        if page + ((add >> 10) & 0xFFF) != old_va:
            continue
        for m in range(n + 2, n + 6):
            if words[m] == 0x52800001 | (len(stock) << 5):  # movz w1, #len
                refs.append((n, m))
    if len(refs) != 1:
        fail(f"{MOVED[0]} constructor: {len(refs)} candidates")
    seg = first_load(elf)
    ph, p_off, p_va, p_filesz, next_va = seg
    if p_off != 0 or p_va != 0:
        fail("first LOAD segment isn't at offset 0")
    at = (p_filesz + 15) & ~15
    end = at + len(new) + 1
    if end > next_va or any(elf[p_filesz:end]):
        fail(f"no room after the first segment ({next_va - at} bytes free, {len(new) + 1} needed)")
    if len(new) > 0xFFFF:
        fail("gather shader longer than a movz immediate")
    elf[at:at + len(new)] = new
    elf[at + len(new)] = 0
    struct.pack_into("<QQ", elf, ph + 0x20, end, end)  # p_filesz, p_memsz
    n, m = refs[0]
    pc = text_va + 4 * n
    rd = words[n] & 0x1F
    delta = ((at & ~0xFFF) - (pc & ~0xFFF)) >> 12
    adrp = 0x90000000 | ((delta & 3) << 29) | (((delta >> 2) & 0x7FFFF) << 5) | rd
    add = 0x91000000 | ((at & 0xFFF) << 10) | (rd << 5) | rd
    struct.pack_into("<II", elf, text_off + 4 * n, adrp, add)
    struct.pack_into("<I", elf, text_off + 4 * m, 0x52800001 | (len(new) << 5))

    # 2. kScales {4, 8, 16, 32} → all 4: every intermediate surface stays at 1/4.
    at = unique(elf, struct.pack("<4f", 4, 8, 16, 32), "kScales")
    elf[at:at + 16] = struct.pack("<4f", 4, 4, 4, 4)

    # 3. generateTemporaryImage: filterDepth = min(3, radius·kInputScale / 2.5) → min(1, …), so one
    #    down and one up pass. Found as fmov #2.5 … fdiv … fmov #3.0 … fminnm inside the function.
    va, size = symbol(bytes(elf), b"_ZNK7android12renderengine4skia22KawaseBlurDualFilterV222generateTemporaryImageE")
    base = vaddr_to_offset(elf, va)
    insns = [struct.unpack_from("<I", elf, base + 4 * i)[0] for i in range(size // 4)]
    sites = []
    for i, insn in enumerate(insns):
        f = fmov_imm(insn)
        if not f or f[0] != IMM_2_5:
            continue
        window = insns[i + 1:i + 8]
        fdiv = any(w & 0xFFE0FC00 == 0x1E201800 for w in window)  # fdiv Sd, Sn, Sm
        for k, w in enumerate(window):
            g = fmov_imm(w)
            if fdiv and g and g[0] == IMM_3_0:
                # Phone (3a) Lite's build schedules nine unrelated instructions in between.
                for a in insns[i + 1 + k + 1:i + 1 + k + 13]:
                    if a & 0xFC000000 == 0x94000000:  # bl: the constant doesn't survive a call
                        break
                    if a & 0xFFE0FC00 == 0x1E207800 and g[1] in ((a >> 5) & 0x1F, (a >> 16) & 0x1F):
                        sites.append(i + 1 + k)  # fminnm Sd, Sn, Sm reading it
                        break
    if len(sites) != 1:
        fail(f"filter depth clamp: {len(sites)} candidates")
    at = base + 4 * sites[0]
    insn = insns[sites[0]]
    struct.pack_into("<I", elf, at, (insn & ~(0xFF << 13)) | (IMM_1_0 << 13))

    # 4. BlurFilter::drawBlurRegion samples the blurred image (and, below the cross-fade radius,
    #    the original input) with SkTileMode::kMirror. With a zoom scale < 1 (the shade zooms the
    #    content behind it out) the image no longer covers the region, and its left / right edges
    #    are filled with a mirrored copy. Both calls set the modes as `movz w1, #2; movz w2, #2`
    #    (kMirror) → #0 (kClamp): the blur's edge pixels are stretched instead.
    dva, dsize = symbol(bytes(elf), b"_ZN7android12renderengine4skia10BlurFilter14drawBlurRegionE")
    dbase = vaddr_to_offset(elf, dva)
    mirror = struct.pack("<II", 0x52800041, 0x52800042)
    tiles = [dbase + 4 * i for i in range(dsize // 4 - 1) if elf[dbase + 4 * i:dbase + 4 * i + 8] == mirror]
    if len(tiles) != 2:
        fail(f"drawBlurRegion mirror tile modes: {len(tiles)} candidates")
    for at in tiles:
        elf[at:at + 8] = struct.pack("<II", 0x52800001, 0x52800002)

    # 5. SkiaRenderEngine::onActiveDisplaySizeChanged sets Skia's GPU resource cache limit to
    #    bytesPerPixel × 3.5 × width × height (`fmov sN, #3.5`, then two fmuls): 3.5 full-screen
    #    surfaces. A frame with two blurs (the launcher's own blur regions under its one-layer
    #    blur) needs four full-screen snapshots, so the scratch cache thrashed and each frame
    #    allocated two new images, ≈4 ms each on Vulkan. A blur below the crossfade radius (the
    #    tail of every blur fading out, e.g. the last ≈110 ms of the home screen's blur at the end
    #    of an app close) renders the whole frame into a new offscreen surface and snapshots it
    #    (`drawLayersInternal`'s `requiresCompositionLayer`), two more screens: at 6.0 those
    #    frames allocated two images each again (≈5 ms, 3–4 dropped frames). 3.5 → 10.0.
    cva, csize = symbol(bytes(elf), b"_ZN7android12renderengine4skia16SkiaRenderEngine26onActiveDisplaySizeChangedE")
    cbase = vaddr_to_offset(elf, cva)
    cinsns = [struct.unpack_from("<I", elf, cbase + 4 * i)[0] for i in range(csize // 4)]
    limits = []
    for i, insn in enumerate(cinsns):
        f = fmov_imm(insn)
        if not f or f[0] != IMM_3_5:
            continue
        fmuls = sum(1 for w in cinsns[i + 1:i + 6] if w & 0xFFE0FC00 == 0x1E200800)  # fmul Sd, Sn, Sm
        if fmuls == 2:
            limits.append(i)
    if len(limits) != 1:
        fail(f"cache limit multiplier: {len(limits)} candidates")
    struct.pack_into("<I", elf, cbase + 4 * limits[0], (cinsns[limits[0]] & ~(0xFF << 13)) | (IMM_10_0 << 13))

    # 6. StretchShaderFactory::createSkShader derives every uniform from StretchEffect's width,
    #    height, vector and mappedChildBounds.left / top. The genie needs the rest raw:
    #    uDistanceStretchedX = maxAmountX, uDistDiffX/Y = mappedChildBounds.right / bottom.
    #    Rewrites the six fadd / fdiv that compute them (x20 = the effect, s0 / s1 already stored).
    gva, gsize = symbol(bytes(elf), b"_ZN7android12renderengine4skia20StretchShaderFactory14createSkShaderE")
    gbase = vaddr_to_offset(elf, gva)
    ginsns = [struct.unpack_from("<I", elf, gbase + 4 * i)[0] for i in range(gsize // 4)]
    hits = [(i, v) for v in STRETCH_VARIANTS for i in range(len(ginsns) - len(v[1]) + 1)
            if all(ginsns[i + k] == old for k, (old, _) in enumerate(v[1]))]
    if len(hits) != 1:
        fail(f"createSkShader uniform math: {len(hits)} candidates")
    i, (stretch_build, code) = hits[0]
    stretch_at = gva + 4 * i
    for k, (old, new) in enumerate(code):
        if new is not None:
            struct.pack_into("<I", elf, gbase + 4 * (i + k), new)

    # 7. LayerSnapshotBuilder::updateSnapshot: a child takes its parent's stretch only when its
    #    clientChanges has eStretchChanged, inherited through AFFECTS_CHILDREN, which lacks it, so a
    #    stretch on a task leash never reached its windows after the first frame. Adds bit 45 to
    #    the mask (movz/movk chain; the one with eAlpha, eReparent, eCornerRadius and
    #    eBackgroundBlurRadius set and eStretchChanged clear).
    uva, usize = symbol(bytes(elf), b"_ZN7android14surfaceflinger8frontend20LayerSnapshotBuilder14updateSnapshotE")
    ubase = vaddr_to_offset(elf, uva)
    uinsns = [struct.unpack_from("<I", elf, ubase + 4 * i)[0] for i in range(usize // 4)]
    need = 0x8 | 0x8000 | 0x80000000 | 0x80_00000000
    STRETCH = 1 << 45
    masks = []
    for i, w in enumerate(uinsns):
        if w & 0xFFE00000 != 0xD2800000:  # movz x, #imm (hw 0)
            continue
        rd = w & 0x1F
        val = (w >> 5) & 0xFFFF
        movks = {}
        for k in range(i + 1, min(i + 10, len(uinsns))):
            m = uinsns[k]
            if m & 0xFF800000 == 0xF2800000 and m & 0x1F == rd:  # movk x, #imm, lsl #hw
                hw = (m >> 21) & 3
                val |= ((m >> 5) & 0xFFFF) << (16 * hw)
                movks[hw] = k
        if 2 in movks and val & need == need and not val & STRETCH:
            masks.append((movks[2], val))
    if len(masks) != 1:
        fail(f"AFFECTS_CHILDREN mask: {len(masks)} candidates")
    k, val = masks[0]
    struct.pack_into("<I", elf, ubase + 4 * k, uinsns[k] | (0x2000 << 5))

    # 8. SkiaRenderEngine::createRuntimeEffectShader applies the stretch only to layers with a
    #    buffer, so a window's solid color layers (a SurfaceView's "Background for …") stayed an
    #    undeformed rect behind the genie. Drops the buffer check before the stretch.
    #    Phone (3): `ldur x8, [x29, #-0x48]` (buffer); `str x22, [x19]`; `cbz x8, skip`;
    #    `ldr x8, [x20]` (shader); `cbz x8`. Phone (3a) Lite: `ldr x10, [sp, #0x128]` (buffer);
    #    `ldr x9, [x20]` (shader); `cbz x10, skip`; `cbz x9, skip`; `ldr s0, [x25, #0x2b0]`.
    #    The buffer's cbz becomes a nop. Color layers then also reach the edge
    #    extension shader, which only moves sample points: a solid color stays the same.
    rva, rsize = symbol(bytes(elf), b"_ZN7android12renderengine4skia16SkiaRenderEngine25createRuntimeEffectShaderE")
    rbase = vaddr_to_offset(elf, rva)
    rinsns = [struct.unpack_from("<I", elf, rbase + 4 * i)[0] for i in range(rsize // 4)]
    checks = [i for i in range(len(rinsns) - 3)
              if rinsns[i] & 0xFF00001F == 0xB4000008  # cbz x8
              and rinsns[i - 2] == 0xF85B83A8  # ldur x8, [x29, #-0x48]
              and rinsns[i + 1] == 0xF9400288  # ldr x8, [x20]
              and rinsns[i + 2] & 0xFF00001F == 0xB4000008]
    checks += [i for i in range(2, len(rinsns) - 2)
               if rinsns[i] & 0xFF00001F == 0xB400000A  # cbz x10
               and rinsns[i - 2] == 0xF94097EA  # ldr x10, [sp, #0x128]
               and rinsns[i - 1] == 0xF9400289  # ldr x9, [x20]
               and rinsns[i + 1] & 0xFF00001F == 0xB4000009  # cbz x9, to the same place
               and (rinsns[i + 1] >> 5) & 0x7FFFF == ((rinsns[i] >> 5) & 0x7FFFF) - 1
               and rinsns[i + 2] == 0xBD42B320]  # ldr s0, [x25, #0x2b0] (the stretch vector)
    if len(checks) != 1:
        fail(f"stretch buffer check: {len(checks)} candidates")
    struct.pack_into("<I", elf, rbase + 4 * checks[0], 0xD503201F)

    # 9. LayerSnapshotBuilder::updateRoundedCorner (inlined twice in updateSnapshot): Android 17
    #    hands a child its parent's rounded corners only if the child's bounds overlap one of the
    #    parent's corner regions (childOverlapsParentCornerRegion). The genie's mark is a corner
    #    radius of a fraction of a px, so a child clear of the window's corners (a SurfaceView
    #    162 px under its top, bilibili's page and its black "Background for …" color layer) lost
    #    it and cut the mask in its own px, 131 px low: a black chin under the window, the icon at
    #    its top corners. Inheritance as in Android 16: `ldr s1, [x19, #0xe4]; ldr s3, [x19, #0xec];
    #    fcmp s1, s3; b.pl inherit; ldr s2, [x19, #0xe8]; ldr s4, [x19, #0xf0]; fcmp s2, s4;
    #    b.pl inherit` (the child crop's isEmpty → overlap) → the first fcmp becomes `b inherit`.
    def bpl_target(i):
        w = winsns[i]
        if w & 0xFF00001F != 0x54000005:  # b.pl
            return None
        imm = (w >> 5) & 0x7FFFF
        if imm & 0x40000:
            imm -= 0x80000
        return i + imm
    winsns = uinsns
    corner_sites = []
    for i in range(len(winsns) - 8):
        if (winsns[i:i + 3] == [0xBD40E661, 0xBD40EE63, 0x1E232020]
                and winsns[i + 4:i + 7] == [0xBD40EA62, 0xBD40F264, 0x1E242040]):
            t1, t2 = bpl_target(i + 3), bpl_target(i + 7)
            if t1 is not None and t1 == t2:
                corner_sites.append((i + 2, t1))
    if len(corner_sites) != 2:
        fail(f"rounded-corner overlap check: {len(corner_sites)} candidates")
    for i, t in corner_sites:
        struct.pack_into("<I", elf, ubase + 4 * i, 0x14000000 | ((t - i) & 0x3FFFFFF))

    Path(sys.argv[2]).write_bytes(elf)
    print(f"patched: shaders, kScales, depth clamp at {va + 4 * sites[0]:#x}, "
          f"edge clamp at {', '.join(hex(offset_to_vaddr(elf, t)) for t in tiles)}, "
          f"cache limit at {cva + 4 * limits[0]:#x}, stretch uniforms ({stretch_build}) at {stretch_at:#x}, "
          f"child mask {val:#x} at {uva + 4 * k:#x}, color stretch at {rva + 4 * checks[0]:#x}, "
          f"corner inheritance at {', '.join(hex(uva + 4 * i) for i, _ in corner_sites)}")


main()
