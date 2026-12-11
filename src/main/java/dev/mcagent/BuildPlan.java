package dev.mcagent;

import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CrossCollisionBlock;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.WallBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class BuildPlan {
    record Material(BlockState state, String specification, Set<Property<?>> automatic) {
        // Only let the game decide connections the plan did not explicitly specify.
        static Material from(BlockStateParser.BlockResult parsed, String specification) {
            var connections = new HashSet<Property<?>>();
            switch (parsed.blockState().getBlock()) {
                case CrossCollisionBlock ignored -> connections.addAll(CrossCollisionBlock.PROPERTY_BY_DIRECTION.values());
                case WallBlock ignored -> {
                    connections.addAll(WallBlock.PROPERTY_BY_DIRECTION.values());
                    connections.add(WallBlock.UP);
                }
                case StairBlock ignored -> connections.add(StairBlock.SHAPE);
                default -> {}
            }
            connections.removeAll(parsed.properties().keySet());
            return new Material(parsed.blockState(), specification, Set.copyOf(connections));
        }

        boolean matches(BlockState actual) {
            if (state == actual) return true;
            if (automatic.isEmpty() || state.getBlock() != actual.getBlock()) return false;
            for (var property : state.getProperties()) {
                if (!automatic.contains(property) && !state.getValue(property).equals(actual.getValue(property))) {
                    return false;
                }
            }
            return true;
        }

        private boolean isFlowingVariant(BlockState other) {
            return state.getBlock() instanceof LiquidBlock && other.getBlock() == state.getBlock()
                    && !other.getFluidState().isSource() && other.setValue(LiquidBlock.LEVEL, 0) == state;
        }

        BlockState placementState(ServerLevel level, BlockPos pos) {
            if (automatic.isEmpty()) return state;
            var connected = Block.updateFromNeighbourShapes(state, level, pos);
            if (state.getBlock() != connected.getBlock()) return state;
            var result = state;
            for (var property : automatic) {
                result = copyProperty(result, connected, property);
            }
            return result;
        }

        private static <T extends Comparable<T>> BlockState copyProperty(BlockState target, BlockState source,
                                                                        Property<T> property) {
            return target.setValue(property, source.getValue(property));
        }
    }

    record Step(String action, BlockPos target, Material material, boolean replace, BlockState approvedBefore) {
        boolean stillApproved(BlockState current) {
            if (approvedBefore == null || current == approvedBefore) return true;
            // Earlier sources may flow into another approved gap while the builder approaches it.
            return material.isFlowingVariant(current)
                    && (approvedBefore.isAir() || material.isFlowingVariant(approvedBefore));
        }
    }
    record Worker(String name, List<Step> steps) {}
    record Counts(int added, int replaced, int removed) {}

    private record Claim(int worker, int step) {
        String describe(Blueprint blueprint) {
            var source = blueprint.workers().get(worker);
            String action = source.steps().get(step).action().equals("place") ? "放置" : "拆除";
            return "工匠" + (worker + 1) + "「" + source.name() + "」第" + (step + 1) + "步"
                    + "（" + action + "）";
        }
    }

    private record Conflict(Claim first, Claim second) {}

    static final class WorkerConflict extends IllegalArgumentException {
        WorkerConflict(Blueprint blueprint, Map<Conflict, BlockPos> overlaps) {
            super(describe(blueprint, overlaps));
        }

        private static String describe(Blueprint blueprint, Map<Conflict, BlockPos> overlaps) {
            var details = new StringBuilder();
            overlaps.forEach((conflict, pos) -> details.append("相对位置 ").append(Site.xyz(pos)).append('\n')
                    .append(conflict.first().describe(blueprint)).append(" 与 ")
                    .append(conflict.second().describe(blueprint)).append("重叠。\n"));
            return details.append("每格只能由一名工匠修改。请检查全部步骤，调整分区边界，或将重叠步骤交给同一名工匠按顺序执行。").toString();
        }
    }

    private static final int MAX_CONFLICT_EXAMPLES = 6;
    private static final int MAX_STEPS_PER_WORKER = 4096;
    private static final Material AIR = new Material(Blocks.AIR.defaultBlockState(), "minecraft:air", Set.of());

    private final List<Worker> workers;
    private final Map<BlockPos, Material> changes;
    private final Site bounds;
    private final Counts counts;

    private BuildPlan(List<Worker> workers, Map<BlockPos, Material> changes, Site bounds, Counts counts) {
        this.workers = List.copyOf(workers);
        this.changes = Map.copyOf(changes);
        this.bounds = bounds;
        this.counts = counts;
    }

    static BuildPlan prepare(ServerLevel level, BlockPos origin, Blueprint blueprint, Site restriction) {
        var plans = new ArrayList<Worker>();
        var changes = new LinkedHashMap<BlockPos, Material>();
        var claims = new HashMap<BlockPos, Claim>();
        var overlaps = new LinkedHashMap<Conflict, BlockPos>();
        int added = 0;
        int replaced = 0;
        int removed = 0;
        BlockPos low = null;
        BlockPos high = null;

        for (int workerIndex = 0; workerIndex < blueprint.workers().size(); workerIndex++) {
            var source = blueprint.workers().get(workerIndex);
            var steps = new ArrayList<Step>();
            int expanded = 0;
            for (int stepIndex = 0; stepIndex < source.steps().size(); stepIndex++) {
                var operation = source.steps().get(stepIndex);
                if (operation.action().equals("move")) {
                    var target = origin.offset(operation.from());
                    checkTarget(level, origin, restriction, target);
                    checkWorkerSize(source.name(), ++expanded);
                    steps.add(new Step("move", target, null, false, null));
                    continue;
                }

                var claim = new Claim(workerIndex, stepIndex);
                var first = origin.offset(operation.from());
                var second = origin.offset(operation.to());
                var box = Site.box(level, first, second, MAX_STEPS_PER_WORKER);
                var material = operation.action().equals("place")
                        ? parseBlock(level, origin, operation.block())
                        : AIR;

                for (var target : BlockPos.betweenClosed(box.min(), box.max())) {
                    if (!box.includes(target, operation.shape())) continue;
                    checkWorkerSize(source.name(), ++expanded);
                    var immutable = target.immutable();
                    checkTarget(level, origin, restriction, immutable);
                    var previous = claims.putIfAbsent(immutable, claim);
                    if (previous != null && previous.worker() != workerIndex) {
                        // Keep one example per pair of source steps, even for large overlapping volumes.
                        if (overlaps.size() < MAX_CONFLICT_EXAMPLES) {
                            overlaps.putIfAbsent(new Conflict(previous, claim), immutable.subtract(origin));
                        }
                        continue;
                    }

                    var earlier = changes.get(immutable);
                    var old = earlier == null ? level.getBlockState(immutable) : earlier.state();
                    checkProtected(level, origin, immutable, old);
                    if (operation.action().equals("break")) {
                        if (!old.isAir()) removed++;
                    } else if (!material.matches(old)) {
                        BuildMaterials.checkLiquidPlacement(level, immutable, material.state());
                        boolean liquid = material.state().getBlock() instanceof LiquidBlock;
                        if ((restriction != null || liquid) && !operation.replace() && !old.canBeReplaced()) {
                            String action = restriction == null ? "注液" : "返工";
                            String hint = liquid ? BuildMaterials.poolHint(immutable.subtract(origin)) : "";
                            throw new IllegalArgumentException(action + "位置 " + Site.xyz(immutable.subtract(origin))
                                    + " 已有方块 " + Site.state(old) + "，无法直接覆盖。" + hint);
                        }
                        if (old.isAir() || old.canBeReplaced()) added++;
                        else replaced++;
                    }

                    changes.put(immutable, material);
                    steps.add(new Step(operation.action(), immutable, material, operation.replace(),
                            restriction == null ? null : old));
                    low = lower(low, immutable);
                    high = higher(high, immutable);
                }
            }
            if (expanded == 0) {
                throw new IllegalArgumentException("工匠 " + source.name()
                        + " 没有可执行步骤。建议移除空工匠或补充施工步骤。");
            }
            plans.add(new Worker(source.name(), List.copyOf(steps)));
        }

        if (!overlaps.isEmpty()) throw new WorkerConflict(blueprint, overlaps);
        Site bounds = low == null ? new Site(origin, origin) : new Site(low, high);
        return new BuildPlan(plans, changes, bounds, new Counts(added, replaced, removed));
    }

    List<Worker> workers() {
        return workers;
    }

    Map<BlockPos, Material> changes() {
        return changes;
    }

    void checkPool(ServerLevel level, BlockPos origin) {
        changes.forEach((pos, material) ->
                BuildMaterials.checkPoolCell(level, origin, pos, material.state(), changes, false));
    }

    Site bounds() {
        return bounds;
    }

    Counts counts() {
        return counts;
    }

    int totalSteps() {
        return workers.stream().mapToInt(worker -> worker.steps().size()).sum();
    }

    Map<BlockPos, Material> expectedFinal(Map<BlockPos, Material> previous) {
        var result = new LinkedHashMap<>(previous);
        result.putAll(changes);
        return Map.copyOf(result);
    }

    private static void checkTarget(ServerLevel level, BlockPos origin, Site restriction, BlockPos target) {
        if (restriction != null && !restriction.contains(target)) {
            throw new IllegalArgumentException("返工相对位置 " + Site.xyz(target.subtract(origin))
                    + " 超出原施工区域附近。建议只修改原建筑及其周围 8 格。");
        }
        Site.check(level, target);
    }

    private static void checkProtected(ServerLevel level, BlockPos origin, BlockPos pos, BlockState state) {
        if (state.hasBlockEntity()) {
            throw new IllegalArgumentException("相对位置 " + Site.xyz(pos.subtract(origin))
                    + " 含方块实体，属于受保护方块。建议避开容器、机器或其它方块实体。");
        }
        if (state.getDestroySpeed(level, pos) < 0) {
            throw new IllegalArgumentException("相对位置 " + Site.xyz(pos.subtract(origin))
                    + " 是不可破坏方块。建议避开基岩、屏障等保护方块。");
        }
    }

    private static Material parseBlock(ServerLevel level, BlockPos origin, String block) {
        try {
            var input = new StringReader(block);
            var registry = level.registryAccess().lookupOrThrow(Registries.BLOCK);
            var result = BlockStateParser.parseForBlock(registry, input, false);
            var parsed = result.blockState();
            if (input.canRead()) {
                throw new IllegalArgumentException("方块写法 " + block
                        + " 含多余内容。建议使用已注册的完整方块 ID 和合法状态属性。");
            }
            if (parsed.isAir()) {
                throw new IllegalArgumentException("施工方案不能放置空气。建议改用 break 动作拆除方块。");
            }
            if (parsed.hasBlockEntity()) {
                throw new IllegalArgumentException("方块 " + block
                        + " 含方块实体，当前不支持放置。建议改用普通已注册方块。");
            }
            if (parsed.getBlock() instanceof LiquidBlock && !parsed.getFluidState().isSource()) {
                throw new IllegalArgumentException("请放置液体源方块，省略 level 或使用 level=0。流动由游戏自动计算。");
            }
            if (BuildMaterials.placementItem(parsed) == Items.AIR) {
                throw new IllegalArgumentException("方块 " + block
                        + " 缺少可用的方块物品或液体桶。请用 search_blocks 查询可放置材料。");
            }
            if (parsed.getDestroySpeed(level, origin) < 0) {
                throw new IllegalArgumentException("方块 " + block
                        + " 是不可破坏方块。建议改用普通装饰或结构方块。");
            }
            String specification = block.contains(":") ? block : "minecraft:" + block;
            return Material.from(result, specification);
        } catch (CommandSyntaxException ex) {
            throw new IllegalArgumentException("未知或不合格方块 " + block
                    + "。建议使用当前服务器已注册的完整方块 ID；模组方块也必须已安装。");
        }
    }

    private static void checkWorkerSize(String worker, int steps) {
        if (steps > MAX_STEPS_PER_WORKER) {
            throw new IllegalArgumentException("工匠 " + worker + " 超过 "
                    + MAX_STEPS_PER_WORKER + " 个动作。建议缩小范围或拆分给更多工匠。");
        }
    }

    private static BlockPos lower(BlockPos current, BlockPos candidate) {
        if (current == null) return candidate;
        return new BlockPos(Math.min(current.getX(), candidate.getX()),
                Math.min(current.getY(), candidate.getY()),
                Math.min(current.getZ(), candidate.getZ()));
    }

    private static BlockPos higher(BlockPos current, BlockPos candidate) {
        if (current == null) return candidate;
        return new BlockPos(Math.max(current.getX(), candidate.getX()),
                Math.max(current.getY(), candidate.getY()),
                Math.max(current.getZ(), candidate.getZ()));
    }
}
