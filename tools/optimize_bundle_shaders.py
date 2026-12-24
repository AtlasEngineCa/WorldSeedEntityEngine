"""Optimize merged native-bundle GLSL shaders without changing rendered output.

Targets both GPU vertex/fragment cost and SPIR-V Private-array overhead on Vulkan drivers:
1. Removes dead carrier tables (carrierNormalTags/carrierFaceVertices/carrierVertex,
   outlinePackedFaces in outline passes, outlineCornerVertex in entity passes) and compacts
   outlineDirectory in entity.vsh as well as rendertype_outline.vsh.
2. Replaces signed divisions/modulos in digit() and fragment texture lookups with bit ops.
3. Collapses repeated digit(8)/digit(31) reads in mapPose() from ~25 calls down to 2.
4. Moves bone-visibility, glow-mask and zero-area UV early-outs ahead of history/root reads.
5. Caches history-slot headers across the clock-base, selection and floor loops, fetching
   slot generations lazily on ties only.
6. Hoists loop-invariant window header/table metadata out of the bone hierarchy loop, skips
   unanimated bones immediately, decodes packed/expression channels with a single running
   cursor instead of O(9^2) rescans, and skips trig/scale math when identity.
7. Marks 100%-opaque non-flat cubes in rendertype_outline.vsh (outlineCube = -1) so
   rendertype_outline.fsh bypasses UV reconstruction and alpha-mask lookup on opaque cubes.
"""
from __future__ import annotations

import ast
import json
import math
import random
import re
import numpy as np
from PIL import Image

from carrier_directory import compact_outline_directory
import face_carrier
import flatten_bundle_shaders


def _function_span(source: str, start: int) -> tuple[int, int]:
    opening = source.index('{', start)
    depth = 1
    end = opening + 1
    while depth:
        depth += (source[end] == '{') - (source[end] == '}')
        end += 1
    if end < len(source) and source[end] == '\n':
        end += 1
    return start, end


def _strip_functions(source: str, pattern: str) -> str:
    regex = re.compile(pattern, re.M)
    while True:
        match = regex.search(source)
        if not match:
            return source
        start, end = _function_span(source, match.start())
        source = source[:start] + source[end:]


def _strip_dead_tables(source: str, outline: bool) -> str:
    # Old normal-grid carrier tables are never referenced after outlineVertex replaces carrierVertex.
    source = re.sub(r'^const uvec4 g\d+_carrier(?:NormalTags|FaceVertices)\[\]=[^;]+;\n', '', source, flags=re.M)
    source = _strip_functions(source, r'^int g\d+_carrierVertex\(\)')
    if outline:
        # Outline pass defines WSEE_OUTLINE_PASS and never calls face-packed lookups.
        source = re.sub(r'^const uvec4 g\d+_outlinePackedFaces\[\]=[^;]+;\n', '', source, flags=re.M)
        source = re.sub(r'^const vec3 (?:shared|g\d+)_outlineNormals\[\]=[^;]+;\n', '', source, flags=re.M)
        source = _strip_functions(source, r'^int g\d+_outlinePackedFaceVertex\([^)]*\)')
        source = _strip_functions(source, r'^int g\d+_outlineFaceVertex\([^)]*\)')
        source = re.sub(
            r'#ifdef WSEE_OUTLINE_PASS\n\s*(return g\d+_outlineCornerVertex\([^;]+;)\n#else\n[^#]*#endif\n',
            r'    \1\n',
            source,
        )
    else:
        source = _strip_functions(source, r'^int g\d+_outlineCornerVertex\([^)]*\)')
        source = re.sub(
            r'#ifdef WSEE_OUTLINE_PASS\n\s*return g\d+_outlineCornerVertex\([^;]+;\n#else\n([^#]*)#endif\n',
            r'\1',
            source,
        )
    return source


def _optimize_digit(source: str, banded: bool = False) -> str:
    match = re.search(
        r'int digit\(int index\) \{\n'
        r'    return int\(dot\(texelFetch\(Sampler0,ivec2\(index%128,index/128\),0\),(vec4\([^)]*\))\)\)&127;\n'
        r'\}', source)
    if not match:
        return source
    pixel = 'mapBandBase+index' if banded else 'index'
    new = (
        ('int mapBandBase=0;\n' if banded else '') +
        'int digit(int index) {\n'
        f'    int px={pixel};\n'
        f'    return int(dot(texelFetch(Sampler0,ivec2(px&127,px>>7),0),{match.group(1)}))&127;\n'
        '}\n'
        'int d2(int at){return digit(at)|(digit(at+1)<<7);}\n'
        'int d3(int at){return digit(at)|(digit(at+1)<<7)|(digit(at+2)<<14);}'
    )
    return source[:match.start()] + new + source[match.end():]


_DECODE_PACKED_AT = '''
float decodePackedAt(int mode,int narrow,inout int at,vec4 weights){
    int a=d3(at);
    if(mode==1){at+=3;return float(a-1048576)/16384.0;}
    ivec4 v;
    if(mode==2){v=ivec4(a,d3(at+3),d3(at+6),d3(at+9));at+=12;}
    else if(mode==3){v=ivec4(a,a+digit(at+3)-64,a+digit(at+4)-64,a+digit(at+5)-64);at+=6;}
    else if(mode==4){v=ivec4(a,a+d2(at+3)-8192,a+d2(at+5)-8192,a+d2(at+7)-8192);at+=9;}
    else {
        int d=narrow==1?a+d2(at+3)-8192:d3(at+3);
        v=ivec4(a,(2*a+d+1)/3,(a+2*d+1)/3,d);
        if(mode==5){int r=digit(at+6-narrow);v.y+=(r&7)-4;v.z+=((r>>3)&7)-4;at+=7-narrow;}
        else if(mode==6){v.y+=digit(at+6-narrow)-64;v.z+=digit(at+7-narrow)-64;at+=8-narrow;}
        else {at+=6-narrow;}
    }
    return dot(weights,(vec4(v)-1048576.0)/16384.0);
}
float decodePiecewiseAt(inout int at){
    int count=digit(at);
    int nextAt=at+(count==0?digit(at+1)*8-3:(count==1?4:count*5-3));
    int p=at+1;
    at=nextAt;
    if(count==0){
        int n=digit(p++);
        float value=float(d3(p)-1048576)/16384.0;p+=3;
        float halfBand=nativeStepBand?0.00048828125/piecewiseSpan:0.0;
        for(int k=1;k<n;k++){
            uint bits=uint(d3(p))|(uint(digit(p+3))<<21)|(uint(digit(p+4))<<28);p+=5;
            float threshold=uintBitsToFloat(bits),next=float(d3(p)-1048576)/16384.0;p+=3;
            if(piecewiseFraction<threshold-halfBand)return value;
            if(nativeStepBand && piecewiseFraction<threshold+halfBand)return (value+next)*0.5;
            value=next;
        }
        return value;
    }
    float previousTime=0.0,previous=float(d3(p)-1048576)/16384.0;p+=3;
    for(int k=1;k<count;k++){
        float nextTime=k==count-1?1.0:float(d2(p))/16383.0;
        if(k<count-1)p+=2;
        float next=float(d3(p)-1048576)/16384.0;p+=3;
        if(piecewiseFraction<=nextTime)return mix(previous,next,clamp((piecewiseFraction-previousTime)/(nextTime-previousTime),0.0,1.0));
        previous=next;previousTime=nextTime;
    }
    return previous;
}
'''


def _eval_glsl_expr(node: ast.AST, t: float) -> float:
    if isinstance(node, ast.Constant) and isinstance(node.value, (int, float)):
        return float(node.value)
    if isinstance(node, ast.Name) and node.id == 'animTime':
        return t
    if isinstance(node, ast.UnaryOp):
        v = _eval_glsl_expr(node.operand, t)
        if isinstance(node.op, ast.USub):
            return -v
        if isinstance(node.op, ast.UAdd):
            return v
    if isinstance(node, ast.BinOp):
        l = _eval_glsl_expr(node.left, t)
        r = _eval_glsl_expr(node.right, t)
        if isinstance(node.op, ast.Add):
            return l + r
        if isinstance(node.op, ast.Sub):
            return l - r
        if isinstance(node.op, ast.Mult):
            return l * r
        if isinstance(node.op, ast.Div):
            return l / r
    if isinstance(node, ast.Call) and isinstance(node.func, ast.Name) and len(node.args) == 1:
        v = _eval_glsl_expr(node.args[0], t)
        if node.func.id == 'sin':
            return math.sin(v)
        if node.func.id == 'cos':
            return math.cos(v)
        if node.func.id == 'radians':
            return math.radians(v)
    raise ValueError('unsupported')


def _fit_single_sinusoid(expr: str) -> tuple[float, float, float, float] | None:
    """If expr == bias + amp * sin(animTime * freq_rad + phase_rad) identically, return params."""
    m = re.findall(r'\b(sin|cos)\(radians\(([^()]*|\([^()]*\)|(?:\((?:[^()]|\([^()]*\))*\)))*\)\)', expr)
    if expr.count('sin(') + expr.count('cos(') != 1:
        return None
    try:
        tree = ast.parse(expr, mode='eval').body
    except SyntaxError:
        return None
    # Locate the unique sin/cos call node and extract its linear argument in animTime.
    trig_calls = [
        n for n in ast.walk(tree)
        if isinstance(n, ast.Call) and isinstance(n.func, ast.Name) and n.func.id in ('sin', 'cos')
    ]
    if len(trig_calls) != 1:
        return None
    call = trig_calls[0]
    try:
        arg0 = _eval_glsl_expr(call.args[0], 0.0)
        arg1 = _eval_glsl_expr(call.args[0], 1.0)
        arg2 = _eval_glsl_expr(call.args[0], 2.5)
        freq = arg1 - arg0
        if abs((arg0 + freq * 2.5) - arg2) > 1e-6 or abs(freq) < 1e-9:
            return None
        phase = arg0 + (math.pi * 0.5 if call.func.id == 'cos' else 0.0)
        # Solve bias + amp * sin(freq * t + phase) = f(t) at two points with distinct sin values.
        t_a = (0.0 - phase) / freq
        t_b = (math.pi * 0.5 - phase) / freq
        bias = _eval_glsl_expr(tree, t_a)
        amp = _eval_glsl_expr(tree, t_b) - bias
        # Verify exact match across 17 diverse animTime samples.
        for k in range(17):
            t = -3.7 + k * 0.91
            expected = _eval_glsl_expr(tree, t)
            got = bias + amp * math.sin(t * freq + phase)
            if abs(expected - got) > 1e-5 * max(1.0, abs(expected)):
                return None
        return (bias, amp, freq, phase)
    except Exception:
        return None


def _compact_native_expressions(source: str) -> str:
    """Replace 80+ branch if(id==k) sin(...) ladders with a compact vec4 sine table + 1 sin()."""
    fn_pat = re.compile(r'^float (g\d+)_nativeExpression\(int id,float animTime\)\{', re.M)
    for m in reversed(list(fn_pat.finditer(source))):
        g = m.group(1)
        start, end = _function_span(source, m.start())
        body = source[start:end]
        branches = re.findall(r'^if\(id==(\d+)\)return ([^;]+);$', body, re.M)
        if len(branches) < 4:
            continue
        ids = [int(k) for k, _ in branches]
        if ids != list(range(len(ids))):
            continue
        table: list[tuple[float, float, float, float]] = []
        fallbacks: list[tuple[int, str]] = []
        fitted = 0
        for idx, expr in zip(ids, (e for _, e in branches)):
            params = _fit_single_sinusoid(expr)
            if params is not None:
                table.append(params)
                fitted += 1
            else:
                table.append((0.0, 0.0, 0.0, 0.0))
                fallbacks.append((idx, expr))
        if fitted < 4:
            continue
        arr = ','.join(f'vec4({b:.10g},{a:.10g},{f:.10g},{p:.10g})' for b, a, f, p in table)
        fb_code = ''.join(f'if(id=={idx})return {expr};\n' for idx, expr in fallbacks)
        new_fn = (
            f'const vec4 {g}_exprParams[]=vec4[]({arr});\n'
            f'float {g}_nativeExpression(int id,float animTime){{\n'
            f'{fb_code}'
            f'if(id>=0 && id<{len(table)}){{vec4 e={g}_exprParams[id];return e.x+e.y*sin(animTime*e.z+e.w);}}\n'
            f'return 0.0;}}\n'
        )
        source = source[:start] + new_fn + source[end:]
    return source


def _dedupe_outline_identity(source: str) -> str:
    """Merge identical per-model g*_outlineIdentity / g*_outlineAnchorY into one shared pair."""
    id_pat = re.compile(
        r'^int (g\d+)_outlineIdentity\(inout vec3 position, float anchorY\)\{\n'
        r'    float height=position\.y-anchorY;\n'
        r'    int copy=int\(floor\(height/4\.0\)\);\n'
        r'    if\(copy<0 \|\| copy>=(\d+)\)return -1;\n'
        r'    height-=float\(copy\)\*4\.0\+1\.0;\n'
        r'    ivec2 uv=ivec2\(round\(UV0\*64\.0\)\);\n'
        r'    if\(any\(lessThan\(uv,ivec2\(0\)\)\) \|\| any\(greaterThan\(uv,ivec2\(64\)\)\)\)return -1;\n'
        r'    int key=uv\.x\+65\*uv\.y;\n'
        r'    int hashKey=\(\(key\*377\)\^\(key>>9\)\)&511;uint hashWord=shared_outlineDirectory\[hashKey>>2\]\[hashKey&3\];uint directory=\(hashWord>>10u\)==uint\(key\+1\)\?hashWord&1023u:0u;\n'
        r'    int count=int\(directory&3u\),start=int\(directory>>2u\),found=-1;\n'
        r'    float best=\.04,offset=0\.0;\n'
        r'    for\(int i=0;i<3;i\+\+\)\{\n'
        r'        if\(i>=count\)break;\n'
        r'        vec2 candidate=shared_outlineCandidate\[start\+i\];\n'
        r'        float error=abs\(height-candidate\.y\);\n'
        r'        if\(error<best\)\{best=error;found=int\(candidate\.x\);offset=candidate\.y;\}\n'
        r'    \}\n'
        r'    if\(found<0\)return -1;\n'
        r'    position\.y=anchorY;\n'
        r'    return copy\*72\+found;\n'
        r'\}\n',
        re.M,
    )
    matches = list(id_pat.finditer(source))
    if len(matches) < 2:
        return source
    shared_fn = (
        'float shared_outlineAnchorY(){\n'
        '    int value=digit(4)|(digit(5)<<7)|(digit(6)<<14);\n'
        '    return float(value-1048576)/512.0-float(CameraBlockPos.y)+CameraOffset.y;\n'
        '}\n'
        'int shared_outlineIdentity(inout vec3 position,float anchorY,int maxCopies){\n'
        '    float height=position.y-anchorY;\n'
        '    int copy=int(floor(height/4.0));\n'
        '    if(copy<0 || copy>=maxCopies)return -1;\n'
        '    height-=float(copy)*4.0+1.0;\n'
        '    ivec2 uv=ivec2(round(UV0*64.0));\n'
        '    if(any(lessThan(uv,ivec2(0))) || any(greaterThan(uv,ivec2(64))))return -1;\n'
        '    int key=uv.x+65*uv.y;\n'
        '    int hashKey=((key*377)^(key>>9))&511;uint hashWord=shared_outlineDirectory[hashKey>>2][hashKey&3];uint directory=(hashWord>>10u)==uint(key+1)?hashWord&1023u:0u;\n'
        '    int count=int(directory&3u),start=int(directory>>2u),found=-1;\n'
        '    float best=.04;\n'
        '    for(int i=0;i<count;i++){\n'
        '        vec2 candidate=shared_outlineCandidate[start+i];\n'
        '        float error=abs(height-candidate.y);\n'
        '        if(error<best){best=error;found=int(candidate.x);}\n'
        '    }\n'
        '    if(found<0)return -1;\n'
        '    position.y=anchorY;\n'
        '    return copy*72+found;\n'
        '}\n'
    )
    first_start = matches[0].start()
    max_copies = {m.group(1): int(m.group(2)) for m in matches}
    for m in reversed(matches):
        source = source[:m.start()] + source[m.end():]
    source = source[:first_start] + shared_fn + source[first_start:]
    for g, mc in max_copies.items():
        source = re.sub(
            rf'^float {g}_outlineAnchorY\(\)\{{\n[^\}}]+\}}\n',
            '',
            source,
            flags=re.M,
        )
        source = source.replace(
            f'{g}_outlineIdentity(position,{g}_outlineAnchorY())',
            f'shared_outlineIdentity(position,shared_outlineAnchorY(),{mc})',
        )
    return source


def _compact_root_decoders(source: str) -> str:
    """Loop-roll mapAnalyticRoot/mapRootKey/mapRootAt with dynamic bounds to cut ~143 inlined digit() calls to ~6."""
    old_block_pat = re.compile(
        r'^bool mapAnalyticRoot\(int whole,float partial\)\{.*?^bool mapRootAt\(int whole,float partial\)\{.*?^\}\n',
        re.M | re.S,
    )
    m = old_block_pat.search(source)
    if not m:
        return source
    block = m.group(0)
    m_off = re.search(r'int at=bundleRootTrack\+(\d+);', block)
    m_keys = re.search(r'sequence-(\d+)\*int\(floor\(float\(sequence\)/(\d+)\.0\)\)\)\*(\d+)', block)
    if not m_off or not m_keys:
        return source
    analytic_off = int(m_off.group(1))
    root_keys = int(m_keys.group(1))
    root_stride = int(m_keys.group(3))
    new_block = f'''bool mapAnalyticRoot(int whole,float partial){{
    int at=bundleRootTrack+{analytic_off};
    if(digit(at)!=1)return false;
    int t0=d3(at+1);
    if(whole<t0)return false;
    int exponent=digit(at+4);
    if(exponent<1)return false;
    float posScale=exp2(float(exponent-1));
    float t=float(whole-t0)+partial;
    vec4 q0=vec4(0.0);vec3 omega=vec3(0.0),c=vec3(0.0),A=vec3(0.0),B=vec3(0.0),w=vec3(0.0);float ratio=1.0;
    int n20=bundleBones>0?20:0;
    for(int j=0;j<n20;j++){{
        float v=mapValue(at+5+j*3);
        if(j<4){{if(j==0)q0.x=v;else if(j==1)q0.y=v;else if(j==2)q0.z=v;else q0.w=v;}}
        else if(j<7){{if(j==4)omega.x=v;else if(j==5)omega.y=v;else omega.z=v;}}
        else if(j==7){{ratio=v;}}
        else if(j<11){{if(j==8)c.x=v;else if(j==9)c.y=v;else c.z=v;}}
        else if(j<14){{if(j==11)A.x=v;else if(j==12)A.y=v;else A.z=v;}}
        else if(j<17){{if(j==14)B.x=v;else if(j==15)B.y=v;else B.z=v;}}
        else {{if(j==17)w.x=v;else if(j==18)w.y=v;else w.z=v;}}
    }}
    omega*=(1.0/64.0);c*=posScale;A*=posScale;B*=posScale;w*=(1.0/64.0);
    vec3 pos;
    pos.x=w.x>0.0?(c.x+A.x*cos(w.x*t)+B.x*sin(w.x*t)):(c.x+(A.x+B.x*t)*t*(1.0/64.0));
    pos.y=w.y>0.0?(c.y+A.y*cos(w.y*t)+B.y*sin(w.y*t)):(c.y+(A.y+B.y*t)*t*(1.0/64.0));
    pos.z=w.z>0.0?(c.z+A.z*cos(w.z*t)+B.z*sin(w.z*t)):(c.z+(A.z+B.z*t)*t*(1.0/64.0));
    float wLen=length(omega);
    vec4 rot=q0;
    if(wLen>1e-7){{
        float halfAng=0.5*wLen*t;
        vec4 dq=vec4(omega*(sin(halfAng)/wLen),cos(halfAng));
        rot=mapMulQuaternion(dq,q0);
    }}
    rootTrackTranslation=pos;rootTrackRotation=rot;rootTrackScale=ratio;
    return true;
}}
bool mapRootKey(int sequence,out vec3 translation,out vec4 rotation,out float ratio){{
    int at=bundleRootTrack+(sequence-{root_keys}*int(floor(float(sequence)/{root_keys}.0)))*{root_stride},exponent=digit(at+1);
    if(exponent<1 || digit(at)!=(sequence&127))return false;
    translation=vec3(0.0);rotation=vec4(0.0,0.0,0.0,1.0);ratio=1.0;
    int n8=bundleBones>0?8:0;
    for(int j=0;j<n8;j++){{
        float v=mapValue(at+2+j*3);
        if(j==0)translation.x=v;else if(j==1)translation.y=v;else if(j==2)translation.z=v;
        else if(j==3)rotation.x=v;else if(j==4)rotation.y=v;else if(j==5)rotation.z=v;
        else if(j==6)rotation.w=v;else ratio=v;
    }}
    translation*=exp2(float(exponent-1));
    return true;
}}
bool mapRootAt(int whole,float partial){{
    if(mapAnalyticRoot(whole,partial))return true;
    vec3 ta=vec3(0.0),tb=vec3(0.0);vec4 qa=vec4(0.0,0.0,0.0,1.0),qb=vec4(0.0,0.0,0.0,1.0);float ra=1.0,rb=1.0;
    bool a=false,b=false;
    int n3=bundleBones>0?3:0;
    for(int pass=0;pass<n3;pass++){{
        if(pass==2 && (a || b))break;
        int seq=pass==0?whole:(pass==1?whole+1:whole-1);
        vec3 tt;vec4 qq;float rr;
        if(mapRootKey(seq,tt,qq,rr)){{
            if(pass==1){{b=true;tb=tt;qb=qq;rb=rr;}}
            else {{a=true;ta=tt;qa=qq;ra=rr;}}
        }}
    }}
    if(!a && !b)return false;
    if(!a){{ta=tb;qa=qb;ra=rb;}}
    if(!b){{tb=ta;qb=qa;rb=ra;}}
    rootTrackTranslation=mix(ta,tb,partial);rootTrackRotation=mapSlerp(qa,qb,partial);rootTrackScale=mix(ra,rb,partial);
    return true;
}}
'''
    return source[:m.start()] + new_block + source[m.end():]


def _strip_dead_legacy_decoders(source: str) -> str:
    """When _optimize_map_pose handles formats 23..38 directly, remove unreachable
    piecewiseChannel/packedChannel paths from mapChannel and make legacy loops dynamic.
    """
    if 'decodePiecewiseAt(' not in source:
        return source
    source = source.replace(
        '    if(format>=31 && format<=38)return piecewiseChannel(channel,weights);\n', ''
    )
    source = source.replace(
        '    if(format>=15 && format<=30)return indexedPayload<0?(channel>=6?1.0:0.0):packedChannel(channel,weights);\n',
        '    if(format>=15 && format<=22)return indexedPayload<0?(channel>=6?1.0:0.0):packedSampleChannel(channel,weights);\n',
    )
    if 'piecewiseChannel(' not in source.split('float piecewiseChannel(', 1)[-1]:
        source = _strip_functions(source, r'^float piecewiseChannel\(int channel,vec4 weights\)')
    if 'packedChannel(' not in source.split('float packedChannel(', 1)[-1]:
        source = _strip_functions(source, r'^float packedChannel\(int channel,vec4 weights\)')
    # Prevent NIR from constant-unrolling legacy binary-search / channel-scan loops.
    source = source.replace(
        'for(int c=0;c<9;c++){if(c>=channel)break;',
        'for(int c=0;c<channel;c++){',
    )
    source = source.replace(
        'for(int step=0;step<14;step++){',
        'for(int step=0;step<(bundleBones>0?14:0);step++){',
    )
    source = source.replace(
        'for(int i=0;i<3;i++){if(i>=width)break;',
        'for(int i=0;i<width;i++){',
    )
    return source




def _optimize_map_pose(source: str, outline: bool, banded: bool = False) -> str:
    # Remove redundant digit(8) check inside each per-model outlineVertex; mapPose checks it once.
    source = re.sub(r'    if\(digit\(8\)<2 \|\| digit\(8\)>6\)return -1;\n', '', source)
    # Snap carrier Y directly to anchorY to avoid float32 drift from shared-map Y band shifts.
    source = source.replace('position.y-=float(copy)*4.0+1.0+offset;', 'position.y=anchorY;')

    marker = 'bool mapPose(inout vec3 position,inout vec3 normal,out vec2 uv){'
    if marker not in source or 'mapRootAt(' not in source or 'int d2(int at)' not in source:
        return source
    start = source.index(marker)
    end = _function_span(source, start)[1]
    body = source[start:end]

    # Verify this is the expected lookahead bundled mapPose before rewriting.
    if 'digit(31)==38' not in body or 'bundleRootTrack' not in source:
        return source

    # Extract the exact orbit chord guard threshold (e.g. 4094.5) from the existing body.
    chord_match = re.search(r'if\(radius<([0-9.]+) \|\| radius>4096\.02\)clock=committedEndLocal;', body)
    if not chord_match:
        return source
    chord_min = chord_match.group(1)

    # Extract exact low-FPS floor constant (e.g. 4.0).
    floor_match = re.search(r'clock<\(float\(latestCommit-clockBase\)-([0-9.]+)\)', body)
    if not floor_match:
        return source
    floor_lag = floor_match.group(1)

    glow_block = (
        '    int glowAt=bundleGlow+bone*4;\n'
        '    int glowCode=d3(glowAt)|(digit(glowAt+3)<<21);\n'
        '    if((glowCode&16777216)==0)return false;\n'
        '    nativeBoneGlowColor=vec3((glowCode>>16)&255,(glowCode>>8)&255,glowCode&255)/255.0;\n'
    ) if outline else ''

    uv_discard_block = (
        '    int face=(vertex>>2)%6;\n'
    ) if not outline else (
        '    vec3 floatUv=mapVertexUV(vertex);int face=int(floatUv.z);\n'
    )

    uv_early = '    uv=floatUv.xy/bundleTextureSize;\n' if outline else ''
    normal_init = (
        '    int a=mapCornersAt(face)[0],b=mapCornersAt(face)[1],c=mapCornersAt(face)[2];\n'
        '    vec3 pa=edges*vec3(a&1,(a>>1)&1,(a>>2)&1),pb=edges*vec3(b&1,(b>>1)&1,(b>>2)&1),pc=edges*vec3(c&1,(c>>1)&1,(c>>2)&1);\n'
        '    normal=normalize(cross(pb-pa,pc-pa));\n'
        '    vec3 faceRef=v.xyz+pa+mapOffsetsAt(bone);\n'
        # From this side of the cube to the opposite one. Never pick the column with edges[i]: a
        # variable matrix index made NVIDIA cards do several times the work per vertex.
        '    vec3 opposite=edges*((face<2?vec3(0.0,1.0,0.0):(face<4?vec3(0.0,0.0,1.0):vec3(1.0,0.0,0.0)))*((face&1)==0?1.0:-1.0));\n'
    ) if not outline else ''
    normal_bone = (
        '        vec3 faceRel=faceRef-pivot;\n'
        '        if(hasScale){\n'
        '            faceRel*=scale;opposite*=scale;\n'
        '            normal*=vec3(scale.y*scale.z,scale.z*scale.x,scale.x*scale.y);\n'
        '        }\n'
        '        if(hasRot){\n'
        '            vec3 ec=cos(rotation*.5),es=sin(rotation*.5);\n'
        '            vec4 eq=vec4(es.x*ec.y*ec.z-ec.x*es.y*es.z,ec.x*es.y*ec.z+es.x*ec.y*es.z,ec.x*ec.y*es.z-es.x*es.y*ec.z,ec.x*ec.y*ec.z+es.x*es.y*es.z);\n'
        '            rel=rel+2.0*cross(eq.xyz,cross(eq.xyz,rel)+eq.w*rel);\n'
        '            faceRel=faceRel+2.0*cross(eq.xyz,cross(eq.xyz,faceRel)+eq.w*faceRel);\n'
        '            normal=normal+2.0*cross(eq.xyz,cross(eq.xyz,normal)+eq.w*normal);\n'
        '            opposite=opposite+2.0*cross(eq.xyz,cross(eq.xyz,opposite)+eq.w*opposite);\n'
        '        }\n'
        '        faceRef=pivot+localPosition+faceRel;\n'
    ) if not outline else (
        '        if(hasRot)rel=rotateEuler(rotation,rel);\n'
    )
    normal_root = (
        '    normal*=vec3(-1.0,1.0,-1.0);\n'
        '    float nLen=length(normal);\n'
        '    normal=nLen>1e-12?normal/nLen:vec3(0.0,1.0,0.0);\n'
        '    faceRef*=vec3(-bundleScale,bundleScale,-bundleScale);\n'
        '    p=mapRotateQuaternion(rootTrackRotation,p*rootTrackScale)+rootTrackTranslation;\n'
        '    faceRef=mapRotateQuaternion(rootTrackRotation,faceRef*rootTrackScale)+rootTrackTranslation;\n'
        '    opposite=mapRotateQuaternion(rootTrackRotation,opposite*vec3(-bundleScale,bundleScale,-bundleScale)*rootTrackScale);\n'
        '    normal=mapRotateQuaternion(rootTrackRotation,normal)*sign(rootTrackScale);\n'
    ) if not outline else (
        '    p=mapRotateQuaternion(rootTrackRotation,p*rootTrackScale)+rootTrackTranslation;\n'
    )

    # A side that faces away is never seen. If the carrier face also stands for the opposite side,
    # move there. The normal stays as it is: the corners now run the other way round, and the
    # fragment shader lights such a quad by the reversed normal.
    backface_block = '' if outline else (
        '    if(dot(normal,position+faceRef)>0.0){\n'
        '        if(!paired || dot(normal,position+faceRef+opposite)<0.0)return false;\n'
        '        p+=opposite;\n'
        '        vertex=(vertex&~7)|((vertex&4)^4)|(face<2?(vertex&3)^1:3-(vertex&3));mapVertexIndex=vertex;\n'
        '    }\n'
        '    vec3 floatUv=mapVertexUV(vertex);\n'
        '    {vec3 across=mapVertexUV(vertex-(vertex&3)+((vertex+2)&3));if(across.x==floatUv.x || across.y==floatUv.y)return false;}\n'
        '    uv=floatUv.xy/bundleTextureSize;\n'
    )

    magic_prologue = (
        '    uv=UV0;mapRuntime=0;mapHit=0;nativeGeometry=0;mapBandBase=0;\n'
        '    if(textureSize(Sampler0,0)!=ivec2(128))return true;\n'
        '    float bandWorldY=position.y+float(CameraBlockPos.y)-CameraOffset.y;\n'
        '    int bandQuarter=int(floor((bandWorldY+1024.0)/2048.0));\n'
        '    if(bandQuarter<0 || bandQuarter>3)return true;\n'
        '    mapBandBase=bandQuarter*4096;\n'
        '    if(!(all(equal(ivec3(round(texelFetch(Sampler0,ivec2(0,mapBandBase>>7),0).rgb*255.0)),ivec3(127,178,56))) && all(equal(ivec3(round(texelFetch(Sampler0,ivec2(1,mapBandBase>>7),0).rgb*255.0)),ivec3(255,0,0))))){mapBandBase=0;return true;}\n'
        '    position.y-=float(bandQuarter)*2048.0;\n'
    ) if banded else (
        '    uv=UV0;mapRuntime=0;mapHit=0;nativeGeometry=0;\n'
        '    if(!(all(equal(textureSize(Sampler0,0),ivec2(128))) && all(equal(ivec3(round(texelFetch(Sampler0,ivec2(0,0),0).rgb*255.0)),ivec3(127,178,56))) && all(equal(ivec3(round(texelFetch(Sampler0,ivec2(1,0),0).rgb*255.0)),ivec3(255,0,0)))))return true;\n'
    )

    optimized = _DECODE_PACKED_AT + f'''bool mapPose(inout vec3 position,inout vec3 normal,out vec2 uv){{
{magic_prologue}    mapRuntime=1;if(!selectNativeGeometry())return false;
    int d8=digit(8);if(d8<2 || d8>6)return false;
    mapVertexIndex=outlineVertex(position);if(mapVertexIndex<0)return false;
    bool paired=(mapVertexIndex&32768)!=0;mapVertexIndex&=32767;
    int vertex=mapVertexIndex;
    if(vertex>=bundleVertices)return false;
    int cube=(vertex/24)*4;vec4 v=mapCubesAt(cube);int bone=int(v.w);
{glow_block}    int d30=digit(30);
    if(d30>=1 && d30<=3){{
        int bit=bone*2;int base=d30==3?bundleAppearance:(d30==2?16128:23);
        int flags=digit(base+bit/7)>>(bit%7);
        if(bit%7==6)flags|=digit(base+1+bit/7)<<1;
        if((flags&1)!=0)return false;
        mapHit=(flags>>1)&1;
    }}
{uv_discard_block}    bool orbitClock=d8>=3;
    int d31=digit(31);
    mapStride=(d31>=2 && d31<=38 && (d31&1)==0)?bundleDenseStride:2048;
    int slotCount=min(14,bundleHistoryEnd/mapStride);
    float clock=GameTime*24000.0;
    int clockBase=0,latestStart=0,latestEnd=0,latestCommit=0,committedEnd=0;
    // Fast path: 7-byte server-written slot summary at bundleRootTrack+1273 skips the
    // full slot scan and bounds Loop 2 to only populated slots. Avoids local int[14]
    // arrays (which balloon Mesa ANV compile RAM 4x and trigger an Intel DG2/Arc i915
    // GPU hang when Minecraft executes the Outline render pass).
    int sumAt=bundleRootTrack+1273;
    int sumFlag=orbitClock?digit(sumAt):0;
    int activeSlots=slotCount;
    if((sumFlag&1)!=0){{
        activeSlots=min(slotCount,sumFlag>>1);
        latestStart=d3(sumAt+1);
        latestEnd=latestStart+digit(sumAt+4);
        latestCommit=latestStart-digit(sumAt+5);
        committedEnd=latestEnd-digit(sumAt+6);
    }} else if(orbitClock){{
        for(int slot=0;slot<slotCount;slot++){{
            int header=slot*mapStride,span=digit(header+7);
            if(span<1 || span>127)continue;
            int start=d3(header+9);
            int delay=(slot==0?0:clamp(digit(header+27),0,127));
            latestStart=max(latestStart,start);latestEnd=max(latestEnd,start+span);
            latestCommit=max(latestCommit,start-delay);
            if(delay==0)committedEnd=max(committedEnd,start+span);
        }}
    }}
    int loopAt=bundleRootTrack+1261;
    int loopFlag=orbitClock?digit(loopAt):0,loopBase=0,loopPeriod=0,loopRef=0,loopStop=0;
    if(loopFlag==1){{
        loopBase=d3(loopAt+1);loopPeriod=d2(loopAt+4);loopRef=d3(loopAt+6);loopStop=d3(loopAt+9);
    }}
    bool loopOpen=(loopFlag==1 && loopPeriod>0 && loopStop<=loopBase);
    int clockRef=loopOpen?max(latestStart,loopRef):latestStart;
    if(orbitClock)clockBase=(clockRef/1024)*1024;
    int rootBlock=(d3(12)|(digit(15)<<21)|(digit(16)<<28))-33554432;
    float rootFraction=float(d3(17))/1048576.0;
    float originX=float(rootBlock-CameraBlockPos.x)+rootFraction+CameraOffset.x;
    float rootClock=0.0;
    if(orbitClock){{
        int root=d2(34)+48;
        int block=(d3(root)|(digit(root+3)<<21))-33554432;
        float fraction=float(d3(root+4))/1048576.0;
        float originZ=float(block-CameraBlockPos.z)+fraction+CameraOffset.z;
        vec2 orbit=vec2(position.x-originX,position.z-originZ);
        float radius=length(orbit),refLocal=float(clockRef-clockBase),endLocal=float(latestEnd-clockBase),commitLocal=float(latestCommit-clockBase),committedEndLocal=float(committedEnd-clockBase);
        float minClock=loopOpen?(float(min(latestCommit,loopRef)-clockBase)-16.0):(commitLocal-16.0);
        float maxClock=loopOpen?(refLocal+460.0):(endLocal+.5);
        if(radius<{chord_min} || radius>4096.02){{clock=loopOpen?refLocal:committedEndLocal;rootClock=clock;}}
        else {{
            float theta=float(clockRef&1023)*(6.283185307179586/1024.0);
            vec2 axis=vec2(cos(theta),sin(theta));
            clock=refLocal+atan(orbit.y*axis.x-orbit.x*axis.y,dot(orbit,axis))*(1024.0/6.283185307179586);
            rootClock=clamp(clock,minClock,refLocal+460.0);
            if(clock<minClock){{clock=loopOpen?refLocal:committedEndLocal;rootClock=clock;}}
            else if(clock>maxClock)clock=loopOpen?maxClock:endLocal;
        }}
        position.z=originZ;
    }} else {{clock=max(0.0,(position.x-originX)/16.0);rootClock=clock;}}
    position.x=originX;

    bool inLoop=false;float loopWrapped=0.0;
    if(orbitClock && loopFlag==1 && loopPeriod>0){{
        float absClock=float(clockBase)+clock;
        if(absClock>=float(loopBase) && (loopStop<=loopBase || absClock<float(loopStop))){{
            loopWrapped=float(loopBase)+mod(absClock-float(loopBase),float(loopPeriod));
            inLoop=true;
        }}
    }}
    int chosen=-1;float age=1e20;float duration=2.0;int generation=-1;int chosenCommit=-2147483647;
    int retained=-1;float retainedDelta=-1e20;float retainedDuration=1.0;int retainedGeneration=-1;
    if(!inLoop && orbitClock && clock<(float(latestCommit-clockBase)-{floor_lag})){{
        clock=max(0.0,(float(latestCommit-clockBase)-{floor_lag}));
        rootClock=max(rootClock,clock);
    }}
    for(int slot=0;slot<activeSlots;slot++){{
        int header=slot*mapStride,span=digit(header+7);
        if(span<1 || span>127)continue;
        int rawStart=d3(header+9);
        if(inLoop){{
            if(rawStart<loopBase || rawStart>=loopBase+loopPeriod)continue;
            float delta=loopWrapped-float(rawStart);
            if(delta<0.0)continue;
            if(delta<age){{
                age=delta;chosen=slot;duration=float(span);generation=-1;
            }} else if(delta==age){{
                if(generation<0)generation=d3(chosen*mapStride+20);
                int nextGeneration=d3(header+20);
                if(nextGeneration>generation){{chosen=slot;duration=float(span);generation=nextGeneration;}}
            }}
            continue;
        }}
        int start=orbitClock?rawStart-clockBase:rawStart;
        float delta=clock-float(start);
        if(orbitClock && delta<0.0 && delta>=-0.000244140625 && digit(header+8)>=5)delta=0.0;
        if(delta<0.0){{
            if(delta>retainedDelta){{
                retained=slot;retainedDelta=delta;retainedDuration=float(span);retainedGeneration=-1;
            }} else if(delta==retainedDelta){{
                if(retainedGeneration<0)retainedGeneration=d3(retained*mapStride+20);
                int nextGeneration=d3(header+20);
                if(nextGeneration>retainedGeneration){{retained=slot;retainedDuration=float(span);retainedGeneration=nextGeneration;}}
            }}
            continue;
        }}
        int delay=(slot==0?0:clamp(digit(header+27),0,127));
        int commit=start-delay;
        if(commit>chosenCommit || (commit==chosenCommit && delta<age)){{
            age=delta;chosen=slot;duration=float(span);chosenCommit=commit;generation=-1;
        }} else if(commit==chosenCommit && delta==age){{
            if(generation<0)generation=d3(chosen*mapStride+20);
            int nextGeneration=d3(header+20);
            if(nextGeneration>generation){{chosen=slot;duration=float(span);generation=nextGeneration;}}
        }}
    }}
    if(!inLoop && chosen<0 && retained>=0){{chosen=retained;age=0.0;duration=retainedDuration;}}
    if(chosen<0)return false;
    if(!mapRootAt(clockBase+int(floor(rootClock)),fract(rootClock)))return false;
    int chosenHeader=chosen*mapStride;
    int currentFormat=digit(chosenHeader+31);
    if(currentFormat==5 || currentFormat==6 || currentFormat==9 || currentFormat==10 || currentFormat==13 || currentFormat==14 || currentFormat==17 || currentFormat==18 || currentFormat==21 || currentFormat==22 || currentFormat==25 || currentFormat==26 || currentFormat==29 || currentFormat==30 || currentFormat==33 || currentFormat==34 || currentFormat==37 || currentFormat==38){{
        int length=d2(chosenHeader+32);
        float radius=float(d3(chosenHeader+length-3))/256.0;
        if(radius>0.0 && !mapBoundVisible(position+rootTrackTranslation,radius*abs(rootTrackScale)))return false;
    }}

    int slotMode=digit(chosenHeader+8);
    nativeStepBand=(slotMode==4 || slotMode==6);
    float t=clamp(age/duration,0.0,1.0);piecewiseFraction=t;piecewiseSpan=max(duration,1.0);nativeExpressionOffset=t*duration;
    vec4 w=vec4(-4.5*(t-1.0/3.0)*(t-2.0/3.0)*(t-1.0),13.5*t*(t-2.0/3.0)*(t-1.0),-13.5*t*(t-1.0/3.0)*(t-1.0),4.5*t*(t-1.0/3.0)*(t-2.0/3.0));
    int corner=mapCornersAt(face)[vertex&3];
    mat3 edges=mat3(mapCubesAt(cube+1).xyz,mapCubesAt(cube+2).xyz,mapCubesAt(cube+3).xyz);
    vec3 p=v.xyz+edges*vec3(corner&1,(corner>>1)&1,(corner>>2)&1)+mapOffsetsAt(bone);
{normal_init}{uv_early}
    int dirCount=(currentFormat>=7 && currentFormat<=38)?d2(chosenHeader+36):0;
    int pwTable=0,pwHighCount=0,pwBits=1,pwPerDigit=7,pwEntriesBase=0;
    if(currentFormat>=35 && currentFormat<=38){{
        pwTable=chosenHeader+38+dirCount*2;
        int pwCount=digit(pwTable);pwHighCount=digit(pwTable+1);
        pwBits=pwHighCount<=2?1:(pwHighCount<=4?2:3);
        pwPerDigit=7/pwBits;
        pwEntriesBase=pwTable+2+pwHighCount+(pwCount+pwPerDigit-1)/pwPerDigit;
    }}
    int current=bone;
    int nCh=bundleBones>0?9:0;
    for(int depth=0;depth<bundleDepth;depth++){{
        if(current<0)break;
        vec3 localPosition=vec3(0.0),rotation=vec3(0.0),scale=vec3(1.0);
        if(currentFormat>=23 && currentFormat<=38){{
            int off=current<dirCount?d2(chosenHeader+38+current*2):0;
            if(off==0){{current=mapParentsAt(current);continue;}}
            indexedPayload=chosenHeader+off;
            piecewiseMask=0;nativeExpressionMask=-1;
            if(currentFormat>=35){{
                int descriptor=digit(indexedPayload),id=descriptor&63;
                if(pwHighCount==0){{
                    int entry=pwTable+2+id*4;
                    packedModeBits=d3(entry)|(digit(entry+3)<<21);
                }} else {{
                    int highIndex=(digit(pwTable+2+pwHighCount+id/pwPerDigit)>>((id%pwPerDigit)*pwBits))&((1<<pwBits)-1);
                    int entry=pwEntriesBase+id*3;
                    packedModeBits=d3(entry)|(digit(pwTable+2+highIndex)<<21);
                }}
                piecewiseMask=(descriptor&64)!=0?d2(indexedPayload+1):0;
                piecewiseData=indexedPayload+((descriptor&64)!=0?3:1);
            }} else if(currentFormat>=31){{
                packedModeBits=d3(indexedPayload)|(digit(indexedPayload+3)<<21);
                piecewiseMask=d2(indexedPayload+4);
                piecewiseData=indexedPayload+6;
            }} else if(currentFormat>=27){{
                packedModeBits=d3(indexedPayload)|(digit(indexedPayload+3)<<21);
                nativeExpressionMask=d2(indexedPayload+4);
                piecewiseData=indexedPayload+6;
            }} else {{
                packedModeBits=d3(indexedPayload)|(digit(indexedPayload+3)<<21);
                piecewiseData=indexedPayload+4;
            }}
            int cursor=piecewiseData,narrow=(packedModeBits>>27)&1;
            for(int ch=0;ch<nCh;ch++){{
                int mode=(packedModeBits>>(ch*3))&7;
                if(mode!=0){{
                    float val=decodePackedAt(mode,narrow,cursor,w);
                    if(ch==0)localPosition.x=val;else if(ch==1)localPosition.y=val;else if(ch==2)localPosition.z=val;
                    else if(ch==3)rotation.x=val;else if(ch==4)rotation.y=val;else if(ch==5)rotation.z=val;
                    else if(ch==6)scale.x=val;else if(ch==7)scale.y=val;else scale.z=val;
                }}
            }}
            if(nativeExpressionMask>0 || piecewiseMask!=0){{
                bool isExpr=nativeExpressionMask>0;
                int extraMask=isExpr?nativeExpressionMask:piecewiseMask;
                for(int ch=0;ch<nCh;ch++){{
                    if((extraMask&(1<<ch))!=0){{
                        float val;
                        if(isExpr){{
                            int eid=d2(cursor);
                            float bias=float(d3(cursor+2)-1048576)/16384.0;
                            float gain=float(d3(cursor+5)-1048576)/16384.0;
                            float phase=float(d3(cursor+8)-32768),rate=float(digit(cursor+11)-1);
                            val=bias+gain*nativeExpression(eid,(phase+rate*nativeExpressionOffset)/20.0);
                            cursor+=12;
                        }} else {{
                            val=decodePiecewiseAt(cursor);
                        }}
                        if(ch==0)localPosition.x=val;else if(ch==1)localPosition.y=val;else if(ch==2)localPosition.z=val;
                        else if(ch==3)rotation.x=val;else if(ch==4)rotation.y=val;else if(ch==5)rotation.z=val;
                        else if(ch==6)scale.x=val;else if(ch==7)scale.y=val;else scale.z=val;
                    }}
                }}
            }}
        }} else {{
            indexedPayload=currentFormat>=7 && currentFormat<=22?mapIndexedPayload(chosenHeader,current):-1;
            if(currentFormat>=7 && indexedPayload<0){{current=mapParentsAt(current);continue;}}
            nativeExpressionMask=-1;
            packedModeBits=currentFormat>=15 && indexedPayload>=0?(d3(indexedPayload)|(digit(indexedPayload+3)<<21)):0;
            piecewiseMask=0;piecewiseData=-1;
            for(int ch=0;ch<nCh;ch++){{
                float val=mapChannel(chosen,current,ch,w);
                if(ch==0)localPosition.x=val;else if(ch==1)localPosition.y=val;else if(ch==2)localPosition.z=val;
                else if(ch==3)rotation.x=val;else if(ch==4)rotation.y=val;else if(ch==5)rotation.z=val;
                else if(ch==6)scale.x=val;else if(ch==7)scale.y=val;else scale.z=val;
            }}
        }}
        vec3 pivot=mapPivotsAt(current);
        bool hasScale=(scale.x!=1.0 || scale.y!=1.0 || scale.z!=1.0);
        bool hasRot=(rotation.x!=0.0 || rotation.y!=0.0 || rotation.z!=0.0);
        vec3 rel=p-pivot;
        if(hasScale)rel*=scale;
{normal_bone}        p=pivot+localPosition+rel;
        current=mapParentsAt(current);
    }}
    p*=vec3(-bundleScale,bundleScale,-bundleScale);
{normal_root}{backface_block}    position+=p;
    return true;
}}
'''
    return source[:start] + optimized + source[end:]


_OUTLINE_FACE_ORDER = ('west', 'east', 'down', 'up', 'north', 'south')
_OUTLINE_OPAQUE = 0xFFFE
_OUTLINE_DISCARD = 0xFFFF


def _pack_uvec4_words(words: list[int]) -> str:
    padded = list(words)
    while len(padded) % 4:
        padded.append(0)
    return ','.join(
        'uvec4(' + ','.join(f'{w}u' for w in padded[i:i + 4]) + ')'
        for i in range(0, len(padded), 4)
    )


def _compact_outline_pass(vsh: str, fsh: str, models: list[dict]) -> tuple[str, str]:
    """Shrink rendertype_outline.fsh from per-model UV/scalar tables down to alpha-only cubes."""
    old_vsh = 'outlineCube=max(0,mapVertexIndex)/24;'
    old_fsh_marker = 'out vec4 fragColor;'
    if old_vsh not in vsh or old_fsh_marker not in fsh or 'void main(){' not in fsh:
        return vsh, fsh

    # Build a dense alpha-cube index across all models; opaque non-flat cubes map to -1.
    alpha_cube_ids_per_model: dict[int, list[int]] = {}
    face_ids: list[int] = []
    quads: list[tuple[int, int, int, int]] = []
    quad_lookup: dict[tuple[int, int, int, int], int] = {}
    models_with_alpha: set[int] = set()
    next_alpha_cube = 0

    for m in models:
        mid = m['id']
        source_dir = m['source']
        contract = json.loads((source_dir / 'model_contract.json').read_text())
        with Image.open(source_dir / 'runtime_texture.png') as im:
            alpha = np.asarray(im.convert('RGBA'))[:, :, 3] != 0
        tex_h, tex_w = alpha.shape[:2]
        if tex_w > 1023 or tex_h > 1023:
            return vsh, fsh
        descriptors = contract['descriptors']
        mapping: list[int] = []
        for start in range(0, len(descriptors), 24):
            group = descriptors[start:start + 24]
            cube_faces: list[int] = []
            cube_needs = False
            for fname in _OUTLINE_FACE_ORDER:
                entries = sorted((d for d in group if d['face'] == fname), key=lambda d: d['vertex'])
                if len(entries) != 4:
                    return vsh, fsh
                pts = np.array([d['localVertex'] for d in entries], dtype=float)
                uv = np.array([d['visualPixelUV'] for d in entries], dtype=float)
                area = float(np.linalg.norm(np.cross(pts[2] - pts[0], pts[3] - pts[1]))) / 2
                uv_area = abs((uv[2][0] - uv[0][0]) * (uv[3][1] - uv[1][1]) - (uv[2][1] - uv[0][1]) * (uv[3][0] - uv[1][0])) / 2
                if area <= 1e-12:
                    cube_faces.append(_OUTLINE_OPAQUE)
                    continue
                if uv_area <= 1e-9:
                    cube_faces.append(_OUTLINE_DISCARD)
                    cube_needs = True
                    continue
                y0, y1, x0, x1 = face_carrier._face_uv_bounds(uv, tex_h, tex_w)
                patch = alpha[y0:y1, x0:x1]
                if patch.all():
                    cube_faces.append(_OUTLINE_OPAQUE)
                    continue
                if not patch.any():
                    cube_faces.append(_OUTLINE_DISCARD)
                    cube_needs = True
                    continue
                # Partially transparent face: pack 4 UV corners in 1/64th pixel fixed point.
                packed_corners = []
                for u, v in uv:
                    iu, iv = int(round(float(u) * 64.0)), int(round(float(v) * 64.0))
                    if not (0 <= iu < 65536 and 0 <= iv < 65536):
                        return vsh, fsh
                    if abs(iu / 64.0 - float(u)) > 0.01 or abs(iv / 64.0 - float(v)) > 0.01:
                        return vsh, fsh
                    packed_corners.append((iu << 16) | iv)
                quad = tuple(packed_corners)
                qid = quad_lookup.get(quad)
                if qid is None:
                    qid = len(quads)
                    if qid >= _OUTLINE_OPAQUE:
                        return vsh, fsh
                    quad_lookup[quad] = qid
                    quads.append(quad)
                cube_faces.append(qid)
                cube_needs = True
                models_with_alpha.add(mid)
            if cube_needs:
                mapping.append(next_alpha_cube)
                next_alpha_cube += 1
                face_ids.extend(cube_faces)
            else:
                mapping.append(-1)
        alpha_cube_ids_per_model[mid] = mapping

    # Emit flat outlineAlphaCubeId(int cube) in rendertype_outline.vsh (O(1), 1 array for all models).
    max_mid = max(m['id'] for m in models)
    alpha_ranges = ['ivec2(-1,0)'] * (max_mid + 1)
    flat_alpha_words: list[int] = []
    for m in models:
        mid = m['id']
        mapping = alpha_cube_ids_per_model[mid]
        if all(x == -1 for x in mapping):
            continue
        base_half = len(flat_alpha_words) * 2
        packed16 = [0xFFFF if x < 0 else x for x in mapping]
        if len(packed16) % 2:
            packed16.append(0xFFFF)
        flat_alpha_words.extend(packed16[i] | (packed16[i + 1] << 16) for i in range(0, len(packed16), 2))
        alpha_ranges[mid] = f'ivec2({base_half},{len(mapping)})'
    if flat_alpha_words:
        vsh_helper = (
            f'const ivec2 outlineAlphaRange[]=ivec2[]({",".join(alpha_ranges)});\n'
            f'const uvec4 outlineAlphaCubeIds[]=uvec4[]({_pack_uvec4_words(flat_alpha_words)});\n'
            f'int outlineAlphaCubeId(int cube){{\n'
            f'    if(nativeGeometry<1 || nativeGeometry>{max_mid})return -1;\n'
            f'    ivec2 r=outlineAlphaRange[nativeGeometry];\n'
            f'    if(r.x<0 || cube<0 || cube>=r.y)return -1;\n'
            f'    int idx=r.x+cube;\n'
            f'    uint v=(outlineAlphaCubeIds[idx>>3][(idx>>1)&3]>>uint((idx&1)*16))&65535u;\n'
            f'    return v==65535u?-1:int(v);\n'
            f'}}\n'
        )
    else:
        vsh_helper = 'int outlineAlphaCubeId(int cube){return -1;}\n'
    vsh = vsh.replace('void main(){vec3 p=Position,', vsh_helper + 'void main(){vec3 p=Position,', 1)
    vsh = vsh.replace(old_vsh, 'outlineCube=outlineAlphaCubeId(max(0,mapVertexIndex)/24);', 1)

    # Rebuild rendertype_outline.fsh body cleanly with only the alpha-tested cubes and masks.
    header_end = fsh.index(old_fsh_marker) + len(old_fsh_marker)
    fsh_header = fsh[:header_end]
    if next_alpha_cube == 0:
        new_fsh = (
            fsh_header
            + '\nvoid main(){\n'
            '    if(mapRuntime==0 && texture(Sampler0,texCoord0).a==0.0)discard;\n'
            '    fragColor=vec4(ColorModulator.rgb*vertexColor.rgb,ColorModulator.a);\n'
            '}\n'
        )
        return vsh, new_fsh

    from static_texture_shader import generate_outline_mask
    fsh_body = '\n'
    if len(face_ids) % 2:
        face_ids.append(_OUTLINE_OPAQUE)
    face_words = [face_ids[i] | (face_ids[i + 1] << 16) for i in range(0, len(face_ids), 2)]
    fsh_body += f'const uvec4 outlineAlphaFaceIds[]=uvec4[]({_pack_uvec4_words(face_words)});\n'
    if quads:
        quad_vecs = ','.join(f'uvec4({a}u,{b}u,{c}u,{d}u)' for a, b, c, d in quads)
        fsh_body += f'const uvec4 outlineAlphaQuads[]=uvec4[]({quad_vecs});\n'
        alpha_dispatch = []
        for m in models:
            mid = m['id']
            if mid not in models_with_alpha:
                continue
            mask_code, _ = generate_outline_mask(m['source'] / 'runtime_texture.png')
            mask_code = mask_code.replace('wseeAlphaTiles', f'g{mid}_wseeAlphaTiles')
            mask_code = mask_code.replace('wseeAlphaMasks', f'g{mid}_wseeAlphaMasks')
            mask_code = mask_code.replace('wseeStaticColor', f'g{mid}_wseeStaticColor')
            fsh_body += mask_code
            alpha_dispatch.append((mid, f'g{mid}_wseeStaticColor(pixel).a'))
        if len(alpha_dispatch) >= 12:
            cases = ''.join(f'case {mid}:return {expr};' for mid, expr in alpha_dispatch)
            fsh_body += f'float outlineAlphaAt(ivec2 pixel){{switch(nativeGeometry){{{cases}default:return 1.0;}}}}\n'
        else:
            arms = ''.join(f'if(nativeGeometry=={mid})return {expr};' for mid, expr in alpha_dispatch)
            fsh_body += f'float outlineAlphaAt(ivec2 pixel){{{arms}return 1.0;}}\n'

    quad_check = (
        '            if(fid!=65534u){\n'
        '                uvec4 q=outlineAlphaQuads[fid];\n'
        '                vec2 a=vec2(q.x>>16u,q.x&65535u)/64.0;\n'
        '                vec2 b=vec2(q.y>>16u,q.y&65535u)/64.0;\n'
        '                vec2 c=vec2(q.z>>16u,q.z&65535u)/64.0;\n'
        '                vec2 d=vec2(q.w>>16u,q.w&65535u)/64.0;\n'
        '                vec2 blend=axis==0?vec2(1.0-outlineCorner.y,face==0?outlineCorner.z:1.0-outlineCorner.z)\n'
        '                          :(axis==1?vec2(face==2?1.0-outlineCorner.z:outlineCorner.z,outlineCorner.x)\n'
        '                                   :vec2(1.0-outlineCorner.y,face==4?1.0-outlineCorner.x:outlineCorner.x));\n'
        '                vec2 low=min(min(a,b),min(c,d)),high=max(max(a,b),max(c,d));\n'
        '                vec2 px=clamp(mix(mix(a,b,blend.x),mix(d,c,blend.x),blend.y),low+0.001,high-0.001);\n'
        '                if(outlineAlphaAt(ivec2(floor(px)))==0.0)discard;\n'
        '            }\n'
    ) if quads else ''

    fsh_body += (
        'void main(){\n'
        '    if(mapRuntime==1){\n'
        '        if(outlineCube>=0){\n'
        '            vec3 plane=abs(cross(dFdx(outlineCorner),dFdy(outlineCorner)));\n'
        '            int axis=plane.x>plane.y?(plane.x>plane.z?0:2):(plane.y>plane.z?1:2);\n'
        '            int face=axis*2+(outlineCorner[axis]>0.5?1:0);\n'
        '            int fi=outlineCube*6+face;\n'
        '            uint fid=(outlineAlphaFaceIds[fi>>3][(fi>>1)&3]>>uint((fi&1)*16))&65535u;\n'
        '            if(fid==65535u)discard;\n'
        + quad_check
        + '        }\n'
        '    } else {\n'
        '        if(texture(Sampler0,texCoord0).a==0.0)discard;\n'
        '    }\n'
        '    fragColor=vec4(ColorModulator.rgb*vertexColor.rgb,ColorModulator.a);\n'
        '}\n'
    )
    return vsh, fsh_header + fsh_body


def _pack_bitstream(values: list[int], bits: int) -> list[int]:
    """Pack unsigned `bits`-wide values (1..16) tightly into 32-bit uint words."""
    if not values:
        return [0]
    if 32 % bits == 0:
        per_word = 32 // bits
        words: list[int] = []
        for i in range(0, len(values), per_word):
            w = 0
            for k, v in enumerate(values[i:i + per_word]):
                w |= (int(v) & ((1 << bits) - 1)) << (k * bits)
            words.append(w)
        return words
    total_bits = len(values) * bits
    words = [0] * ((total_bits + 31) // 32 + 1)  # +1 sentinel word so (w+1) never reads OOB
    mask = (1 << bits) - 1
    bit = 0
    for v in values:
        val = int(v) & mask
        w = bit >> 5
        sh = bit & 31
        words[w] |= (val << sh) & 0xFFFFFFFF
        if sh + bits > 32:
            words[w + 1] |= val >> (32 - sh)
        bit += bits
    return words


def _uvec4_bytes(word_count: int) -> int:
    return ((max(1, word_count) + 3) // 4) * 16


def _glsl_read_bits(arr: str, idx_expr: str, bits: int, var: str) -> str:
    """Emit zero-division GLSL reading a `bits`-wide uint from a uvec4 bitstream array."""
    mask = (1 << bits) - 1
    if 32 % bits == 0:
        per_word = 32 // bits
        pw_shift = per_word.bit_length() - 1
        pw_mask = per_word - 1
        b_shift = bits.bit_length() - 1
        w_expr = f'({idx_expr})>>{pw_shift}u' if pw_shift else f'({idx_expr})'
        sh_expr = f'((({idx_expr})&{pw_mask}u)<<{b_shift}u)' if pw_shift else '0u'
        if pw_shift == 0:
            return f'uint {var}={arr}[({w_expr})>>2u][({w_expr})&3u]&{mask}u;'
        return (
            f'uint _{var}i=uint({idx_expr}),_{var}w=_{var}i>>{pw_shift}u;'
            f'uint {var}=({arr}[_{var}w>>2u][_{var}w&3u]>>((_{var}i&{pw_mask}u)<<{b_shift}u))&{mask}u;'
        )
    limit = 32 - bits
    return (
        f'uint _{var}b=uint({idx_expr})*{bits}u,_{var}w=_{var}b>>5u,_{var}s=_{var}b&31u;'
        f'uint _{var}lo={arr}[_{var}w>>2u][_{var}w&3u]>>_{var}s;'
        f'uint {var}=(_{var}s<={limit}u?_{var}lo:(_{var}lo|({arr}[(_{var}w+1u)>>2u][(_{var}w+1u)&3u]<<(32u-_{var}s))))&{mask}u;'
    )


def _used_texture_mask(source_dir: Path, tex_h: int, tex_w: int) -> np.ndarray:
    """Return boolean (H, W) mask of pixels referenced by any non-degenerate face UV (with 1px margin)."""
    contract_path = source_dir / 'model_contract.json'
    if not contract_path.is_file():
        return np.ones((tex_h, tex_w), dtype=bool)
    descriptors = json.loads(contract_path.read_text()).get('descriptors', [])
    mask = np.zeros((tex_h, tex_w), dtype=bool)
    for start in range(0, len(descriptors), 4):
        entries = descriptors[start:start + 4]
        if len(entries) != 4 or 'visualPixelUV' not in entries[0]:
            continue
        uv = np.array([d['visualPixelUV'] for d in entries], dtype=float)
        uv_area = abs((uv[2][0] - uv[0][0]) * (uv[3][1] - uv[1][1]) - (uv[2][1] - uv[0][1]) * (uv[3][0] - uv[1][0])) / 2
        if uv_area <= 1e-9:
            continue
        y0, y1, x0, x1 = face_carrier._face_uv_bounds(uv, tex_h, tex_w)
        mask[max(0, y0 - 1):min(tex_h, y1 + 1), max(0, x0 - 1):min(tex_w, x1 + 1)] = True
    return mask if mask.any() else np.ones((tex_h, tex_w), dtype=bool)


def _encode_model_texture(mid: int, rgba: np.ndarray, used: np.ndarray) -> tuple[str, int] | None:
    """Choose the smallest lossless zero-division GLSL texture decoder for model `mid`."""
    tex_h, tex_w = rgba.shape[:2]
    masked = rgba.copy()
    masked[~used] = 0
    all_opaque = bool(np.all(masked[used, 3] == 255))

    # Build palette with (0, 0, 0, 0) guaranteed at index 0 if present.
    flat = masked.reshape(-1, 4)
    colors, inv = np.unique(flat, axis=0, return_inverse=True)
    if len(colors) > 65536:
        return None
    zero_matches = np.where((colors == 0).all(axis=1))[0]
    if len(zero_matches) and zero_matches[0] != 0:
        z = int(zero_matches[0])
        colors[[0, z]] = colors[[z, 0]]
        swap = np.arange(len(colors), dtype=inv.dtype)
        swap[0], swap[z] = z, 0
        inv = swap[inv]
    idx_grid = inv.reshape(tex_h, tex_w)
    palette_words = [
        int(c[0]) | (int(c[1]) << 8) | (int(c[2]) << 16) | (int(c[3]) << 24)
        for c in colors
    ]
    cbits = max(1, (len(colors) - 1).bit_length())
    p = f'g{mid}_'
    candidates: list[tuple[int, int, str, dict]] = []  # (total_bytes, lookup_depth, glsl, flat_info)

    # Candidate A: Dense palette tiles (2x2 or 4x4) with exact bit-width packing.
    for ts in (2, 4):
        ts_shift = 1 if ts == 2 else 2
        ts_mask = ts - 1
        pad_h, pad_w = (-tex_h) % ts, (-tex_w) % ts
        padded = np.pad(idx_grid, ((0, pad_h), (0, pad_w)), mode='constant', constant_values=0)
        ph, pw = padded.shape
        cols = pw // ts
        tiles = padded.reshape(ph // ts, ts, cols, ts).transpose(0, 2, 1, 3).reshape(-1, ts * ts)
        uniq, tids = np.unique(tiles, axis=0, return_inverse=True)
        if len(uniq) > 65536:
            continue
        tbits = max(1, (len(uniq) - 1).bit_length())
        tid_words = _pack_bitstream(tids.tolist(), tbits)
        tcol_words = _pack_bitstream(uniq.ravel().tolist(), cbits)
        total = _uvec4_bytes(len(tid_words)) + _uvec4_bytes(len(tcol_words)) + _uvec4_bytes(len(palette_words))
        glsl = (
            f'const uvec4 {p}wseeTileIds[]=uvec4[]({_pack_uvec4_words(tid_words)});\n'
            f'const uvec4 {p}wseeTileColors[]=uvec4[]({_pack_uvec4_words(tcol_words)});\n'
            f'const uvec4 {p}wseePalette[]=uvec4[]({_pack_uvec4_words(palette_words)});\n'
            f'vec4 {p}wseeStaticColor(ivec2 pixel){{\n'
            f'    uvec2 px=uvec2(clamp(pixel,ivec2(0),ivec2({tex_w - 1},{tex_h - 1})));\n'
            f'    uint slot=(px.y>>{ts_shift}u)*{cols}u+(px.x>>{ts_shift}u);\n'
            f'    {_glsl_read_bits(p + "wseeTileIds", "slot", tbits, "tile")}\n'
            f'    uint entry=(tile<<{ts_shift * 2}u)|((px.y&{ts_mask}u)<<{ts_shift}u)|(px.x&{ts_mask}u);\n'
            f'    {_glsl_read_bits(p + "wseeTileColors", "entry", cbits, "color")}\n'
            f'    uint rgba={p}wseePalette[color>>2u][color&3u];\n'
            f'    return vec4(rgba&255u,(rgba>>8u)&255u,(rgba>>16u)&255u,rgba>>24u)*(1.0/255.0);\n'
            f'}}\n'
        )
        info = dict(mode=0, tex_w=tex_w, tex_h=tex_h, cols=cols, ts_shift=ts_shift,
                    bbits=0, tbits=tbits, cbits=cbits, k_blocks=0,
                    bid=[], tid=tid_words, tcol=tcol_words, pal=palette_words)
        candidates.append((total, 3, glsl, info))

    # Candidate B: Sparse 8x8-block -> 2x2 palette tiles (for textures with many empty blocks).
    if len(zero_matches) and tex_w >= 16 and tex_h >= 16:
        pad_h, pad_w = (-tex_h) % 8, (-tex_w) % 8
        padded = np.pad(idx_grid, ((0, pad_h), (0, pad_w)), mode='constant', constant_values=0)
        ph, pw = padded.shape
        bh, bw = ph // 8, pw // 8
        blocks = padded.reshape(bh, 8, bw, 8).transpose(0, 2, 1, 3)  # (bh, bw, 8, 8)
        non_empty = blocks.reshape(bh * bw, 64).any(axis=1)
        k_blocks = int(non_empty.sum())
        if 0 < k_blocks < bh * bw * 0.78 and k_blocks < 65535:
            block_ids = np.full(bh * bw, k_blocks, dtype=np.uint32)
            block_ids[non_empty] = np.arange(k_blocks, dtype=np.uint32)
            active = blocks.reshape(bh * bw, 8, 8)[non_empty]  # (K, 8, 8)
            sub_tiles = active.reshape(k_blocks, 4, 2, 4, 2).transpose(0, 1, 3, 2, 4).reshape(-1, 4)
            uniq, tids = np.unique(sub_tiles, axis=0, return_inverse=True)
            if len(uniq) <= 65536:
                bbits = max(1, k_blocks.bit_length())
                tbits = max(1, (len(uniq) - 1).bit_length())
                bid_words = _pack_bitstream(block_ids.tolist(), bbits)
                tid_words = _pack_bitstream(tids.tolist(), tbits)
                tcol_words = _pack_bitstream(uniq.ravel().tolist(), cbits)
                total = (
                    _uvec4_bytes(len(bid_words))
                    + _uvec4_bytes(len(tid_words))
                    + _uvec4_bytes(len(tcol_words))
                    + _uvec4_bytes(len(palette_words))
                )
                glsl = (
                    f'const uvec4 {p}wseeBlockIds[]=uvec4[]({_pack_uvec4_words(bid_words)});\n'
                    f'const uvec4 {p}wseeTileIds[]=uvec4[]({_pack_uvec4_words(tid_words)});\n'
                    f'const uvec4 {p}wseeTileColors[]=uvec4[]({_pack_uvec4_words(tcol_words)});\n'
                    f'const uvec4 {p}wseePalette[]=uvec4[]({_pack_uvec4_words(palette_words)});\n'
                    f'vec4 {p}wseeStaticColor(ivec2 pixel){{\n'
                    f'    uvec2 px=uvec2(clamp(pixel,ivec2(0),ivec2({tex_w - 1},{tex_h - 1})));\n'
                    f'    uint bslot=(px.y>>3u)*{bw}u+(px.x>>3u);\n'
                    f'    {_glsl_read_bits(p + "wseeBlockIds", "bslot", bbits, "bid")}\n'
                    f'    if(bid=={k_blocks}u)return vec4(0.0);\n'
                    f'    uint slot=(bid<<4u)|((px.y&6u)<<1u)|((px.x&6u)>>1u);\n'
                    f'    {_glsl_read_bits(p + "wseeTileIds", "slot", tbits, "tile")}\n'
                    f'    uint entry=(tile<<2u)|((px.y&1u)<<1u)|(px.x&1u);\n'
                    f'    {_glsl_read_bits(p + "wseeTileColors", "entry", cbits, "color")}\n'
                    f'    uint rgba={p}wseePalette[color>>2u][color&3u];\n'
                    f'    return vec4(rgba&255u,(rgba>>8u)&255u,(rgba>>16u)&255u,rgba>>24u)*(1.0/255.0);\n'
                    f'}}\n'
                )
                info = dict(mode=1, tex_w=tex_w, tex_h=tex_h, cols=bw, ts_shift=1,
                            bbits=bbits, tbits=tbits, cbits=cbits, k_blocks=k_blocks,
                            bid=bid_words, tid=tid_words, tcol=tcol_words, pal=palette_words)
                candidates.append((total, 4, glsl, info))

    # Candidate C: Direct 24-bit RGB tiles (2 lookups instead of 3, drops huge palettes on opaque models!).
    if all_opaque:
        rgb = masked[:, :, :3]
        for ts in (2, 4):
            ts_shift = 1 if ts == 2 else 2
            ts_mask = ts - 1
            pad_h, pad_w = (-tex_h) % ts, (-tex_w) % ts
            padded = np.pad(rgb, ((0, pad_h), (0, pad_w), (0, 0)), mode='constant', constant_values=0)
            ph, pw = padded.shape[:2]
            cols = pw // ts
            tiles = padded.reshape(ph // ts, ts, cols, ts, 3).transpose(0, 2, 1, 3, 4).reshape(-1, ts * ts * 3)
            uniq, tids = np.unique(tiles, axis=0, return_inverse=True)
            if len(uniq) > 65536:
                continue
            tbits = max(1, (len(uniq) - 1).bit_length())
            tid_words = _pack_bitstream(tids.tolist(), tbits)
            raw_bytes = uniq.ravel().astype(np.uint8)
            pad_len = (-len(raw_bytes)) % 4 + 4  # +4 sentinel bytes so (w+1) never reads OOB
            raw_padded = np.pad(raw_bytes, (0, pad_len), mode='constant', constant_values=0)
            rgb_words = np.frombuffer(raw_padded.tobytes(), dtype='<u4').tolist()
            total = _uvec4_bytes(len(tid_words)) + _uvec4_bytes(len(rgb_words))
            glsl = (
                f'const uvec4 {p}wseeTileIds[]=uvec4[]({_pack_uvec4_words(tid_words)});\n'
                f'const uvec4 {p}wseeTileRgb[]=uvec4[]({_pack_uvec4_words(rgb_words)});\n'
                f'vec4 {p}wseeStaticColor(ivec2 pixel){{\n'
                f'    uvec2 px=uvec2(clamp(pixel,ivec2(0),ivec2({tex_w - 1},{tex_h - 1})));\n'
                f'    uint slot=(px.y>>{ts_shift}u)*{cols}u+(px.x>>{ts_shift}u);\n'
                f'    {_glsl_read_bits(p + "wseeTileIds", "slot", tbits, "tile")}\n'
                f'    uint entry=(tile<<{ts_shift * 2}u)|((px.y&{ts_mask}u)<<{ts_shift}u)|(px.x&{ts_mask}u);\n'
                f'    uint b=entry*3u,w=b>>2u,sh=(b&3u)<<3u;\n'
                f'    uint lo={p}wseeTileRgb[w>>2u][w&3u];\n'
                f'    uint rgb=sh<=8u?(lo>>sh):((lo>>sh)|({p}wseeTileRgb[(w+1u)>>2u][(w+1u)&3u]<<(32u-sh)));\n'
                f'    return vec4(float(rgb&255u),float((rgb>>8u)&255u),float((rgb>>16u)&255u),255.0)*(1.0/255.0);\n'
                f'}}\n'
            )
            info = dict(mode=2, tex_w=tex_w, tex_h=tex_h, cols=cols, ts_shift=ts_shift,
                        bbits=0, tbits=tbits, cbits=0, k_blocks=0,
                        bid=[], tid=tid_words, tcol=rgb_words, pal=[])
            candidates.append((total, 2, glsl, info))

    if not candidates:
        return None
    best_bytes, _, best_glsl, best_info = min(candidates, key=lambda c: (c[0], c[1]))
    return best_glsl, best_bytes, best_info


def _compact_entity_textures(fsh: str, models: list[dict]) -> str:
    """Replace entity.fsh's static texture tables with UV-masked, bit-packed, zero-division decoders."""
    if not models:
        return fsh
    guard = '#if defined(PER_FACE_LIGHTING)'
    else_marker = '\n#else\nvec4 wseeStaticColor'
    if guard not in fsh or else_marker not in fsh:
        return fsh
    start = fsh.index('\n', fsh.index(guard)) + 1
    end = fsh.index(else_marker, start)

    pieces: list[str] = []
    dispatch_lines: list[str] = []
    infos: dict[int, dict] = {}
    for m in models:
        tex_path = m['source'] / 'runtime_texture.png'
        if not tex_path.is_file():
            return fsh
        with Image.open(tex_path) as im:
            rgba = np.asarray(im.convert('RGBA'))
        used = _used_texture_mask(m['source'], rgba.shape[0], rgba.shape[1])
        encoded = _encode_model_texture(m['id'], rgba, used)
        if encoded is None:
            return fsh
        pieces.append(encoded[0])
        infos[m['id']] = encoded[2]
        dispatch_lines.append(f'if(nativeGeometry=={m["id"]})return g{m["id"]}_wseeStaticColor(pixel);\n')

    if len(models) > 4:
        # Large multi-model packs: keep per-model Private arrays small (Vulkan drivers scale O(K^2)
        # with single Private array length K during vkCreateGraphicsPipelines!) and use O(1) switch()
        # dispatch + flat bundleTexSizes[] lookup.
        max_mid = max(infos)
        cases = ''.join(f'case {m["id"]}:return g{m["id"]}_wseeStaticColor(pixel);' for m in models)
        wrappers = f'vec4 wseeStaticColor(ivec2 pixel){{switch(nativeGeometry){{{cases}default:return vec4(0.0);}}}}\n'
        out = fsh[:start] + ''.join(pieces) + wrappers + fsh[end:]
        ts_sizes = ['vec2(1.0)'] * (max_mid + 1)
        for mid, info in infos.items():
            ts_sizes[mid] = f'vec2({float(info["tex_w"])},{float(info["tex_h"])})'
        out = re.sub(
            r'vec2 bundleTextureSize\(\)\{[^\}]+\}\n',
            f'const vec2 bundleTexSizes[]=vec2[]({",".join(ts_sizes)});\n'
            f'vec2 bundleTextureSize(){{return (nativeGeometry>=1 && nativeGeometry<={max_mid})?bundleTexSizes[nativeGeometry]:vec2(1.0);}}\n',
            out,
            count=1,
        )
        return out

    wrappers = 'vec4 wseeStaticColor(ivec2 pixel){\n' + ''.join(dispatch_lines) + 'return vec4(0);}\n'
    return fsh[:start] + ''.join(pieces) + wrappers + fsh[end:]


def _optimize_fragment_bitops(source: str) -> str:
    return source.replace('[i/4][i%4]', '[i>>2][i&3]')


def _compact_vertex_tables(source: str, outline: bool) -> str:
    """Bit-exact compaction of vertex shader Private arrays (outlinePackedFaces, UVs, mapCorners, bitops)."""
    # 1. Deduplicate identical g*_mapCorners arrays into one shared_mapCorners.
    corner_pat = re.compile(r'^const ivec4 (g\d+_mapCorners)\[\]=(.*);\n', re.M)
    corner_matches = list(corner_pat.finditer(source))
    if len(corner_matches) >= 2 and len({m.group(2) for m in corner_matches}) == 1:
        for m in reversed(corner_matches[1:]):
            source = source[:m.start()] + source[m.end():]
        old_corners = '|'.join(re.escape(m.group(1)) for m in corner_matches)
        source = re.sub(r'\b(?:' + old_corners + r')\b', 'shared_mapCorners', source)

    # 2. Bitwise hash lookup inside outlineIdentity (eliminates signed /4, %4 at shaderc -O0).
    source = source.replace(
        'shared_outlineDirectory[hashKey/4][hashKey%4]',
        'shared_outlineDirectory[hashKey>>2][hashKey&3]',
    )

    if outline:
        # 3a. rendertype_outline.vsh never uses floatUv.xy; strip UV tables for every canonical model!
        non_canon = _non_canonical_uv_models(source)
        if not non_canon:
            source = re.sub(r'^const vec3 g\d+_mapFloatUV\[\]=[^;]+;\n', '', source, flags=re.M)
            source = re.sub(r'^const uvec4 g\d+_mapFloatUVIndices\[\]=[^;]+;\n', '', source, flags=re.M)
            source = re.sub(r'^const uvec4 g\d+_mapPackedUV\[\]=[^;]+;\n', '', source, flags=re.M)
            source = re.sub(r'^vec3 g\d+_mapVertexUV\(int vertex\)\{[^\n]+\}\n', '', source, flags=re.M)
            source = re.sub(r'vec3 mapVertexUV\(int vertex\)\{[^}]+\}\n', '', source)
            source = source.replace(
                '    vec3 floatUv=mapVertexUV(vertex);int face=int(floatUv.z);\n',
                '    int face=(vertex>>2)%6;\n',
            )
            source = source.replace(
                '    uv=floatUv.xy/bundleTextureSize;\n',
                '    uv=vec2(0.0);\n',
            )
        else:
            # Strip UV tables for all canonical models; keep only the tiny handful of non-canonical ones.
            def _strip_if_canon(m: re.Match[str]) -> str:
                return m.group(0) if m.group(1) in non_canon else ''
            source = re.sub(r'^const vec3 (g\d+)_mapFloatUV\[\]=[^;]+;\n', _strip_if_canon, source, flags=re.M)
            source = re.sub(r'^const uvec4 (g\d+)_mapFloatUVIndices\[\]=[^;]+;\n', _strip_if_canon, source, flags=re.M)
            source = re.sub(r'^const uvec4 (g\d+)_mapPackedUV\[\]=[^;]+;\n', _strip_if_canon, source, flags=re.M)
            source = re.sub(r'^vec3 (g\d+)_mapVertexUV\(int vertex\)\{[^\n]+\}\n', _strip_if_canon, source, flags=re.M)
            if len(non_canon) >= 12:
                cases = ''.join(f'case {int(g[1:])}:return {g}_mapVertexUV(vertex);' for g in sorted(non_canon, key=lambda s: int(s[1:])))
                uv_fn = f'vec3 mapVertexUV(int vertex){{switch(nativeGeometry){{{cases}default:return vec3(0.0,0.0,float((vertex>>2)%6));}}}}\n'
            else:
                arms = ''.join(f'if(nativeGeometry=={int(g[1:])})return {g}_mapVertexUV(vertex);' for g in sorted(non_canon, key=lambda s: int(s[1:])))
                uv_fn = f'vec3 mapVertexUV(int vertex){{{arms}return vec3(0.0,0.0,float((vertex>>2)%6));}}\n'
            source = re.sub(
                r'vec3 mapVertexUV\(int vertex\)\{[^}]+\}\n',
                uv_fn,
                source,
                count=1,
            )
            source = source.replace(
                '    uv=floatUv.xy/bundleTextureSize;\n',
                '    uv=vec2(0.0);\n',
            )
        return flatten_bundle_shaders.flatten_vertex_shader(source, outline=True)

    # 3b. entity.vsh: 8x-compact g*_outlinePackedFaces by indexing per carrier face (54/copy)
    # instead of per (corner * 6) (432/copy), using a 6-uint inline corner-order LUT.
    source = _compact_outline_packed_faces(source)

    # 3c. entity.vsh: per-model 2x-compact g*_mapPackedUV & deduplicate g*_mapFloatUV for every canonical model.
    non_canon = _non_canonical_uv_models(source)
    source = _compact_entity_uv_tables(source, skip=non_canon)
    return flatten_bundle_shaders.flatten_vertex_shader(source, outline=False)


def _non_canonical_uv_models(source: str) -> set[str]:
    """Return set of model prefixes (e.g. 'g155') where any non-zero vertex UV has face != (vertex>>2)%6."""
    bad: set[str] = set()
    for m in re.finditer(r'^const uvec4 (g\d+)_mapPackedUV\[\]=uvec4\[\]\(([^;]+)\);', source, re.M):
        g, body = m.group(1), m.group(2)
        fn = re.search(rf'vec3 {g}_mapVertexUV\(int vertex\)\{{([^\}}]+)\}}', source)
        if not fn:
            bad.add(g); continue
        ms = re.search(r'v>>(\d+)u\)\)', fn.group(1))
        if not ms:
            bad.add(g); continue
        shift = int(ms.group(1))
        words = [int(x) for x in re.findall(r'(\d+)u', body)]
        for idx, v in enumerate(words):
            if v != 0 and (v >> shift) != ((idx >> 2) % 6):
                bad.add(g); break
    for m in re.finditer(r'^const vec3 (g\d+)_mapFloatUV\[\]=vec3\[\]\(([^;]+)\);', source, re.M):
        g, body = m.group(1), m.group(2)
        mi = re.search(rf'^const uvec4 {g}_mapFloatUVIndices\[\]=uvec4\[\]\(([^;]+)\);', source, re.M)
        if not mi:
            bad.add(g); continue
        vals = [tuple(map(float, x)) for x in re.findall(r'vec3\(([^,]+),([^,]+),([^)]+)\)', body)]
        iwords = [int(x) for x in re.findall(r'(\d+)u', mi.group(1))]
        for vi in range(len(iwords) * 2):
            uid = (iwords[vi >> 1] >> ((vi & 1) * 16)) & 0xFFFF
            if uid >= len(vals):
                continue
            u, v, z = vals[uid]
            if (u != 0.0 or v != 0.0 or z != 0.0) and int(round(z)) != ((vi >> 2) % 6):
                bad.add(g); break
    return bad


def _compact_outline_packed_faces(source: str) -> str:
    """Replace 432-entry/copy outlinePackedFaces with 54-entry/copy model-face IDs + inline corner LUT."""
    arr_pat = re.compile(r'^const uvec4 (g\d+)_outlinePackedFaces\[\]=uvec4\[\]\(([^;]+)\);\n', re.M)
    for m in reversed(list(arr_pat.finditer(source))):
        g, body = m.group(1), m.group(2)
        fn_pat = re.compile(rf'int {g}_outlinePackedFaceVertex\(int identity,int face\)\{{[^}}]+\}}\n')
        fm = fn_pat.search(source)
        if not fm:
            continue
        words = [int(x) for x in re.findall(r'(\d+)u', body)]
        entries: list[int] = []
        for w in words:
            entries.append(w & 0xFFFF)
            entries.append((w >> 16) & 0xFFFF)
        if len(entries) % 432 != 0:
            continue
        n_copies = len(entries) // 432
        face_ids: list[int] = []
        corner_lut: dict[int, dict[int, int]] = {f: {} for f in range(6)}
        valid = True
        for copy in range(n_copies):
            for ccube in range(9):
                for cface in range(6):
                    verts = []
                    for lc in range(8):
                        v = entries[(copy * 72 + ccube * 8 + lc) * 6 + cface]
                        if v != 0xFFFF:
                            verts.append((lc, v))
                    if not verts:
                        face_ids.append(0xFFFF)
                        continue
                    # Bit 15 marks a face that also stands for the opposite side (face_carrier.PAIRED).
                    paired = verts[0][1] & 0x8000
                    if any((v & 0x8000) != paired for _, v in verts):
                        valid = False
                        break
                    verts = [(lc, v & 0x7FFF) for lc, v in verts]
                    mface = verts[0][1] // 4
                    if any(v // 4 != mface for _, v in verts):
                        valid = False
                        break
                    for lc, v in verts:
                        qc = v - mface * 4
                        prev = corner_lut[cface].get(lc)
                        if prev is not None and prev != qc:
                            valid = False
                            break
                        corner_lut[cface][lc] = qc
                    if not valid:
                        break
                    face_ids.append(mface | paired)
                if not valid:
                    break
            if not valid:
                break
        if not valid:
            continue
        # Encode each cface's 8 local corners as 8 x 4-bit nibbles (0..3 = valid corner, 15 = invalid).
        lut_words = []
        for f in range(6):
            w = 0
            for lc in range(8):
                nib = corner_lut[f].get(lc, 15)
                w |= (nib & 15) << (lc * 4)
            lut_words.append(w)
        if len(face_ids) % 2:
            face_ids.append(0xFFFF)
        packed_words = [face_ids[i] | (face_ids[i + 1] << 16) for i in range(0, len(face_ids), 2)]
        max_id = n_copies * 72
        lut_expr = (
            f'face==0?{lut_words[0]}u:(face==1?{lut_words[1]}u:(face==2?{lut_words[2]}u:'
            f'(face==3?{lut_words[3]}u:(face==4?{lut_words[4]}u:{lut_words[5]}u))))'
        )
        new_arr = f'const uvec4 {g}_outlinePackedFaces[]=uvec4[]({_pack_uvec4_words(packed_words)});\n'
        new_fn = (
            f'int {g}_outlinePackedFaceVertex(int identity,int face){{\n'
            f'    if(identity<0 || identity>={max_id} || face<0 || face>=6)return -1;\n'
            f'    int copy=identity/72,rem=identity-copy*72;\n'
            f'    uint lut={lut_expr};\n'
            f'    uint qc=(lut>>uint((rem&7)*4))&15u;\n'
            f'    if(qc>3u)return -1;\n'
            f'    int cf=copy*54+(rem>>3)*6+face;\n'
            f'    uint mf=({g}_outlinePackedFaces[cf>>3][(cf>>1)&3]>>uint((cf&1)*16))&65535u;\n'
            f'    return mf==65535u?-1:(int(mf&32767u)<<2)+int(qc)+int(mf&32768u);\n'
            f'}}\n'
        )
        # Replace the later span first so offsets stay valid.
        if fm.start() > m.start():
            source = source[:fm.start()] + new_fn + source[fm.end():]
            source = source[:m.start()] + new_arr + source[m.end():]
        else:
            source = source[:m.start()] + new_arr + source[m.end():]
            source = source[:fm.start()] + new_fn + source[fm.end():]
    return source


def _compact_entity_uv_tables(source: str, skip: set[str] | None = None) -> str:
    """Shrink mapPackedUV (2x via 16-bit packing) and mapFloatUV (exact unique vec2s + bit-packed indices)."""
    skip = skip or set()
    # 1. Compact g*_mapPackedUV: drop face bits (shift <= 16), pack 2 vertices per uint32.
    packed_pat = re.compile(
        r'^const uvec4 (g\d+)_mapPackedUV\[\]=uvec4\[\]\(([^;]+)\);\n'
        r'vec3 \1_mapVertexUV\(int vertex\)\{([^\}]+)\}\n',
        re.M,
    )
    for m in reversed(list(packed_pat.finditer(source))):
        g, body, fn_body = m.group(1), m.group(2), m.group(3)
        if g in skip:
            continue
        ms = re.search(r'float\(v&(\d+)u\)/([0-9.]+),float\(\(v>>(\d+)u\)&(\d+)u\)/([0-9.]+),float\(v>>(\d+)u\)', fn_body)
        if not ms:
            continue
        umask, uscale, vshift, vmask, vscale, fshift = (
            int(ms.group(1)), ms.group(2), int(ms.group(3)), int(ms.group(4)), ms.group(5), int(ms.group(6))
        )
        if fshift > 16:
            continue
        uv_mask = (1 << fshift) - 1
        words = [int(x) for x in re.findall(r'(\d+)u', body)]
        if len(words) % 2:
            words.append(0)
        packed16 = [(words[i] & uv_mask) | ((words[i + 1] & uv_mask) << 16) for i in range(0, len(words), 2)]
        inv_u = f'*{1.0 / float(uscale):.12g}' if float(uscale) != 1.0 else ''
        inv_v = f'*{1.0 / float(vscale):.12g}' if float(vscale) != 1.0 else ''
        new_block = (
            f'const uvec4 {g}_mapPackedUV[]=uvec4[]({_pack_uvec4_words(packed16)});\n'
            f'vec3 {g}_mapVertexUV(int vertex){{'
            f'uint v=({g}_mapPackedUV[vertex>>3][(vertex>>1)&3]>>uint((vertex&1)*16))&65535u;'
            f'return vec3(float(v&{umask}u){inv_u},float((v>>{vshift}u)&{vmask}u){inv_v},float((vertex>>2)%6));}}\n'
        )
        source = source[:m.start()] + new_block + source[m.end():]

    # 2. Compact g*_mapFloatUV: deduplicate (u, v) ignoring redundant face z -> exact vec2[] + bitstream indices!
    float_pat = re.compile(
        r'^const vec3 (g\d+)_mapFloatUV\[\]=vec3\[\]\(([^;]+)\);\n'
        r'const uvec4 \1_mapFloatUVIndices\[\]=uvec4\[\]\(([^;]+)\);\n'
        r'vec3 \1_mapVertexUV\(int vertex\)\{[^\}]+\}\n',
        re.M,
    )
    for m in reversed(list(float_pat.finditer(source))):
        g, uv_body, idx_body = m.group(1), m.group(2), m.group(3)
        if g in skip:
            continue
        raw_vals = re.findall(r'vec3\(([^,]+),([^,]+),([^)]+)\)', uv_body)
        idx_words = [int(x) for x in re.findall(r'(\d+)u', idx_body)]
        n_verts = len(idx_words) * 2
        uniq_uvs: list[tuple[str, str]] = []
        uv_to_id: dict[tuple[str, str], int] = {}
        new_ids: list[int] = []
        valid = True
        for vi in range(n_verts):
            old_id = (idx_words[vi >> 1] >> ((vi & 1) * 16)) & 0xFFFF
            if old_id >= len(raw_vals):
                valid = False
                break
            pair = (raw_vals[old_id][0], raw_vals[old_id][1])
            nid = uv_to_id.get(pair)
            if nid is None:
                nid = len(uniq_uvs)
                uv_to_id[pair] = nid
                uniq_uvs.append(pair)
            new_ids.append(nid)
        if not valid or not uniq_uvs or len(uniq_uvs) > 65535:
            continue
        ibits = max(1, (len(uniq_uvs) - 1).bit_length())
        packed_idx = _pack_bitstream(new_ids, ibits)
        # Only apply if strictly smaller in Private array bytes.
        old_bytes = len(raw_vals) * 12 + _uvec4_bytes(len(idx_words))
        new_bytes = len(uniq_uvs) * 8 + _uvec4_bytes(len(packed_idx))
        if new_bytes >= old_bytes:
            continue
        uv_decl = ','.join(f'vec2({u},{v})' for u, v in uniq_uvs)
        new_block = (
            f'const vec2 {g}_mapFloatUV[]=vec2[]({uv_decl});\n'
            f'const uvec4 {g}_mapFloatUVIndices[]=uvec4[]({_pack_uvec4_words(packed_idx)});\n'
            f'vec3 {g}_mapVertexUV(int vertex){{'
            f'{_glsl_read_bits(g + "_mapFloatUVIndices", "vertex", ibits, "uid")}'
            f'return vec3({g}_mapFloatUV[uid],float((vertex>>2)%6));}}\n'
        )
        source = source[:m.start()] + new_block + source[m.end():]
    return source


def _guard_non_oit_pipelines(source: str) -> str:
    """Restrict entity WSEE shader tables to non-OIT, non-glint entity_cutout/translucent pipelines."""
    old = '#if defined(PER_FACE_LIGHTING) && defined(ALPHA_CUTOUT) && !defined(NO_OVERLAY) && !defined(EMISSIVE) && !defined(DISSOLVE) && !defined(APPLY_TEXTURE_MATRIX)'
    new = old + ' && !defined(OIT) && !defined(GLINT)'
    return source.replace(old, new)


def optimize_bundle(generated: dict[str, str], models: list[dict]) -> dict[str, str]:
    """Apply all lossless shader optimizations to a bundle's generated shader dict."""
    banded = any(m.get('band_bytes', 16384) < 16384 for m in models)
    out = dict(generated)
    if 'entity.vsh' in out:
        v = out['entity.vsh']
        v = compact_outline_directory(v)
        v = _strip_dead_tables(v, outline=False)
        v = _optimize_digit(v, banded=banded)
        v = _compact_native_expressions(v)
        v = _compact_root_decoders(v)
        v = _optimize_map_pose(v, outline=False, banded=banded)
        v = _dedupe_outline_identity(v)
        v = _strip_dead_legacy_decoders(v)
        v = _compact_vertex_tables(v, outline=False)
        v = _guard_non_oit_pipelines(v)
        out['entity.vsh'] = v
    if 'rendertype_outline.vsh' in out:
        o = out['rendertype_outline.vsh']
        o = compact_outline_directory(o)
        o = _strip_dead_tables(o, outline=True)
        o = _optimize_digit(o, banded=banded)
        o = _compact_native_expressions(o)
        o = _compact_root_decoders(o)
        o = _optimize_map_pose(o, outline=True, banded=banded)
        o = _dedupe_outline_identity(o)
        o = _strip_dead_legacy_decoders(o)
        o = _compact_vertex_tables(o, outline=True)
        out['rendertype_outline.vsh'] = o
    if 'rendertype_outline.vsh' in out and 'rendertype_outline.fsh' in out:
        out['rendertype_outline.vsh'], out['rendertype_outline.fsh'] = _compact_outline_pass(
            out['rendertype_outline.vsh'], out['rendertype_outline.fsh'], models
        )
    if 'entity.fsh' in out:
        out['entity.fsh'] = _compact_entity_textures(out['entity.fsh'], models)
        out['entity.fsh'] = _optimize_fragment_bitops(out['entity.fsh'])
        out['entity.fsh'] = _guard_non_oit_pipelines(out['entity.fsh'])
    if 'rendertype_outline.fsh' in out:
        out['rendertype_outline.fsh'] = _optimize_fragment_bitops(out['rendertype_outline.fsh'])
    return out
