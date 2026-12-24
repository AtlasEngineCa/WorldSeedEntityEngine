#version 330
#extension GL_ARB_separate_shader_objects : require

#if defined(PER_FACE_LIGHTING) || !defined(NO_CARDINAL_LIGHTING)
#include <minecraft:light.glsl>
#endif
#include <minecraft:fog.glsl>
#include <minecraft:dynamictransforms.glsl>
#include <minecraft:projection.glsl>
#include <minecraft:sample_lightmap.glsl>

layout(location = 0) in vec3 Position;
layout(location = 1) in vec4 Color;
layout(location = 2) in vec2 UV0;
layout(location = 3) in ivec2 UV1;
layout(location = 4) in ivec2 UV2;
layout(location = 5) in vec3 Normal;

// WSEE player emotes: the skin size probe and slim-arm detection read the entity texture.
uniform sampler2D Sampler0;

#if !defined(NO_OVERLAY) && !defined(OIT_ALPHA_ONLY)
uniform sampler2D Sampler1;
#endif

#if !defined(EMISSIVE) && !defined(OIT_ALPHA_ONLY)
uniform sampler2D Sampler2;
#endif

layout(location = 0) out float sphericalVertexDistance;
layout(location = 1) out float cylindricalVertexDistance;

#ifdef PER_FACE_LIGHTING
layout(location = 2) out vec4 vertexPerFaceColorBack;
layout(location = 3) out vec4 vertexPerFaceColorFront;
#else
layout(location = 2) out vec4 vertexColor;
#endif

#ifndef EMISSIVE
layout(location = 4) out vec4 lightMapColor;
#endif

#ifndef NO_OVERLAY
layout(location = 5) out vec4 overlayColor;
#endif

layout(location = 6) out vec2 texCoord0;
#ifdef GLINT
layout(location = 7) out vec2 texCoordGlint;
#endif
// WSEE player emotes: which player part this vertex belongs to (0 = ordinary entity).
layout(location = 8) flat out int playerPart;
layout(location = 9) flat out int playerSlim;

// Player-head displays are moved down by SPACING * part so the shader can tell the parts apart.
#define SPACING 1024.0
#define MAXRANGE (0.5 * SPACING)

void main() {
    vec3 position = Position;
    playerPart = 0;
    playerSlim = 0;

    ivec2 dim = textureSize(Sampler0, 0);
    if (ProjMat[2][3] != 0.0 && dim == ivec2(64)) {
        int partId = -int((Position.y - MAXRANGE) / SPACING);
        playerPart = partId;
        if (partId > 0 && partId <= 5) {
            position.y += SPACING * partId;

            vec4 slimProbe1 = texture(Sampler0, vec2(54.0/64.0, 20.0/64.0));
            vec4 slimProbe2 = texture(Sampler0, vec2(55.0/64.0, 20.0/64.0));
            bool slim = slimProbe1.a == 0.0
                || (all(equal(slimProbe1.rgb, vec3(0))) && all(equal(slimProbe2.rgb, vec3(0)))
                    && slimProbe1.a == 1.0 && slimProbe2.a == 1.0);
            playerSlim = slim ? 1 : 0;
        }
    }

    gl_Position = ProjMat * ModelViewMat * vec4(position, 1.0);

    sphericalVertexDistance = fog_spherical_distance(position);
    cylindricalVertexDistance = fog_cylindrical_distance(position);

#ifdef PER_FACE_LIGHTING
    vec2 light = minecraft_compute_light(Light0_Direction, Light1_Direction, Normal);
    vertexPerFaceColorBack = minecraft_mix_light_separate(-light, Color);
    vertexPerFaceColorFront = minecraft_mix_light_separate(light, Color);
#elif defined(NO_CARDINAL_LIGHTING)
    vertexColor = Color;
#else
    vertexColor = minecraft_mix_light(Light0_Direction, Light1_Direction, Normal, Color);
#endif

#if !defined(EMISSIVE) && !defined(OIT_ALPHA_ONLY)
    lightMapColor = sample_lightmap(Sampler2, UV2);
#endif

#if !defined(NO_OVERLAY) && !defined(OIT_ALPHA_ONLY)
    overlayColor = texelFetch(Sampler1, UV1, 0);
#endif

    texCoord0 = UV0;

#ifdef APPLY_TEXTURE_MATRIX
    texCoord0 = (TextureMat * vec4(UV0, 0.0, 1.0)).xy;
#endif

#ifdef GLINT
    texCoordGlint = (TextureMat * vec4(UV0, 0.0, 1.0)).xy;
#endif
}
