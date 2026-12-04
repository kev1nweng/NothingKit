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
SHADERS = [("quarter.sksl", "sf_quarter.sksl"), ("half.sksl", "sf_half.sksl")]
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


IMM_1_0, IMM_2_5, IMM_3_0, IMM_3_5, IMM_6_0 = 0x70, 0x04, 0x08, 0x0C, 0x18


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
                after = insns[i + 1 + k + 1:i + 1 + k + 3]
                if any(a & 0xFFE0FC00 == 0x1E207800 for a in after):  # fminnm Sd, Sn, Sm
                    sites.append(i + 1 + k)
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
    #    allocated two new images, ≈4 ms each on Vulkan. 3.5 → 6.0.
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
    struct.pack_into("<I", elf, cbase + 4 * limits[0], (cinsns[limits[0]] & ~(0xFF << 13)) | (IMM_6_0 << 13))

    Path(sys.argv[2]).write_bytes(elf)
    print(f"patched: shaders, kScales, depth clamp at {va + 4 * sites[0]:#x}, "
          f"edge clamp at {', '.join(hex(offset_to_vaddr(elf, t)) for t in tiles)}, "
          f"cache limit at {cva + 4 * limits[0]:#x}")


main()
