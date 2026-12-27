#version 150

uniform mat4 ModelViewMat;
uniform mat4 ProjMat;

in vec3 Position;
in vec2 UV0;
in vec4 Color;
out vec3 local;
out vec2 uv;
out float shade;

void main() {
    local = Position;
    uv = UV0;
    shade = Color.r;
    gl_Position = ProjMat * ModelViewMat * vec4(Position, 1.0);
}
