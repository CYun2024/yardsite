package dev.yard.site.view;

import net.minecraft.resources.ResourceLocation;

/**
 * 一个群系：id 用来查中文名，rgb 是沙盘上的颜色（0xRRGGBB）。
 *
 * <p>气候和地物画像只用于沙盘的观感（雪线、侧壁色带、微缩树/花），不参与群系判定。
 */
record BiomeInfo(ResourceLocation id, int rgb, float temperature, boolean snowy, boolean deepWater,
                 FeatureProfile features) {
}
