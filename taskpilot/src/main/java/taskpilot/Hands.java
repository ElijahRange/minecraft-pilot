package taskpilot;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Predicate;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

/** Breaks blocks and uses items on blocks, always through what the crosshair can really see. */
final class Hands {
	enum Result { BUSY, DONE, FAILED }

	private static final int DIG_LIMIT = 600;
	private static final int MISSES_PER_POINT = 3;
	/** So many ticks longer than a block takes, and something is wrong with it. */
	private static final int LATE = 30;
	private static final int ASK_AGAIN = 20;
	/** A block that was dug so often and is there again: maybe the pickaxe only exists in the player's own game. */
	private static final int COMES_BACK = 5;
	/** How long it waits after hitting ore before it takes something else in hand, on top of the lag. */
	private static final int STAYS = 30;

	private final Terrain terrain;
	private final Bag bag;
	private final Controls controls;
	private BlockPos digging;
	private int digTicks;
	private BlockPos hitting;
	private int hits;
	private BlockPos aimed;
	private int misses;
	private final Map<BlockPos, Integer> dug = new HashMap<>();
	private int keepUntil;

	Hands(Terrain terrain, Bag bag, Controls controls) {
		this.terrain = terrain;
		this.bag = bag;
		this.controls = controls;
	}

	/** Breaks a block, first removing natural blocks that are in the way. Call every tick until it stops being BUSY. */
	Result dig(BlockPos target) {
		if (!target.equals(digging)) {
			digging = target.immutable();
			digTicks = 0;
		}
		if (terrain.state(target).isAir() || terrain.state(target).getShape(terrain.level, target).isEmpty()) {
			if (digTicks > 0) {
				count(digging);
			}
			digging = null;
			return Result.DONE;
		}
		if (++digTicks > DIG_LIMIT) {
			digging = null;
			return Result.FAILED;
		}
		Digger digger = terrain.digger;
		if (digger != null && digger.can(target) && digger.reaches(target) && terrain.mayBreak(target)) {
			digger.want(target);
			return Result.BUSY;
		}
		if (digger != null && digger.scant(terrain.state(target))) {
			return Result.BUSY;
		}
		BlockPos block = target;
		// Asking for a point on a target that is hidden would set back the count of misses on the block in front of it.
		Vec3 aim = terrain.aimAt(target, null) == null ? null : aim(target, null);
		if (aim == null) {
			BlockHitResult hit = terrain.clip(terrain.player.getEyePosition(), Vec3.atCenterOf(target));
			if (hit == null || hit.getBlockPos().equals(target)) {
				return fail();
			}
			block = hit.getBlockPos();
			if (terrain.underfoot(block) && !terrain.groundWithin(block, Terrain.SAFE_DROP)) {
				return fail();
			}
			aim = aim(block, null);
			if (aim == null) {
				return fail();
			}
		}
		if (!terrain.mayBreak(block)) {
			return fail();
		}
		BlockState state = terrain.state(block);
		boolean toolReady = (free() || bag.toolInHand(state)) && bag.equipTool(state);
		boolean settled = Controls.lookAt(terrain.player, aim);
		BlockHitResult crosshair = terrain.crosshair();
		if (crosshair == null || !crosshair.getBlockPos().equals(block)) {
			missed(settled);
		} else if (toolReady && !ask(block, state)) {
			controls.attack = true;
			controls.digging = block;
			if (bag.fortuneFirst && Terrain.ore(state)) {
				keepUntil = later();
			}
		}
		return Result.BUSY;
	}

	private int later() {
		var info = terrain.player.connection.getPlayerInfo(terrain.player.getUUID());
		return terrain.player.tickCount + STAYS + (info == null ? 0 : Math.clamp(info.getLatency() / 50, 0, STAYS));
	}

	/** Ticks the block it is at takes with the best tool there is. A cobweb takes hundreds without a sword. */
	int takes() {
		if (digging == null) {
			return 0;
		}
		BlockState state = terrain.state(digging);
		double ticks = state.getDestroySpeed(terrain.level, digging) * (bag.canHarvest(state) ? 30 : 100) / bag.toolSpeed(state);
		return (int) Math.clamp(ticks, 0, DIG_LIMIT);
	}

	/**
	 * Whether something else may be taken in hand. The server may finish a block a moment later, with whatever is in hand by then. So the
	 * pickaxe stays there until the ore is gone, or its Fortune would be lost, and with a shovel the ore too.
	 */
	boolean free() {
		return !Bag.usablePickaxe(terrain.player.getMainHandItem())
				|| (terrain.player.tickCount >= keepUntil && (terrain.digger == null || !bag.fortuneFirst || !terrain.digger.waitsForOre()));
	}

	private void count(BlockPos pos) {
		if (dug.size() > 200) {
			dug.clear();
		}
		if (dug.merge(pos, 1, Integer::sum) % COMES_BACK == 0) {
			Pilot.debug("dug " + pos + " " + dug.get(pos) + " times");
			bag.resync();
		}
	}

	/**
	 * A block that is long gone on the server can stay in the player's own game, and comes back there every time it is dug.
	 * The server answers a right-click with what is really there. With a pickaxe in hand that does nothing else.
	 */
	private boolean ask(BlockPos block, BlockState state) {
		if (!block.equals(hitting)) {
			hitting = block.immutable();
			hits = 0;
		}
		hits++;
		int late = hits - LATE - (int) Math.min(DIG_LIMIT, 3 / Math.max(1.0e-3f, state.getDestroyProgress(terrain.player, terrain.level, block)));
		if (late < 0 || late % ASK_AGAIN > 1 || state.hasBlockEntity() || !Bag.usablePickaxe(terrain.player.getMainHandItem())) {
			return false;
		}
		if (late % ASK_AGAIN == 1) {
			Pilot.debug("asking the server about " + Terrain.id(state) + " at " + block + ", hit for " + hits + " ticks");
			controls.use = true;
		}
		return true;
	}

	/**
	 * Aiming exactly at a block's edge can land the crosshair on its neighbour. After a few misses this moves on
	 * to another visible point of the same block.
	 */
	private Vec3 aim(BlockPos block, Direction face) {
		if (!block.equals(aimed)) {
			aimed = block.immutable();
			misses = 0;
		}
		return terrain.aimAt(block, face, misses / MISSES_PER_POINT);
	}

	private void missed(boolean settled) {
		if (settled && ++misses % MISSES_PER_POINT == 0) {
			Pilot.debug("crosshair misses " + aimed + ", trying another point");
		}
	}

	private Result fail() {
		Pilot.debug("cannot dig " + digging + " " + Terrain.id(terrain.state(digging)));
		digging = null;
		return Result.FAILED;
	}

	/** Places a block into an empty or liquid space, against whichever neighbour is in view. */
	Result fill(BlockPos cell, Predicate<ItemStack> item) {
		Direction side = fillSide(cell);
		return side == null ? Result.FAILED : useOn(cell.relative(side), side.getOpposite(), item);
	}

	/** Which neighbour of a space can be clicked from here to place a block into it, or null. */
	Direction fillSide(BlockPos cell) {
		if (terrain.player.getBoundingBox().intersects(new AABB(cell))
				|| terrain.player.getEyePosition().distanceTo(Vec3.atCenterOf(cell)) > 5.5) {
			return null;
		}
		for (Direction side : Direction.values()) {
			BlockPos next = cell.relative(side);
			if (terrain.supports(next) && terrain.aimAt(next, side.getOpposite()) != null) {
				return side;
			}
		}
		return null;
	}

	/** Aims at a block such as a bed and, when asked, right-clicks it. Returns whether it did. */
	boolean use(BlockPos block, boolean click) {
		Vec3 aim = aim(block, null);
		if (aim == null) {
			return false;
		}
		boolean settled = Controls.lookAt(terrain.player, aim);
		BlockHitResult crosshair = terrain.crosshair();
		if (crosshair == null || !crosshair.getBlockPos().equals(block)) {
			missed(settled);
		} else if (click) {
			controls.use = true;
			return true;
		}
		return false;
	}

	/** Right-clicks a face of a block with an item. The caller checks the world to see when it worked. */
	Result useOn(BlockPos block, Direction face, Predicate<ItemStack> item) {
		if (bag.count(item) == 0) {
			return Result.FAILED;
		}
		Vec3 aim = aim(block, face);
		if (aim == null) {
			return Result.FAILED;
		}
		boolean itemReady = bag.equip(item);
		boolean settled = Controls.lookAt(terrain.player, aim);
		BlockHitResult crosshair = terrain.crosshair();
		if (crosshair == null || !crosshair.getBlockPos().equals(block) || crosshair.getDirection() != face) {
			missed(settled);
		} else if (itemReady) {
			controls.use = true;
		}
		return Result.BUSY;
	}
}
