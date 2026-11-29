package dev.yard.site.view;

import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.feature.configurations.RandomPatchConfiguration;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;

/**
 * 一个群系里「能看见的地物」的粗略数量：树/花/草。
 *
 * <p>建世界前没有真实区块，地物位置算不出来；这里只读群系的已放置地物清单，
 * 给沙盘当观感提示（群系地标模型）。分类按原版 Feature 类型和 id 路径猜，
 * 模组地物认不出时不会硬塞。
 */
record FeatureProfile(int trees, int flowers, int grass) {

    static final FeatureProfile EMPTY = new FeatureProfile(0, 0, 0);

    private static final int MAX_TREES = 4;
    private static final int MAX_FLOWERS = 6;
    private static final int MAX_GRASS = 6;

    static FeatureProfile of(Holder<Biome> holder) {
        if (holder == null) return EMPTY;
        BiomeGenerationSettings settings = holder.value().getGenerationSettings();
        Counts counts = new Counts();
        for (HolderSet<PlacedFeature> step : settings.features()) {
            for (Holder<PlacedFeature> placedHolder : step) {
                PlacedFeature placed = placedHolder.value();
                String hint = placedHolder.unwrapKey()
                        .map(key -> key.location().getPath()).orElse("");
                for (ConfiguredFeature<?, ?> configured : placed.getFeatures().toList()) {
                    classify(configured, hint, 0, counts);
                }
            }
        }
        if (counts.trees == 0 && counts.flowers == 0 && counts.grass == 0) return EMPTY;
        return new FeatureProfile(Math.min(MAX_TREES, counts.trees),
                Math.min(MAX_FLOWERS, counts.flowers), Math.min(MAX_GRASS, counts.grass));
    }

    private static void classify(ConfiguredFeature<?, ?> configured, String hint,
                                 int depth, Counts counts) {
        if (depth > 3) return;
        Feature<?> type = configured.feature();
        ResourceLocation typeId = BuiltInRegistries.FEATURE.getKey(type);
        String typePath = typeId == null ? "" : typeId.getPath();

        if (type == Feature.TREE || typePath.contains("tree")) {
            counts.trees++;
            return;
        }
        if (type == Feature.FLOWER || type == Feature.NO_BONEMEAL_FLOWER
                || typePath.contains("flower")) {
            counts.flowers++;
            return;
        }
        if (type == Feature.RANDOM_PATCH
                || typePath.equals("random_patch") || typePath.equals("patch")) {
            boolean inner = false;
            if (configured.config() instanceof RandomPatchConfiguration patch) {
                for (ConfiguredFeature<?, ?> child : patch.feature().value().getFeatures().toList()) {
                    int before = counts.trees + counts.flowers + counts.grass;
                    classify(child, hint, depth + 1, counts);
                    inner |= counts.trees + counts.flowers + counts.grass > before;
                }
            }
            if (!inner) {
                // 认不出内层时只按名字兜底；仙人掌/蘑菇这类 patch 不要当成草地
                if (hint.contains("flower")) {
                    counts.flowers++;
                } else if (hint.contains("grass") || hint.contains("fern") || hint.contains("bush")) {
                    counts.grass++;
                }
            }
            return;
        }
        if (typePath.contains("grass") || typePath.contains("fern") || typePath.contains("bush")) {
            counts.grass++;
        }
    }

    private static final class Counts {
        int trees;
        int flowers;
        int grass;
    }
}
