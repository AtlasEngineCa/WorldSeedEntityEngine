"""Minecraft 26.2 standing copper-golem carrier attribute identities.

Source: CopperGolemModel.createBodyLayer and ModelPart.Polygon. The FIXED
item context plus statue root rotation flips Y/Z normals. Unlike gl_VertexID,
these attributes do not depend on StagedVertexBuffer's mixed-format offsets.
"""
import numpy as np
import math
import random

CUBES=[(0,15,8,6,6),(0,0,8,5,10),(56,0,2,3,2),(37,8,2,4,2),
       (37,0,4,4,4),(36,16,3,10,4),(50,16,3,10,4),(0,27,4,5,4),(16,27,4,5,4)]
NORMALS=[(0,1,0),(0,-1,0),(-1,0,0),(0,0,1),(1,0,0),(0,0,-1)]

def attributes():
    uv=[];normals=[];corners=[]
    for u,v,w,h,d in CUBES:
        u0,u1,u2,u22,u3,u4=u,u+d,u+d+w,u+d+w+w,u+d+w+d,u+d+w+d+w
        v0,v1,v2=v,v+d,v+d+h
        for normal,(a,b,c,e) in zip(NORMALS,[(u1,v0,u2,v1),(u2,v1,u22,v0),(u0,v1,u1,v2),
                                           (u1,v1,u2,v2),(u2,v1,u3,v2),(u3,v1,u4,v2)]):
            for corner,point in enumerate([(c,b),(a,b),(a,e),(c,e)]):
                uv.append(point);normals.append(normal);corners.append(corner)
    return np.asarray(uv),np.asarray(normals),np.asarray(corners)

def shader():
    uv,normals,corners=attributes();lookup={}
    for point,normal,corner in zip(uv,normals,corners):
        axis=int(np.argmax(np.abs(normal)));face=axis*2+int(normal[axis]>0)
        key=int(point[0])|(int(point[1])<<7)|(face<<14)
        assert key not in lookup or lookup[key]==corner
        lookup[key]=int(corner)
    best=None
    for multiplier in range(1,4096,2):
        table=[0]*512;longest=0
        for key,corner in lookup.items():
            slot=((key*multiplier)^(key>>7))&511;probes=1
            while table[slot]:slot=(slot+1)&511;probes+=1
            table[slot]=(key+1)|(corner<<17);longest=max(longest,probes)
        if best is None or longest<best[0]:best=(longest,multiplier,table)
        if longest<=3:break
    probes,multiplier,table=best
    rows=[table[i:i+4] for i in range(0,512,4)]
    code='const uvec4 carrierCorners[]=uvec4[]('+','.join('uvec4('+','.join(str(x)+'u' for x in row)+')' for row in rows)+');\n'
    code+=f'''int carrierCorner(){{
    ivec2 uv=ivec2(round(UV0*64.0));
    int axis=abs(Normal.x)>.5?0:(abs(Normal.y)>.5?1:2);
    int face=axis*2+(Normal[axis]>0.0?1:0);
    uint key=uint(uv.x|(uv.y<<7)|(face<<14));
    int slot=int(((key*{multiplier}u)^(key>>7u))&511u);
    for(int probe=0;probe<{probes};probe++){{
        uint entry=carrierCorners[slot/4][slot%4];
        if((entry&131071u)==key+1u)return int(entry>>17u);
        slot=(slot+1)&511;
    }}
    return -1;
}}
'''
    return code


def tagged_carriers(copies):
    """Build full per-vertex identities without depending on ``gl_VertexID``.

    Each composite copy receives a deterministic rigid rotation. The resulting
    byte-quantized normal identifies (copy, original face); UV plus that face
    identifies the full vertex within the 216-vertex copper-golem mesh. The
    first copy stays unrotated for easy inspection.

    ``quaternions`` are local-model transforms in xyzw order. ``uv`` and
    ``normals`` are the exact attributes to tile into each carrier draw.
    ``ideal_normals`` is provided for client-side validation before vanilla's
    signed-byte quantization.
    """
    if not isinstance(copies, int) or copies < 1:
        raise ValueError("copies must be a positive integer")

    uv, legacy_normals, _ = attributes()
    if len(uv) != 216:
        raise AssertionError("Copper-golem carrier must contain 216 vertices")

    def multiply(a, b):
        ax, ay, az, aw = a
        bx, by, bz, bw = b
        return (aw*bx + ax*bw + ay*bz - az*by,
                aw*by - ax*bz + ay*bw + az*bx,
                aw*bz + ax*by - ay*bx + az*bw,
                aw*bw - ax*bx - ay*by - az*bz)

    def rotate(q, vector):
        x, y, z, w = q
        vx, vy, vz = vector
        tx, ty, tz = 2*(y*vz-z*vy), 2*(z*vx-x*vz), 2*(x*vy-y*vx)
        return (vx+w*tx+(y*tz-z*ty),
                vy+w*ty+(z*tx-x*tz),
                vz+w*tz+(x*ty-y*tx))

    def unit_quaternion(rng):
        # Shoemake's uniform S^3 sampling with a fixed local seed.
        a, b, c = rng.random(), rng.random(), rng.random()
        return (math.sqrt(1-a)*math.sin(2*math.pi*b),
                math.sqrt(1-a)*math.cos(2*math.pi*b),
                math.sqrt(a)*math.sin(2*math.pi*c),
                math.sqrt(a)*math.cos(2*math.pi*c))

    def quantize_normal(vector):
        # BufferBuilder: signed byte = trunc(clamp(component)*127), then the
        # shader receives the normalized byte value through RGBA8_SNORM.
        raw = [max(-1.0, min(1.0, float(component))) for component in vector]
        byte = [math.trunc(component*127.0) for component in raw]
        return byte, tuple(component/127.0 for component in byte)

    def grid_keys(byte):
        # Decode Normal on a 1/16 lattice. Include every key reached by a
        # one-byte per-component perturbation, including boundary roundings.
        axes = []
        for component in byte:
            choices = set()
            for neighbor in range(max(-127, component-1), min(127, component+1)+1):
                choices.add(math.floor((neighbor/127.0)*16.0+0.5))
            axes.append(sorted(choices))
        return {(x+16) | ((y+16) << 6) | ((z+16) << 12)
                for x in axes[0] for y in axes[1] for z in axes[2]}

    base_faces = []
    for normal in legacy_normals:
        axis = int(np.argmax(np.abs(normal)))
        base_faces.append(axis*2 + int(normal[axis] > 0))

    rng = random.Random(0x4D4150)
    desired_rotations = [(0.0, 0.0, 0.0, 1.0)]
    occupied = {}
    for normal in ((0, 1, 0), (0, -1, 0), (-1, 0, 0),
                   (0, 0, 1), (1, 0, 0), (0, 0, -1)):
        axis = int(np.argmax(np.abs(normal)))
        face = axis*2 + int(normal[axis] > 0)
        byte, _ = quantize_normal(normal)
        for key in grid_keys(byte):
            previous = occupied.setdefault(key, (0, face))
            if previous != (0, face):
                raise AssertionError("Identity carrier normal neighborhoods overlap")

    # Reject rotations until all six face tags have disjoint one-byte error
    # neighborhoods from every prior copy and every other face in this copy.
    # This is deterministic and normally finds all 18 copies in a few dozen
    # candidates; the finite cap makes resource-pack generation fail closed.
    for copy in range(1, copies):
        for _attempt in range(10000):
            rotation = unit_quaternion(rng)
            candidate = []
            for normal in ((0, 1, 0), (0, -1, 0), (-1, 0, 0),
                           (0, 0, 1), (1, 0, 0), (0, 0, -1)):
                axis = int(np.argmax(np.abs(normal)))
                face = axis*2 + int(normal[axis] > 0)
                byte, _ = quantize_normal(rotate(rotation, normal))
                keys = grid_keys(byte)
                if any(key in occupied for key in keys) or any(keys & prior for _, prior in candidate):
                    break
                candidate.append((face, keys))
            else:
                desired_rotations.append(rotation)
                for face, keys in candidate:
                    for key in keys:
                        occupied[key] = (copy, face)
                break
        else:
            raise ValueError(f"Could not find a disjoint carrier rotation for copy {copy}")

    # Baked model normals already include the legacy statue-facing convention.
    # Conjugating by Y-180 compensates for ItemDisplayRenderer's outer Y-180:
    # Ypi * localR * Ypi == desiredR.
    y_pi = (0.0, 1.0, 0.0, 0.0)
    local_rotations = [(0.0, 0.0, 0.0, 1.0)] + [
        multiply(multiply(y_pi, q), y_pi) for q in desired_rotations[1:]]

    face_uv_index = {}
    for index, (point, face) in enumerate(zip(uv, base_faces)):
        u, v = (int(round(float(value))) for value in point)
        key = u | (v << 7) | (face << 14)
        if key in face_uv_index:
            raise AssertionError(f"UV plus face does not identify carrier vertex {index}")
        face_uv_index[key] = index

    ideal_normals = np.empty((copies*216, 3), dtype=np.float32)
    packed_normals = np.empty_like(ideal_normals)
    for copy, rotation in enumerate(desired_rotations):
        for index, normal in enumerate(legacy_normals):
            ideal = rotate(rotation, tuple(float(v) for v in normal))
            byte, decoded = quantize_normal(ideal)
            target = copy*216+index
            ideal_normals[target] = ideal
            packed_normals[target] = decoded

    def make_table(entries, size, value_shift, label):
        best = None
        for multiplier in range(1, 4096, 2):
            table = [0]*size
            longest = 0
            for key, value in entries.items():
                slot = ((key*multiplier) ^ (key >> 7)) & (size-1)
                probes = 1
                while table[slot]:
                    slot = (slot+1) & (size-1)
                    probes += 1
                    if probes > size:
                        break
                if probes > size:
                    break
                table[slot] = ((value+1) << value_shift) | (key+1)
                longest = max(longest, probes)
            else:
                if best is None or longest < best[0]:
                    best = (longest, multiplier, table)
                if longest <= 4:
                    break
        if best is None:
            raise ValueError(f"Could not construct {label} lookup")
        return best

    normal_entries = {key: copy*6+face for key, (copy, face) in occupied.items()}
    normal_table_size = 512 if len(normal_entries) <= 256 else 1024
    normal_max, normal_multiplier, normal_table = make_table(
        normal_entries, normal_table_size, 18, "normal-tag")
    uv_max, uv_multiplier, uv_table = make_table(face_uv_index, 512, 17, "UV-face")

    def glsl_table(name, table):
        rows = [table[i:i+4] for i in range(0, len(table), 4)]
        return f"const uvec4 {name}[]=uvec4[](" + ",".join(
            "uvec4(" + ",".join(f"{value}u" for value in row) + ")" for row in rows) + ");\n"

    code = glsl_table("carrierNormalTags", normal_table)
    code += glsl_table("carrierFaceVertices", uv_table)
    code += f'''int carrierVertex(){{
    ivec3 normalGrid=ivec3(floor(Normal*16.0+vec3(0.5)));
    uint normalKey=uint((normalGrid.x+16)|((normalGrid.y+16)<<6)|((normalGrid.z+16)<<12));
    int normalSlot=int(((normalKey*{normal_multiplier}u)^(normalKey>>7u))&{normal_table_size-1}u);
    int tag=-1;
    for(int probe=0;probe<{normal_max};probe++){{
        uint entry=carrierNormalTags[normalSlot/4][normalSlot%4];
        if((entry&262143u)==normalKey+1u){{tag=int(entry>>18u)-1;break;}}
        normalSlot=(normalSlot+1)&{normal_table_size-1};
    }}
    if(tag<0)return -1;
    ivec2 uv=ivec2(floor(UV0*64.0+vec2(0.5)));
    uint uvKey=uint(uv.x|(uv.y<<7)|((tag%6)<<14));
    int uvSlot=int(((uvKey*{uv_multiplier}u)^(uvKey>>7u))&511u);
    for(int probe=0;probe<{uv_max};probe++){{
        uint entry=carrierFaceVertices[uvSlot/4][uvSlot%4];
        if((entry&131071u)==uvKey+1u)return (tag/6)*216+int(entry>>17u)-1;
        uvSlot=(uvSlot+1)&511;
    }}
    return -1;
}}
'''

    return {
        "quaternions": [list(q) for q in local_rotations],
        "uv": np.tile(uv, (copies, 1)).astype(np.float32),
        "normals": packed_normals,
        "ideal_normals": ideal_normals,
        "shader": code,
        "metadata": {
            "vertices_per_copy": 216,
            "copies": copies,
            "normal_expanded_keys": len(normal_entries),
            "normal_table_size": normal_table_size,
            "normal_max_probes": normal_max,
            "uv_table_size": len(uv_table),
            "uv_max_probes": uv_max,
        },
    }
