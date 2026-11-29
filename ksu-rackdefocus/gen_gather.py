#!/usr/bin/env python3
"""
Writes sksl/sf_gather.sksl: the disc gather unrolled over the disc's 8-fold symmetry. Quads (2×2
texels, already averaged by sf_half) at offsets 2·(±i, ±j) and 2·(±j, ±i) share one weight per
channel, clamp(H − √(i² + j²), 0, 1) with H = (R + 1) / 2, so each group of 4 or 8 taps costs one
weight vector and no per-tap math besides the read.

Axial chromatic aberration: red's disc is (1 + CA)× green's, blue's (1 − CA)×; each tap is still read
once. The shader is longer than the stock one it replaces, so patch.py moves it into the free space
after the first read-only segment.
"""
import math
from pathlib import Path

R_MAX = 12.0  # green disc radius in 1/4 texels: 48 px, the shade's blur radius 102
CA = 0.1
H_MAX = (R_MAX * (1 + CA) + 1) / 2  # red's disc reaches furthest

groups = []
for j in range(0, 16):
    for i in range(0, j + 1):
        k = math.hypot(i, j)
        if k < H_MAX and (i, j) != (0, 0):
            groups.append((k, i, j))
groups.sort()


def num(v, digits=3):
    s = f"{v:.{digits}f}".rstrip("0").rstrip(".")
    return s if "." in s else s + "."


calls = "\n".join(f"g({num(i)},{num(j)},{num(k)});" for k, i, j in groups)
src = f"""uniform shader child;
uniform float in_blurOffset;
uniform float in_crossFade;
uniform float in_weightedCrossFade;
float2 x;
float3 H;
half3 S;
float3 W;
half3 e(float2 p){{half3 y=child.eval(p).rgb;y*=y;return y/(1.-.6*max(max(y.r,y.g),y.b));}}
void g(float u,float v,float k){{
float3 w=clamp(H-k,0.,1.);
if(w.r<=0.)return;
float2 p=float2(u,v)*2.,q=float2(-v,u)*2.;
half3 s=e(x+p)+e(x-p)+e(x+q)+e(x-q);
float n=4.;
if(u>0.&&u<v){{p=p.yx;q=float2(-u,v)*2.;s+=e(x+p)+e(x-p)+e(x+q)+e(x-q);n=8.;}}
S+=s*half3(w);
W+=n*w;}}
half4 main(float2 xy){{
x=xy;
float a=in_crossFade;
float R=min(.815*a*sqrt(in_blurOffset*in_blurOffset+.5),{num(R_MAX)});
H=R*float3({num(1 + CA)},1.,{num(1 - CA)})*.5+.5;
W=min(H,1.);
S=e(x)*half3(W);
{calls}
half3 c=S/half3(W);
c=sqrt(c/(1.+.6*max(max(c.r,c.g),c.b)));
return half4(c*half(a),half(a));}}
"""
Path(__file__).with_name("sksl").joinpath("sf_gather.sksl").write_text(src)
print(f"{len(src)} bytes, {len(groups)} groups, CA {CA}")
