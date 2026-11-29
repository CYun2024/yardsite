package dev.yard.site.platform.forge;

import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.VertexConsumer;

/**
 * 1.20.1 专用的高频顶点提交：直接按字节偏移写 {@code BufferBuilder}。
 *
 * <p>为什么值得单独做：沙盘一帧几万到十几万个「位置 + ARGB」顶点，走
 * {@code vertex(x,y,z).color(argb).endVertex()} 这条链时，每个顶点是
 * <ol>
 *   <li>{@code vertex()}：查一次 {@code currentElement()}（接口调用）→ 校验 usage/type/count →
 *       3 次 {@code putFloat}（每次带 {@code vertices*vertexSize} 加法和边界检查）→ {@code nextElement()}；</li>
 *   <li>{@code color()}：再查一次 {@code currentElement()} → 4 次 {@code putByte} → {@code nextElement()}；</li>
 *   <li>{@code endVertex()}：递增顶点计数、复位元素下标。</li>
 * </ol>
 * 也就是每顶点 2 次元素遍历 + 7 次写入 + 若干校验。实测 1.20.1 上约 <b>60 ns/顶点</b>：
 * 44 万顶点 = 28 ms，正好是拖动掉帧的主因（diag 里「几何缓存回放，每帧上传绘制 28 ms」）。
 *
 * <p>这里换成 {@code putFloat(offset, v)} / {@code putByte(offset, v)} 直接按字节偏移写
 * （{@code POSITION_COLOR} 的布局固定：0/4/8 = 位置 xyz，12..15 = 颜色 RGBA），
 * 再调一次 {@code endVertex()} 收尾。省掉两次元素遍历和全部 usage/type 校验。
 *
 * <p><b>前提</b>：调用方的批次必须是 {@code DefaultVertexFormat.POSITION_COLOR}。
 * 沙盘的几何全部走 {@code RenderType.gui()} 或 {@code SiteRenderTypes.shadow()}，两者都是这个格式；
 * 换成别的格式就会写错位置，所以这里只认 {@code BufferBuilder}（其它装饰器仍走通用路径）。
 *
 * <p>由 {@code build.gradle} 把共享代码里的 {@code FastVertex.put(} 整体替换到本类。
 */
public final class FastVertexForge {

    /**
     * 万一这套直写在某个环境里出问题，{@code -Dyardsite.fastvertex=false} 可以退回
     * 通用路径（{@code vertex().color().endVertex()}），不用换 jar。
     */
    private static final boolean FAST =
            !"false".equalsIgnoreCase(System.getProperty("yardsite.fastvertex", "true"));

    private FastVertexForge() {}

    /** 提交一个「位置 + ARGB」顶点（POSITION_COLOR 格式）。 */
    public static void put(VertexConsumer c, float x, float y, float z, int argb) {
        VertexConsumer raw = c instanceof EndVertexConsumer wrapped ? wrapped.raw() : c;
        if (FAST && raw instanceof BufferBuilder bb) {
            // POSITION_COLOR 的字节布局：0/4/8 位置，12..15 颜色（UBYTE，normalized）
            bb.putFloat(0, x);
            bb.putFloat(4, y);
            bb.putFloat(8, z);
            bb.putByte(12, (byte) (argb >> 16));
            bb.putByte(13, (byte) (argb >> 8));
            bb.putByte(14, (byte) argb);
            bb.putByte(15, (byte) (argb >>> 24));
            // 顶点写指针（base）是 nextElement() 推的，endVertex() 只负责顶点计数 + 空间检查。
            // 少推这一步的话所有顶点都写在同一处（画面变成几根巨大的三角形/线条），
            // 最后 buffer 状态对不上直接崩。两次 nextElement：0→12（位置→颜色）、12→16（下一个顶点）。
            bb.nextElement();
            bb.nextElement();
            bb.endVertex();
            return;
        }
        // 不是 BufferBuilder（比如某天被别的装饰器包了）：退回普通写法，别崩
        raw.vertex(x, y, z);
        raw.color(argb);
        raw.endVertex();
    }
}
