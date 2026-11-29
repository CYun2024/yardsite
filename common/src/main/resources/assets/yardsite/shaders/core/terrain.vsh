#version 150

in vec3 Position;
in vec4 Color;
in vec2 UV0;

uniform mat4 ModelViewMat;
uniform mat4 ProjMat;
uniform float ClockSec;
uniform float FadeSec;
uniform float FadeFloor;
// GrowOn 用 float 而不是 int：1.20.1 的 shader json 里 int uniform 没有实机先例，
// 与 ClockSec 等标量走同一条 float 路径最稳（0 = 不生长，1 = 生长）。
uniform float GrowOn;
// HoldAlpha：<0 关闭；>=0 时把「占位柱」（born 是远未来）按这个 alpha 画。
// 拖动期间新拖进来的内容先原样显示（不加动画），手停下来后再整批重扫 —— 见 nextRevealSec。
uniform float HoldAlpha;

out vec4 vertexColor;

/*
 * yardsite 沙盘地形：顶点带「出生时刻」（UV0.x，秒），淡入/长高由 GPU 按 ClockSec 算：
 *   t     = clamp((ClockSec - born) / FadeSec, 0, 1)
 *   alpha = mix(FadeFloor, 1, t)            逐柱淡入（CPU 只烘满 alpha，不再每帧重烘）
 *   grow  = smooth(t)                       GrowOn=1 时整根柱子从地面长起来（z 缩放）
 * z 缩放在模型空间（矩阵之前）：深度行跟着一致，遮挡/裁剪在生长过程中也正确。
 */
void main() {
    float t = clamp((ClockSec - UV0.x) / max(FadeSec, 0.001), 0.0, 1.0);
    float alpha = mix(FadeFloor, 1.0, t);
    float grow = GrowOn > 0.5 ? (t * t * (3.0 - 2.0 * t)) : 1.0;
    if (UV0.x > 100000.0 && HoldAlpha >= 0.0) {
        // 占位：拖动期间先按最终形状、不透明画着（否则拖动时窗口边缘一片空）
        alpha = HoldAlpha;
        grow = 1.0;
    }
    vec3 pos = Position;
    // UV0.y = 0：地形 —— 整根柱子从地面长起来（z 缩放）。
    // UV0.y > 0：地物 —— z 存的是相对基座的偏移，UV0.y 是基座（最终高度）：
    // 基座跟着 grow 上升、形状不压扁（正在长的树不会被压成纸片）。
    if (UV0.y > 0.0) {
        pos.z = UV0.y * grow + pos.z;
    } else {
        pos.z *= grow;
    }
    gl_Position = ProjMat * ModelViewMat * vec4(pos, 1.0);
    vertexColor = vec4(Color.rgb, Color.a * alpha);
}
