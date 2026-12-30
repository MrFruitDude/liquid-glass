// Copyright (c) 2026 Starbright Lab.
// Copyright (c) 2026 MrFruitDude and the contributors of this library.
// MIT licence, see LICENSE in the root of this source tree.

// The shape of the glass: SHAPES rectangles with continuous corners, melted together where they come close.
// Written in what GLSL ES 3.00 and AGSL have in common. SHAPES is to be replaced by a number.
// Positions are px with y downwards, in the same space as the point that is shaded.

uniform vec4 uShape[SHAPES];    // each: centre x, y, half width, half height; a half width below 0 is no shape
uniform vec4 uCorner[SHAPES];   // each: corner radii in px: top left, top right, bottom right, bottom left
uniform vec2 uKind[SHAPES];     // each: how gradually corners bend in, 0 a circle to 1; how much there is of it, 0 to 1
uniform float uMelt;            // two shapes blend where their depths differ by less than this, px

// Depth of p, relative to the middle of the shape, inside its outline (negative outside), and which way the edge faces.
// A corner is a superellipse that starts up to 1.18 radii from the corner. A full circle stays a circle.
float outline(vec2 p, vec2 hs, vec4 radii, float smoothing, out vec2 n) {
    float r = p.x < 0.0 ? (p.y < 0.0 ? radii.x : radii.w) : (p.y < 0.0 ? radii.y : radii.z);
    r = clamp(r, 0.01, max(min(hs.x, hs.y), 0.01));
    float k = clamp(min(hs.x, hs.y) / r, 1.0, 1.0 + 0.18 * smoothing), R = r * k;
    float e = 2.0 + 2.5 * (k - 1.0);
    vec2 q = abs(p) - (hs - R), sg = vec2(p.x < 0.0 ? -1.0 : 1.0, p.y < 0.0 ? -1.0 : 1.0);
    float m = max(q.x, q.y);
    if (min(q.x, q.y) <= 0.0) {
        n = (q.x > q.y ? vec2(1.0, 0.0) : vec2(0.0, 1.0)) * sg;
        return R - m;
    }
    vec2 u = max(q / m, vec2(1e-4));                 // scaled, so that pow stays in range
    float f = pow(pow(u.x, e) + pow(u.y, e), 1.0 / e);
    vec2 g = pow(u / f, vec2(e - 1.0));
    float l = length(g);
    n = g / l * sg;
    return (R - f * m) / l;
}

// Depth of w inside all shapes together, the way the edge faces, and how much there is of the glass here.
float field(vec2 w, out vec2 n, out float there) {
    vec2 g = vec2(0.0);
    float d = -1e5;
    float on = 0.0;
    for (int i = 0; i < SHAPES; i++) {
        if (uShape[i].z >= 0.0) {
            vec2 h = vec2(0.0);
            float e = outline(w - uShape[i].xy, uShape[i].zw, uCorner[i], uKind[i].x, h);
            float k = max(uMelt, 1e-3), t = max(k - abs(d - e), 0.0), part = t / (2.0 * k);
            float share = d > e ? part : 1.0 - part;
            g = mix(g, h, share);
            on = mix(on, uKind[i].y, share);
            d = max(d, e) + t * t / (4.0 * k);
        }
    }
    float l = length(g);
    n = l > 1e-4 ? g / l : vec2(0.0, -1.0);
    there = on;
    return d / max(l, 0.5);                          // where two shapes meet the depth grows more slowly than a px per px
}
