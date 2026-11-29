#version 150

in vec3 Position;
in vec4 Color;

// 这些向量一律声明成 vec4：Uniform.set(f,f,f,f) 是按位置 put 四个 float 的，
// 声明成 vec3/vec2 会让内部 FloatBuffer 溢出（实机 BufferOverflowException）。
uniform vec4 Eye;
uniform vec4 Look;
uniform vec4 Right;
uniform vec4 Up;
uniform float Kx;
uniform float Ky;
uniform vec4 Viewport;
uniform float OrthoWeight;
uniform vec4 OrthoRowX;
uniform vec4 OrthoRowY;
uniform vec4 OrthoOrigin;
uniform float OrthoPxPerBlock;
uniform float OrthoWidthScale;
uniform vec4 OrthoShift;
uniform vec4 StartFocus;
uniform float BaseY;
uniform float HeightScale;
uniform float FarDepth;

out vec4 vertexColor;

/*
 * yardsite 落成「世界坐标直绘」：顶点只烘一次（世界坐标），投影在 GPU 上算。
 *
 * 公式与 CPU 那版 packProject 逐项对应，改任何一项都要两边一起改：
 *   d    = dot(p - eye, look)
 *   persp= (sx/d*kx + w/2, h/2 - sy/d*ky)          —— 透视那一支
 *   ortho= origin + pxPerBlock * (rowX·w, rowY·w)   —— 正交那一支（仿射）
 *   scr  = mix(ortho, persp, 1 - orthoWeight)
 *
 * 正交和透视的混合没法写成单个矩阵（正交是仿射、透视含 1/d，相乘是二次的），
 * 但这里算两次再 mix 完全等价 —— 这正是 CPU 版在做的事。
 *
 * y 的压缩（heightScaleNow）放在最前面、按 baseY 缩放：柱顶、墙下沿、地物的
 * 竖向单位都用同一个基准，所以一次缩放就对，和 CPU 版的 top/low/partZ 一致。
 *
 * 深度用视线方向的距离 d（不是屏幕 z=0）：这样画家序可以交给深度测试，
 * 不用每帧在 CPU 上排序。LEQUAL + 写深度，绘制顺序无关。
 */
void main() {
    vec3 p = Position;
    p.y = BaseY + (p.y - BaseY) * HeightScale;

    vec3 rel = p - Eye.xyz;
    float d = dot(rel, Look.xyz);
    float sx = dot(rel, Right.xyz);
    float sy = dot(rel, Up.xyz);
    vec2 persp = vec2(sx / d * Kx + Viewport.x * 0.5,
                      Viewport.y * 0.5 - sy / d * Ky);

    float wx = (p.x + OrthoShift.x - StartFocus.x) * OrthoWidthScale;
    float wz = (p.z + OrthoShift.y - StartFocus.y) * OrthoWidthScale;
    float wy = p.y - BaseY;
    vec2 ortho = vec2(OrthoOrigin.x + OrthoPxPerBlock * dot(OrthoRowX.xyz, vec3(wx, wz, wy)),
                      OrthoOrigin.y + OrthoPxPerBlock * dot(OrthoRowY.xyz, vec3(wx, wz, wy)));

    vec2 scr = mix(persp, ortho, OrthoWeight);

    vertexColor = Color;

    // 相机背后 / 溢出：丢到裁剪空间外（CPU 那版是 !(d > 0.05) + PACK_LIMIT 守卫）
    if (!(d > 0.05) || !(abs(scr.x) < 1.0e6) || !(abs(scr.y) < 1.0e6)) {
        gl_Position = vec4(2.0, 2.0, 2.0, 1.0);
        return;
    }

    vec2 ndc = vec2(scr.x / Viewport.x * 2.0 - 1.0, 1.0 - scr.y / Viewport.y * 2.0);
    float depth = clamp(d / FarDepth, 0.0, 1.0) * 2.0 - 1.0;
    gl_Position = vec4(ndc, depth, 1.0);
}