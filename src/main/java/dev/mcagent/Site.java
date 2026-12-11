package dev.mcagent;

import com.google.gson.Gson;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

record Site(BlockPos min, BlockPos max) {
    boolean contains(BlockPos pos) {
        return pos.getX() >= min.getX() && pos.getX() <= max.getX()
                && pos.getY() >= min.getY() && pos.getY() <= max.getY()
                && pos.getZ() >= min.getZ() && pos.getZ() <= max.getZ();
    }

    Site expanded(int blocks) {
        return new Site(min.offset(-blocks, -blocks, -blocks), max.offset(blocks, blocks, blocks));
    }

    static List<Integer> xyz(BlockPos p) {
        return List.of(p.getX(), p.getY(), p.getZ());
    }

    static boolean available(ServerLevel level, BlockPos pos) {
        return level.isInWorldBounds(pos) && level.getWorldBorder().isWithinBounds(pos) && level.isLoaded(pos);
    }

    static void check(ServerLevel level, BlockPos pos) {
        if (!available(level, pos)) throw new IllegalArgumentException("区块未加载或超出边界 " + xyz(pos));
    }

    static Site box(ServerLevel level, BlockPos a, BlockPos b, int limit) {
        check(level, a);
        check(level, b);
        var min = new BlockPos(Math.min(a.getX(), b.getX()), Math.min(a.getY(), b.getY()), Math.min(a.getZ(), b.getZ()));
        var max = new BlockPos(Math.max(a.getX(), b.getX()), Math.max(a.getY(), b.getY()), Math.max(a.getZ(), b.getZ()));
        int dx = max.getX() - min.getX() + 1;
        int dy = max.getY() - min.getY() + 1;
        int dz = max.getZ() - min.getZ() + 1;
        if (dx > 128 || dy > 128 || dz > 128 || dx * dy * dz > limit) {
            throw new IllegalArgumentException("建造区域过大，请缩小范围或分次施工");
        }
        return new Site(min, max);
    }

    boolean includes(BlockPos p, String shape) {
        return shape.equals("solid") || p.getX() == min.getX() || p.getX() == max.getX()
                || p.getZ() == min.getZ() || p.getZ() == max.getZ()
                || shape.equals("shell") && (p.getY() == min.getY() || p.getY() == max.getY());
    }

    static String describe(ServerPlayer player) {
        var level = player.level();
        var origin = player.blockPosition();
        var context = new LinkedHashMap<String, Object>();
        context.put("feetAbsolute", xyz(origin));
        context.put("waterEvaporates", level.environmentAttributes().getValue(EnvironmentAttributes.WATER_EVAPORATES, origin));
        context.put("facing", player.getDirection().getName());
        if (player.pick(12, 1, false) instanceof BlockHitResult hit && hit.getType() == HitResult.Type.BLOCK) {
            context.put("targetOffset", xyz(hit.getBlockPos().subtract(origin)));
            context.put("targetBlock", BlockStateParser.serialize(level.getBlockState(hit.getBlockPos())));
        }
        var heights = new ArrayList<List<Integer>>();
        for (int z = -8; z <= 8; z++) {
            var row = new ArrayList<Integer>();
            for (int x = -8; x <= 8; x++) {
                var pos = origin.offset(x, 0, z);
                row.add(available(level, pos)
                        ? level.getHeight(Heightmap.Types.WORLD_SURFACE, pos.getX(), pos.getZ()) - origin.getY() : null);
            }
            heights.add(row);
        }
        context.put("surfaceAirOffsetY", heights);
        return new Gson().toJson(context);
    }

    static String state(BlockState state) {
        return BlockStateParser.serialize(state);
    }
}
