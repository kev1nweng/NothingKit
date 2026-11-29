#!/usr/bin/env python3
"""
Writes sksl/sf_gather.sksl: the disc gather unrolled over the disc's 8-fold symmetry. Quads (2×2
texels, already averaged by sf_half) at offsets 2·(±i, ±j) and 2·(±j, ±i) share one weight,
clamp(H − √(i² + j²), 0, 1) with H = (R + 1) / 2, so each group of 4 or 8 taps costs one weight and
no per-tap math besides the read. It must fit in the stock up-sample shader's 1093 bytes.
"""
import math
from pathlib import Path

R_MAX = 12.0  # gather texels at 1/4: 48 px, the shade's blur radius 102
H_MAX = (R_MAX + 1) / 2

groups = []
for j in range(0, 8):
    for i in range(0, j + 1):
        k = math.hypot(i, j)
        if k < H_MAX and (i, j) != (0, 0):
            groups.append((k, i, j))
groups.sort()

def num(v, digits=2):
    s = f"{v:.{digits}f}".rstrip("0").rstrip(".")
    return s if "." in s else s + "."

# Offsets in quads (×2 in g), distances to 0.05 quad: enough for the edge's antialiasing ramp.
calls = "".join(f"S+=g({num(i)},{num(j)},{num(k, 1)});" for k, i, j in groups)
src = (
    "uniform shader child;uniform float in_blurOffset;uniform float in_crossFade;uniform float in_weightedCrossFade;"
    "half3 e(float2 p){half3 y=child.eval(p).rgb;y*=y;return y/(1.-.6*max(max(y.r,y.g),y.b));}"
    # 4 taps at ±p and ±p rotated 90°, plus the mirrored 4 unless the group lies on an axis or diagonal.
    "float2 x;float H;"
    "half4 g(float u,float v,float k){float w=clamp(H-k,0.,1.);if(w<=0.)return half4(0.);"
    "float2 p=float2(u,v)*2.,q=float2(-v,u)*2.;half3 s=e(x+p)+e(x-p)+e(x+q)+e(x-q);float n=4.;"
    "if(u>0.&&u<v){p=p.yx;q=float2(-u,v)*2.;s+=e(x+p)+e(x-p)+e(x+q)+e(x-q);n=8.;}"
    "return half4(s*half(w),half(n*w));}"
    "half4 main(float2 xy){x=xy;float a=in_crossFade;"
    f"H=min(.815*a*sqrt(in_blurOffset*in_blurOffset+.5),{num(R_MAX)})*.5+.5;"
    # The center quad through g: four identical reads, which the compiler merges.
    "half4 S=g(0.,0.,0.)*.25;"
    + calls +
    "half3 c=S.rgb/S.a;c=sqrt(c/(1.+.6*max(max(c.r,c.g),c.b)));return half4(c*half(a),half(a));}\n"
)
Path(__file__).with_name("sksl").joinpath("sf_gather.sksl").write_text(src)
print(f"{len(src)} bytes (limit 1093), {len(groups)} groups")
