"""Merge WSEE's player-emote skin shader into the generated GPU entity shaders.

EmotePlayer renders skins with player-head displays and an entity-shader override
(resourcepack_template/assets/minecraft/shaders/core/entity.*). The GPU pack replaces that
same shader, so the emote logic is re-applied here to non-GPU vertices.
"""

VERTEX_DECLARATIONS = '''
// WSEE player emotes: which player part this vertex belongs to (0 = ordinary entity).
flat out int playerPart;
flat out int playerSlim;
#define SPACING 1024.0
#define MAXRANGE (0.5 * SPACING)
'''

VERTEX_MAIN = '''
    playerPart = 0;
    playerSlim = 0;
    if (mapRuntime == 0 && ProjMat[2][3] != 0.0 && textureSize(Sampler0, 0) == ivec2(64)) {
        int partId = -int((Position.y - MAXRANGE) / SPACING);
        playerPart = partId;
        if (partId > 0 && partId <= 5) {
            mapPosition.y += SPACING * partId;
            vec4 slimProbe1 = texture(Sampler0, vec2(54.0/64.0, 20.0/64.0));
            vec4 slimProbe2 = texture(Sampler0, vec2(55.0/64.0, 20.0/64.0));
            bool slim = slimProbe1.a == 0.0
                || (all(equal(slimProbe1.rgb, vec3(0))) && all(equal(slimProbe2.rgb, vec3(0)))
                    && slimProbe1.a == 1.0 && slimProbe2.a == 1.0);
            playerSlim = slim ? 1 : 0;
        }
    }
'''

FRAGMENT_DECLARATIONS = '''
// WSEE player emotes
flat in int playerPart;
flat in int playerSlim;
const vec4[] playerSubUvs = vec4[](
    vec4(4,0,8,4), vec4(8,0,12,4), vec4(0,4,4,16), vec4(4,4,8,16), vec4(8,4,12,16), vec4(12,4,16,16),
    vec4(4,0,7,4), vec4(7,0,10,4), vec4(0,4,4,16), vec4(4,4,7,16), vec4(7,4,11,16), vec4(11,4,14,16),
    vec4(4,0,12,4), vec4(12,0,20,4), vec4(0,4,4,16), vec4(4,4,12,16), vec4(12,4,16,16), vec4(16,4,24,16)
);
const vec2[] playerOrigins = vec2[](
    vec2(40,16), vec2(40,32), vec2(32,48), vec2(48,48), vec2(16,16),
    vec2(16,32), vec2(0,16), vec2(0,32), vec2(16,48), vec2(0,48)
);

// Maps a player-head UV to the matching face of the arm/leg/body part in the 64x64 skin.
vec2 remapPlayerUv(vec2 sourceUv) {
    vec2 sourcePixel = sourceUv * 64.0;
    int outerLayer = sourcePixel.x >= 32.0 ? 1 : 0;
    sourcePixel.x -= float(outerLayer) * 32.0;
    int faceId;
    vec2 sourceMin;
    if (sourcePixel.y < 8.0) {
        faceId = sourcePixel.x < 16.0 ? 0 : 1;
        sourceMin = vec2(faceId == 0 ? 8.0 : 16.0, 0.0);
    } else {
        faceId = 2 + int(clamp(floor(sourcePixel.x / 8.0), 0.0, 3.0));
        sourceMin = vec2(float(faceId - 2) * 8.0, 8.0);
    }
    int shapeOffset = (playerSlim != 0 && playerPart <= 2) ? 6 : (playerPart == 3 ? 12 : 0);
    vec4 target = playerSubUvs[shapeOffset + faceId];
    vec2 targetOffset = mix(target.xy, target.zw, (sourcePixel - sourceMin) / 8.0);
    vec2 targetOrigin = playerOrigins[2 * (playerPart - 1) + outerLayer];
    return (targetOrigin + targetOffset) / 64.0;
}
'''


def _insert(source, anchor, text, before):
    if source.count(anchor) != 1:
        raise ValueError('Cannot merge player emote shader: unexpected entity shader layout')
    return source.replace(anchor, text + anchor if before else anchor + text)


def uses_player_emotes(resourcepack):
    """True when a compiled CPU resource pack ships the player-emote entity shader."""
    shader = resourcepack / 'assets/minecraft/shaders/core/entity.vsh'
    return shader.is_file() and 'playerPart' in shader.read_text()


def merge_vertex(source):
    # The skin probe samples Sampler0 in every entity pipeline, so declare it unconditionally
    # instead of only inside the GPU decoder's pipeline guard.
    sampler = 'uniform sampler2D Sampler0;\n'
    source = _insert(source, sampler, '', before=True).replace(sampler, '')
    position = 'layout(location = 0) in vec3 Position;'
    source = _insert(source, position if position in source else 'in vec3 Position;', sampler, before=True)
    source = _insert(source, 'void main() {', VERTEX_DECLARATIONS, before=True)
    return _insert(source, '    gl_Position = ProjMat * ModelViewMat * vec4(mapPosition, 1.0);',
                   VERTEX_MAIN, before=True)


def merge_fragment(source):
    source = _insert(source, 'void main() {', FRAGMENT_DECLARATIONS, before=True)
    anchor = ':texture(Sampler0, texCoord0);'
    if source.count(anchor) != 1:
        raise ValueError('Cannot merge player emote shader: unexpected entity shader layout')
    return source.replace(anchor, ':texture(Sampler0, playerPart > 0 ? remapPlayerUv(texCoord0) : texCoord0);')
