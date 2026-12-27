#version 150

uniform sampler2D Sampler0;
uniform vec4 Tint;
// local scan height, interpolation width, printing flag, transient flash
uniform vec4 Beam;

in vec3 local;
in vec2 uv;
in float shade;
out vec4 fragColor;

void main() {
    vec4 texel = texture(Sampler0, uv);
    if (texel.a < 0.1) discard;
    vec3 edge = abs(fract(local + 0.5) - 0.5);
    vec3 width = max(fwidth(local), vec3(0.003));
    vec3 px = 1.0 - smoothstep(vec3(0.0), width * 1.3, edge);
    float grid = max(max(min(px.x, px.y), min(px.y, px.z)), min(px.x, px.z));
    float dy = local.y - Beam.x;
    float line = (1.0 - smoothstep(0.0, Beam.y, abs(dy))) * Beam.z;
    float filled = 1.0 - smoothstep(-0.05, 0.05, dy);
    float luma = dot(texel.rgb, vec3(0.299, 0.587, 0.114));
    vec3 body = mix(Tint.rgb * (0.55 + luma), texel.rgb, 0.15) * shade;
    vec3 color = body + Tint.rgb * (0.19 * grid + 0.32 * filled) + vec3(line + Beam.w) * 0.65;
    float opacity = 0.39 + 0.19 * filled + 0.15 * grid + 0.29 * line + 0.2 * Beam.w;
    fragColor = vec4(color, min(0.87, opacity) * Tint.a);
}
