#version 150

in vec4 vertexColor;

uniform vec4 ColorModulator;

out vec4 fragColor;

void main() {
    vec4 color = vertexColor * ColorModulator;
    // 和 CPU 那版「alpha <= 0.002 不发射」等价：全透明的格子不必写片元
    if (color.a < 0.004) discard;
    fragColor = color;
}