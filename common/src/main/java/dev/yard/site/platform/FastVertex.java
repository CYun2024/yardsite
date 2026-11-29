package dev.yard.site.platform;

import com.mojang.blaze3d.vertex.VertexConsumer;

/**
 * 高频顶点提交（落成动画的沙盘：一帧十几万到二十几万个「位置 + 颜色」顶点）。
 *
 * <p>共享版就是 1.21 的写法：{@code addVertex(...).setColor(argb)}。
 * 1.20.1 那条链多一层 {@link Vertices} 的 {@code EndVertexConsumer} 包装（为了自动补
 * {@code endVertex()}），每个顶点因此多两次接口转发；顶点量大时这不是小钱。
 *
 * <p>所以 Forge 端把这里<b>整段替换</b>成直接操作 {@code BufferBuilder}（见
 * {@code forge-1.20.1/build.gradle} 的 {@code FastVertex.put(} 替换规则，以及
 * {@code platform/forge/FastVertexForge}）：同一批顶点少走一层包装。
 *
 * <p><b>用法约束</b>：只给热路径用（沙盘柱子/侧壁/落成面）。别把它当成通用写法——
 * 它假定顶点就是「位置 + 颜色」、颜色写在最后。
 */
public final class FastVertex {

    private FastVertex() {}

    /** 提交一个「位置 + ARGB」顶点。 */
    public static void put(VertexConsumer c, float x, float y, float z, int argb) {
        c.addVertex(x, y, z).setColor(argb);
    }
}
