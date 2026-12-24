"""Position/UV identity for the native_outline vanilla vertex format.

Unlike the production normal tags this uses only Position and UV0. Shared
face vertices identify a canonical cube corner; face UVs must consequently be
reconstructed in the fragment stage. The matching manifest capability is required.
"""
import numpy as np
from map_carrier import attributes

# CopperGolemModel.createBodyLayer, standing statue root (y=0,zRot=pi).
BOXES = [((-4,-11,-3),(8,6,6),0),((-4,-16,-5),(8,5,10),.015),
         ((-1,-13,-6),(2,3,2),0),((-1,-20,-1),(2,4,2),-.015),
         ((-2,-24,-2),(4,4,4),-.015),((-7,-12,-2),(3,10,4),0),
         ((4,-12,-2),(3,10,4),0),((-4,-5,-2),(4,5,4),0),
         ((0,-5,-2),(4,5,4),0)]
FACE_CORNERS = np.array([[5,4,0,1],[3,2,6,7],[0,4,6,2],
                         [1,0,2,3],[5,1,3,7],[4,5,7,6]])
PROJECTION = np.array([-.71,.70,-.05])
PROJECTION /= np.linalg.norm(PROJECTION)


def carrier(copies):
    uv,_,_=attributes()
    positions=[]; identities=[]
    for cube,(low,size,grow) in enumerate(BOXES):
        for corners in FACE_CORNERS:
            for c in corners:
                bits=np.array([c&1,(c>>1)&1,(c>>2)&1])
                positions.append((np.array(low)-grow+bits*(np.array(size)+2*grow))/16*np.array([-1,-1,1]))
                identities.append(cube*8+int(c))
    positions=np.asarray(positions); identities=np.asarray(identities)
    heights=positions@PROJECTION
    # Shared UV/corner copies are equivalent for geometry, not texture sampling.
    table={}
    for point,identity,height in zip(uv,identities,heights):
        table.setdefault(tuple(point),{})[int(identity)]=float(height)
    gap=min(abs(a-b) for g in table.values() for ia,a in g.items() for ib,b in g.items() if ia<ib)
    assert gap>.12
    # UVs include the texture edge at 64, hence a 65x65 vertex grid.
    directories=np.zeros(4228,dtype=np.uint32);candidates=[]
    for (u,v),choices in sorted(table.items()):
        directories[int(u)+65*int(v)]=len(candidates)*4+len(choices)
        candidates.extend(choices.items())
    def array(name,kind,rows):
        return 'const '+kind+' '+name+'[]='+kind+'[]('+','.join(kind+'('+','.join(str(x) for x in row)+')' for row in rows)+');\n'
    code=array('outlineDirectory','uvec4',[[str(int(x))+'u' for x in directories[i:i+4]] for i in range(0,len(directories),4)])
    code+=array('outlineCandidate','vec2',[[str(identity)+'.0',f'{height:.10f}'] for identity,height in candidates])
    code+=f'''
int outlineIdentity(inout vec3 position, float anchorY){{
    float height=position.y-anchorY;
    int copy=int(floor(height/4.0));
    if(copy<0 || copy>={copies})return -1;
    height-=float(copy)*4.0+1.0;
    ivec2 uv=ivec2(round(UV0*64.0));
    if(any(lessThan(uv,ivec2(0))) || any(greaterThan(uv,ivec2(64))))return -1;
    int key=uv.x+65*uv.y;
    uint directory=outlineDirectory[key/4][key%4];
    int count=int(directory&3u),start=int(directory>>2u),found=-1;
    float best=.04,offset=0.0;
    for(int i=0;i<3;i++){{
        if(i>=count)break;
        vec2 candidate=outlineCandidate[start+i];
        float error=abs(height-candidate.y);
        if(error<best){{best=error;found=int(candidate.x);offset=candidate.y;}}
    }}
    if(found<0)return -1;
    position.y-=float(copy)*4.0+1.0+offset;
    return copy*72+found;
}}
'''
    # ItemTransform's -0.5 translation is cancelled by the local transform.
    # Keep X/Z microscopic (X carries native progress), while Y tags copies.
    x_axis=np.cross(PROJECTION,[0,0,1]);x_axis/=np.linalg.norm(x_axis)
    rotation=np.stack([x_axis,PROJECTION,np.cross(x_axis,PROJECTION)])
    linear=np.diag([1e-6,1,1e-6])@rotation
    tagged=np.tile(positions@linear.T*np.array([-1,1,-1]),(copies,1)).astype('f4')
    tagged[:,1]+=np.repeat(np.arange(copies)*4+1,216)
    from scipy.spatial.transform import Rotation
    quaternion=Rotation.from_matrix(rotation).as_quat().tolist()
    transforms=[dict(translation=[.5,1.5+copy*4,.5],left_rotation=[0,0,0,1],
                     scale=[1e-6,1,1e-6],right_rotation=quaternion) for copy in range(copies)]
    # Normals are only used by the ordinary entity pass. The outline decoder
    # remains independent of them. ModelPart normals after the statue root:
    source_normals=np.array([[0,1,0],[0,-1,0],[1,0,0],[0,0,-1],[-1,0,0],[0,0,1]])
    normal_matrix=np.linalg.inv(linear).T
    normal_tags=source_normals@normal_matrix.T*np.array([-1,1,-1])
    normal_tags/=np.linalg.norm(normal_tags,axis=1)[:,None]
    packed_normals=np.trunc(normal_tags*127)/127
    assert min(np.linalg.norm(a-b) for i,a in enumerate(packed_normals) for j,b in enumerate(packed_normals) if i<j)>.05
    return dict(shader=code,positions=tagged,uv=np.tile(uv,(copies,1)),
                identities=np.tile(identities,copies)+np.repeat(np.arange(copies)*72,216),
                minimum_separation=float(gap),projection=PROJECTION.tolist(),transforms=transforms,
                normal_tags=normal_tags,normals=np.tile(np.repeat(packed_normals,4,axis=0),(copies*9,1)))


def fragment_uv(descriptors, texture_size=(512,512), fractional=False, compact=False):
    """Recover face UVs from the canonical cube coordinate using derivatives.

    An outline vertex has no face normal; identical source corners can belong
    to several faces. The rasterized triangle's coordinate derivatives identify
    its face without depending on draw order or the outline color attribute.
    """
    faces={'west':[(0,1,0),(0,0,0),(0,0,1),(0,1,1)],
           'east':[(1,1,1),(1,0,1),(1,0,0),(1,1,0)],
           'down':[(0,0,1),(0,0,0),(1,0,0),(1,0,1)],
           'up':[(0,1,0),(0,1,1),(1,1,1),(1,1,0)],
           'north':[(1,1,0),(1,0,0),(0,0,0),(0,1,0)],
           'south':[(0,1,1),(0,0,1),(1,0,1),(1,1,1)]}
    table=[]
    for start in range(0,len(descriptors),24):
        group=descriptors[start:start+24]
        for face in faces:
            entries=sorted((d for d in group if d['face']==face),key=lambda d:d['vertex'])
            assert len(entries)==4
            table.extend(entries)
    if fractional:
        quads=[];lookup={};indices=[]
        for at in range(0,len(table),4):
            quad=tuple(tuple(d['visualPixelUV']) for d in table[at:at+4])
            if quad not in lookup:lookup[quad]=len(quads);quads.append(quad)
            indices.append(lookup[quad])
        code='const vec2 outlineFloatUV[]=vec2[]('+','.join(
            'vec2('+','.join(f'{float(v):.10f}' for v in uv)+')' for quad in quads for uv in quad)+');\n'
        code+='const int outlineUVQuadIndices[]=int[]('+','.join(map(str,indices))+');\n'
        if compact:
            # Preserve the original decimal literals exactly. Repeated scalar
            # coordinates need only a palette index, not another float literal.
            from static_texture_shader import pack_words, word_array
            literals=[f'{float(v):.10f}' for quad in quads for uv in quad for v in uv]
            palette=list(dict.fromkeys(literals));lookup={v:i for i,v in enumerate(palette)}
            bits=next(b for b in (1,2,4,8,16,32) if len(palette)<=1<<b)
            per_word=32//bits
            code='const float outlineUVScalars[]=float[]('+','.join(palette)+');\n'
            code+=word_array('outlineUVScalarIds',pack_words([lookup[v] for v in literals],bits))
            code+=f'''float outlineUVScalar(int i){{
    int index=int((outlineUVScalarIdsAt(i/{per_word})>>uint((i%{per_word})*{bits}))&{(1<<bits)-1}u);
    return outlineUVScalars[index];
}}
vec2 outlineUVAt(int i){{return vec2(outlineUVScalar(i*2),outlineUVScalar(i*2+1));}}
'''
            code+='const int outlineUVQuadIndices[]=int[]('+','.join(map(str,indices))+');\n'
    else:
        code='const uvec4 outlineUV[]=uvec4[]('+','.join('uvec4('+','.join(
            str(int(d['visualPixelUV'][0])|(int(d['visualPixelUV'][1])<<9))+'u' for d in table[i:i+4])+')'
            for i in range(0,len(table),4))+');\n'
    corners=[c for face in faces.values() for c in face]
    code+='const vec3 outlineCorners[]=vec3[]('+','.join('vec3('+','.join(map(str,c))+')' for c in corners)+');\n'
    code+='''
vec2 outlineTextureUV(int cube,vec3 corner){
    vec3 plane=abs(cross(dFdx(corner),dFdy(corner)));
    int axis=plane.x>plane.y?(plane.x>plane.z?0:2):(plane.y>plane.z?1:2);
    int face=axis*2+(corner[axis]>.5?1:0);
    vec3 start=outlineCorners[face*4];
    vec2 blend=vec2(dot(corner-start,outlineCorners[face*4+1]-start),
                    dot(corner-start,outlineCorners[face*4+3]-start));
    uvec4 packedUV=outlineUV[cube*6+face];
    vec2 a=vec2(packedUV.x&511u,(packedUV.x>>9u)&511u);
    vec2 b=vec2(packedUV.y&511u,(packedUV.y>>9u)&511u);
    vec2 c=vec2(packedUV.z&511u,(packedUV.z>>9u)&511u);
    vec2 d=vec2(packedUV.w&511u,(packedUV.w>>9u)&511u);
    // A face whose texture region has no width or no height (the edge of a flat plane) has
    // nothing to show; the caller discards it instead of outlining a stray row of texels.
    if(a.x==c.x || a.y==c.y)return vec2(-1.0);
    // Stay inside the face's own texels: on its last edge the interpolated coordinate can land
    // exactly on the boundary, which belongs to the neighbouring texel row.
    vec2 low=min(min(a,b),min(c,d)),high=max(max(a,b),max(c,d));
    return clamp(mix(mix(a,b,blend.x),mix(d,c,blend.x),blend.y),low+0.001,high-0.001)/512.0;
}
'''
    if fractional:
        start=code.index('    uvec4 packedUV=')
        end=code.index('    // A face whose texture region',start)
        code=code[:start]+"""    int startUV=outlineUVQuadIndices[cube*6+face]*4;
    vec2 a=outlineFloatUV[startUV],b=outlineFloatUV[startUV+1];
    vec2 c=outlineFloatUV[startUV+2],d=outlineFloatUV[startUV+3];
"""+code[end:]
        if compact:
            import re
            code=re.sub(r'outlineFloatUV\[([^\]]+)\]',r'outlineUVAt(\1)',code)
    code=code.replace('/512.0;',f'/vec2({float(texture_size[0])},{float(texture_size[1])});')
    return code,faces
