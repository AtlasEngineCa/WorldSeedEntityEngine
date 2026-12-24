"""The shader function that turns a map pixel back into the 7-bit digit the server stored.

A map can show 244 colors. The palette (protocol/map_palette.json) is 128 of them, chosen and
ordered so that a digit is plain arithmetic on its color: ``(r*A + g*B + b*C + D >> S) & 127``.
In a shader that is one dot product. The shaders read digits hundreds of times per vertex, and a
table lookup in their place kept old Intel drivers compiling for more than ten minutes.
"""
WEIGHTS = (3985, 305, 362)
OFFSET = 1723
SHIFT = 12


def digit_of(rgb):
    return (sum(c * w for c, w in zip(rgb, WEIGHTS)) + OFFSET >> SHIFT) & 127


def shader_palette_decoder(rgba):
    if [digit_of(color[:3]) for color in rgba] != list(range(128)):
        raise ValueError('The palette is not in digit order')
    # texelFetch gives c/255, and 1 for the alpha of every map color; a pixel without a color is
    # all zeros and reads as 0. The half in the offset keeps float rounding away from the steps.
    red, green, blue = (w * 255 / (1 << SHIFT) for w in WEIGHTS)
    return f'''uniform sampler2D mapTexture;
int digit(int index) {{
    return int(dot(texelFetch(mapTexture,ivec2(index%128,index/128),0),vec4({red!r},{green!r},{blue!r},{(OFFSET + .5) / (1 << SHIFT)!r})))&127;
}}
'''
