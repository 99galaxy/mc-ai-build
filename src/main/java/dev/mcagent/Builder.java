package dev.mcagent;

import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.decoration.Mannequin;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;

final class Builder extends Mannequin {
    private final ServerLevel world;
    private final BlockPos origin;
    private final Map<BlockPos, BuildPlan.Material> pool;
    private final Deque<BuildPlan.Step> queue = new ArrayDeque<>();
    private final List<String> errors = new ArrayList<>();
    private int skipped;
    private final int total;
    private int added;
    private int replaced;
    private int removed;

    Builder(ServerLevel world, String name, BlockPos pos, List<BuildPlan.Step> steps) {
        this(world, name, pos, steps, Map.of());
    }

    Builder(ServerLevel world, String name, BlockPos pos, List<BuildPlan.Step> steps,
            Map<BlockPos, BuildPlan.Material> pool) {
        super(world);
        this.world = world;
        this.origin = pos;
        this.pool = pool;
        queue.addAll(steps);
        total = steps.size();
        setCustomName(Component.literal(name));
        setCustomNameVisible(true);
        setNoGravity(true);
        setPermanentlyInvulnerable(true);
        noPhysics = true;
        // Start above the player so the client-side mannequin cannot push them off the origin.
        snapTo(Vec3.atBottomCenterOf(pos).add(0, 2.25, 0));
    }

    @Override public boolean shouldBeSaved() { return false; }
    @Override public boolean isPushable() { return false; }
    @Override protected void pushEntities() {}

    int remaining() { return queue.size(); }
    int skipped() { return skipped; }
    BuildPlan.Counts counts() { return new BuildPlan.Counts(added, replaced, removed); }
    String progress() { return getName().getString() + " " + (total - remaining()) + "/" + total; }
    List<String> errors() { return List.copyOf(errors); }

    void work() {
        var step = queue.peek();
        if (step == null) return;
        var target = step.target();
        try {
            Site.check(world, target);
            var center = Vec3.atCenterOf(target);
            boolean moving = step.action().equals("move");
            var destination = moving ? Vec3.atBottomCenterOf(target) : center.add(0, 0.75, 0);
            var delta = destination.subtract(position());
            lookAt(EntityAnchorArgument.Anchor.EYES, center);
            setYBodyRot(getYRot());
            if (delta.length() > (moving ? 0.5 : 2.5)) {
                var next = position().add(delta.normalize().scale(0.5));
                Site.check(world, BlockPos.containing(next));
                setPos(next);
                return;
            }
            if (moving) {
                snapTo(destination);
            } else {
                edit(step);
            }
        } catch (RuntimeException ex) {
            if (!(ex instanceof IllegalArgumentException)) McAgent.LOG.warn("Builder action failed at {}", target, ex);
            recordError("相对坐标 " + Site.xyz(target.subtract(origin)) + " "
                    + (ex instanceof IllegalArgumentException ? ex.getMessage() : "施工异常"));
            skipped++;
        }
        queue.remove();
    }

    private void edit(BuildPlan.Step step) {
        var pos = step.target();
        var old = world.getBlockState(pos);
        boolean breaking = step.action().equals("break");
        if (breaking ? old.isAir() : step.material().matches(old)) return;
        var state = step.material().state();
        if (!step.stillApproved(old)) {
            throw new IllegalArgumentException("返工清单生成后方块已改变");
        }
        if (old.hasBlockEntity() || old.getDestroySpeed(world, pos) < 0) {
            throw new IllegalArgumentException("受保护的方块或方块实体");
        }
        if (!breaking) {
            if (!step.replace() && !old.canBeReplaced()) throw new IllegalArgumentException("已有方块");
            BuildMaterials.checkLiquidPlacement(world, pos, state);
            if (!pool.isEmpty()) BuildMaterials.checkPoolCell(world, origin, pos, state, pool, true);
            if (!state.canSurvive(world, pos)) throw new IllegalArgumentException("缺少支撑");
            if (world.players().stream().anyMatch(player -> player.getBoundingBox().intersects(new AABB(pos)))) {
                throw new IllegalArgumentException("玩家占据该位置");
            }
        }
        // destroyBlock restores the resident fluid. Drain standalone liquid cells to air instead.
        boolean draining = breaking && old.getBlock() instanceof LiquidBlock;
        var held = breaking ? Items.DIAMOND_PICKAXE : BuildMaterials.placementItem(state);
        if (draining) held = Items.BUCKET;
        if (!getMainHandItem().is(held)) setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(held));
        swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
        boolean changed = breaking && !draining
                ? world.destroyBlock(pos, false, this)
                : world.setBlock(pos, step.material().placementState(world, pos), Block.UPDATE_ALL);
        if (!changed) throw new IllegalArgumentException("方块未改变");
        if (breaking) removed++;
        else if (old.isAir() || old.canBeReplaced()) added++;
        else replaced++;
    }

    private void recordError(String error) {
        if (errors.size() < 24) errors.add(error);
    }
}
