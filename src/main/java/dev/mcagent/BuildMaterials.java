package dev.mcagent;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.fluids.FluidType;

import java.util.List;
import java.util.Map;

final class BuildMaterials {
    private static final List<Direction> POOL_SIDES = List.of(
            Direction.DOWN, Direction.NORTH, Direction.SOUTH, Direction.WEST, Direction.EAST);

    private BuildMaterials() {}

    static String blockId(String name) {
        return switch (name) {
            case "water_bucket", "minecraft:water_bucket" -> "minecraft:water";
            case "lava_bucket", "minecraft:lava_bucket" -> "minecraft:lava";
            default -> name;
        };
    }

    // The catalog, server validation and the builder must agree on the held item.
    static Item placementItem(BlockState state) {
        if (!(state.getBlock() instanceof LiquidBlock)) return state.getBlock().asItem();
        var fluid = state.getFluidState();
        if (!fluid.isSource() || fluid.createLegacyBlock().getBlock() != state.getBlock()) return Items.AIR;
        return fluid.getType().getBucket();
    }

    static void checkLiquidPlacement(ServerLevel level, BlockPos pos, BlockState state) {
        if (!(state.getBlock() instanceof LiquidBlock)) return;
        // Check before digging as well as at placement time. Removing the floor
        // beneath a player would drop them into the cell the worker needs to fill.
        var occupied = new AABB(pos).expandTowards(0, 1, 0);
        for (var player : level.players()) {
            if (player.getBoundingBox().intersects(occupied)) {
                throw new IllegalArgumentException("注液位置与玩家重叠或在玩家脚下。请将开挖范围和液体一起移到玩家身旁的空地，保留注液步骤。");
            }
        }
        var fluid = state.getFluidState().getType();
        var bucket = new FluidStack(fluid, FluidType.BUCKET_VOLUME);
        if (fluid.getFluidType().isVaporizedOnPlacement(level, pos, bucket)) {
            throw new IllegalArgumentException(Site.state(state) + " 在该位置会蒸发，无法放置液体源。");
        }
    }

    static void checkPoolCell(ServerLevel level, BlockPos origin, BlockPos pos, BlockState source,
                              Map<BlockPos, BuildPlan.Material> planned, boolean live) {
        if (!(source.getBlock() instanceof LiquidBlock)) return;
        for (var direction : POOL_SIDES) {
            var adjacent = pos.relative(direction);
            var next = planned.get(adjacent);
            // Adjacent sources form the interior. Walls must be in place by the time filling starts.
            if (next != null && next.state().getBlock() == source.getBlock()) continue;
            Site.check(level, adjacent);
            var side = !live && next != null ? next.state() : level.getBlockState(adjacent);
            if (side.getBlock() == source.getBlock()) continue;
            if (side.isAir() || side.is(BlockTags.WASHED_AWAY_BY_FLUIDS) || side.getBlock() instanceof LiquidBlock) {
                throw new IllegalArgumentException("池底或池壁在相对位置 " + Site.xyz(adjacent.subtract(origin))
                        + " 有缺口。" + poolHint(pos.subtract(origin)));
            }
        }
    }

    static String poolHint(BlockPos source) {
        return "请同一名工匠先完成池底和四壁，留空池内，最后注液。若为单格池，底部放在 "
                + Site.xyz(source.below()) + "，同一层四壁使用 from=" + Site.xyz(source.offset(-1, 0, -1))
                + "、to=" + Site.xyz(source.offset(1, 0, 1)) + "、shape=walls，中心 "
                + Site.xyz(source) + " 直接放液体源。";
    }
}
