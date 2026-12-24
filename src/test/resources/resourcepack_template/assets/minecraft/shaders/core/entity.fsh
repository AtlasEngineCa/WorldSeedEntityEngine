#version 330
#extension GL_ARB_separate_shader_objects : require

#ifdef GLINT
#include <minecraft:globals.glsl>
#endif
#include <minecraft:fog.glsl>
#include <minecraft:dynamictransforms.glsl>
#include <minecraft:oit.glsl>

uniform sampler2D Sampler0;

#ifdef DISSOLVE
uniform sampler2D DissolveMaskSampler;
#endif

#ifdef GLINT
uniform sampler2D GlintSampler;
#endif

layout(location = 0) in float sphericalVertexDistance;
layout(location = 1) in float cylindricalVertexDistance;
#ifdef PER_FACE_LIGHTING
layout(location = 2) in vec4 vertexPerFaceColorBack;
layout(location = 3) in vec4 vertexPerFaceColorFront;
#else
layout(location = 2) in vec4 vertexColor;
#endif

#ifndef EMISSIVE
layout(location = 4) in vec4 lightMapColor;
#endif

#ifndef NO_OVERLAY
layout(location = 5) in vec4 overlayColor;
#endif

layout(location = 6) in vec2 texCoord0;
#ifdef GLINT
layout(location = 7) in vec2 texCoordGlint;
#endif

// WSEE player emotes
layout(location = 8) flat in int playerPart;
layout(location = 9) flat in int playerSlim;

#ifndef OIT_ALPHA_ONLY
layout(location = 0) out vec4 fragColor;
#endif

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

vec4 calculateFinalColor(vec4 color) {
    #ifndef NO_OVERLAY
    color.rgb = mix(overlayColor.rgb, color.rgb, overlayColor.a);
    #endif

    #ifndef EMISSIVE
    color *= lightMapColor;
    #endif

    #ifdef GLINT
    vec4 glintColor = GlintAlpha * texture(GlintSampler, texCoordGlint);
    // Matches BlendFuntion.GLINT
    color.rgb += glintColor.rgb * glintColor.rgb;
    #endif

    color = apply_fog(color, sphericalVertexDistance, cylindricalVertexDistance, FogEnvironmentalStart, FogEnvironmentalEnd, FogRenderDistanceStart, FogRenderDistanceEnd, FogColor);

    #ifdef OIT_ACCUMULATE
    color = sampleColorForAccumulation(color);
    #endif

    return color;
}

void main() {
    vec2 sampleUv = playerPart > 0 ? remapPlayerUv(texCoord0) : texCoord0;
    vec4 color = texture(Sampler0, sampleUv);

    #ifdef OIT_ADDITIVE
    color.a = min(0.99, color.a);
    #endif

    #ifdef ALPHA_CUTOUT
    if (color.a < ALPHA_CUTOUT) {
        discard;
    }
    #endif

    #ifdef PER_FACE_LIGHTING
    vec4 faceVertexColor = gl_FrontFacing ? vertexPerFaceColorFront : vertexPerFaceColorBack;
    #else
    vec4 faceVertexColor = vertexColor;
    #endif

    #ifdef DISSOLVE
    if (faceVertexColor.a < texture(DissolveMaskSampler, texCoord0).a) {
        discard;
    }
    // The dissolve effect entirely replaces translucency
    faceVertexColor.a = 1.0;
    #endif

    color *= faceVertexColor * ColorModulator;

    #ifdef GLINT
    color.a = max(color.a, GlintAlpha);
    #endif

    #ifdef OIT_ALPHA_ONLY
    executeAlphaOnlyPhase(gl_FragCoord.z, color.a);
    #else
    fragColor = calculateFinalColor(color);
    #endif
}
