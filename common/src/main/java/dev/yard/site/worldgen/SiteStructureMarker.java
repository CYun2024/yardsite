package dev.yard.site.worldgen;

import net.minecraft.resources.ResourceLocation;

/**
 * 沙盘上的一个结构候选位置。来自原版 {@code StructureSet} + {@code StructurePlacement}，
 * 只代表「这里可能生成」，最终还受地形条件影响。
 *
 * @param x/z          标记中心（区块中心 + 放置器偏移）
 * @param radiusBlocks 估算占地半径，只用于画圈，不是精确包围盒
 * @param kind         图钉颜色/分类
 * @param important    大沙盘只显示这些；区块精读显示全部
 */
public record SiteStructureMarker(
        int chunkX, int chunkZ, int x, int z,
        ResourceLocation structureId, ResourceLocation setId,
        int radiusBlocks, Kind kind, boolean important) {

    public enum Kind {
        VILLAGE, STRONGHOLD, UNDERGROUND, WATER, OTHER
    }
}
