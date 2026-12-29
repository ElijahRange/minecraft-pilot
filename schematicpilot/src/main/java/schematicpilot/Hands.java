package schematicpilot;

import java.util.function.Predicate;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

/** Breaks blocks and uses items on blocks, always through what the crosshair can really see. */
final class Hands {
	enum Result { BUSY, DONE, FAILED }

	private static final int DIG_LIMIT = 600;
	private static final int MISSES_PER_POINT = 3;

	private final Terrain terrain;
	private final Bag bag;
	private final Controls controls;
	private BlockPos digging;
	private int digTicks;
	private BlockPos aimed;
	/** For each block apart. While digging it looks at the target and at what is in front of it by turns. */
	private final java.util.Map<BlockPos, Integer> misses = new java.util.HashMap<>();
	private Placer.Click pressing;
	private int pressTicks;
	private int steady;
	private static final int PRESS_LIMIT = 40;

	final Placer placer;
	/** Digs without the crosshair. */
	FarDig far;

	Hands(Terrain terrain, Bag bag, Controls controls) {
		this.placer = new Placer(terrain);
		this.terrain = terrain;
		this.bag = bag;
		this.controls = controls;
	}

	/** By hand a log takes 60 ticks. */
	private static final int SLOW = 90;

	/** When it last dug something by hand, which takes the right tool in hand. */
	int dugAt = -100;

	/** Breaks a block, first removing natural blocks that are in the way. Call every tick until it stops being BUSY. */
	Result dig(BlockPos target) {
		dugAt = terrain.player.tickCount;
		if (!target.equals(digging)) {
			digging = target.immutable();
			digTicks = 0;
			misses.clear();
		}
		if (terrain.state(target).isAir() || terrain.state(target).getShape(terrain.level, target).isEmpty()) {
			digging = null;
			return Result.DONE;
		}
		if (++digTicks > DIG_LIMIT) {
			BlockHitResult ahead = terrain.crosshair();
			Helper.note(Minecraft.getInstance(), Helper.SAID, "Gave up digging " + Terrain.id(terrain.state(target)) + " at " + target.toShortString() + " with "
					+ Bag.id(terrain.player.getMainHandItem()) + ", looking at " + (ahead == null ? "nothing" : ahead.getBlockPos().toShortString()) + (terrain.player.onGround() ? "" : ", not on the ground")
					+ (ahead != null && hidden(ahead) ? ", " + Guard.inFront(terrain.player, 5).getType().toShortString() + " in front of it" : "") + (terrain.player.isUsingItem() ? ", using an item" : ""));
			digging = null;
			return Result.FAILED;
		}
		BlockPos block = target;
		Vec3 aim = point(target, null);
		if (aim == null) {
			BlockHitResult hit = terrain.clip(terrain.player.getEyePosition(), Vec3.atCenterOf(target));
			if (hit == null || hit.getBlockPos().equals(target)) {
				return fail();
			}
			block = hit.getBlockPos();
			if (terrain.underfoot(block) && !terrain.groundWithin(block, terrain.safeDrop(block))) {
				return fail();
			}
			aim = point(block, null);
			if (aim == null) {
				return fail();
			}
		}
		if (!terrain.mayBreak(block)) {
			return fail();
		}
		BlockState state = terrain.state(block);
		boolean toolReady = bag.equipTool(state);
		boolean settled = Controls.lookAt(terrain.player, aim);
		BlockHitResult crosshair = terrain.crosshair();
		if (digTicks % SLOW == 0) {
			Minecraft mc = Minecraft.getInstance();
			Pilot.debug("still digging " + target.toShortString() + " after " + digTicks + " ticks, now at " + Terrain.id(state) + " " + block.toShortString() + ", tool " + (toolReady ? "ready" : "not ready")
					+ ", aim " + (settled ? "steady" : "moving") + ", crosshair on " + (crosshair == null ? "nothing" : crosshair.getBlockPos().toShortString()) + ", the game "
					+ (mc.gameMode.isDestroying() ? "digs" : "does not dig") + (mc.mouseHandler.isMouseGrabbed() ? "" : ", mouse free") + (terrain.player.isUsingItem() ? ", using an item" : "")
					+ ", feet " + terrain.player.position());
		}
		if (crosshair == null || !crosshair.getBlockPos().equals(block)) {
			missed(settled);
		} else if (toolReady) {
			if (hidden(crosshair) && far != null && far.can(block)) {
				far.tick(java.util.List.of(block));
				return Result.BUSY;
			}
			controls.attack = true;
			controls.digging = block;
		}
		return Result.BUSY;
	}

	/**
	 * Something alive is in front of the block, such as a pet that fell into the same hole. The game only ever hits that then. The
	 * player stood in its hole for an hour, and no block around it could be dug.
	 */
	private boolean hidden(BlockHitResult crosshair) {
		return Guard.inFront(terrain.player, crosshair.getLocation().distanceTo(terrain.player.getEyePosition())) != null;
	}

	/**
	 * Aiming exactly at a block's edge can land the crosshair on its neighbour. After a few misses this moves on
	 * to another visible point of the same block.
	 */
	private Vec3 aim(BlockPos block, Direction face) {
		if (!block.equals(aimed)) {
			misses.clear();
		}
		return point(block, face);
	}

	private Vec3 point(BlockPos block, Direction face) {
		aimed = block.immutable();
		return terrain.aimAt(block, face, misses.getOrDefault(block, 0) / MISSES_PER_POINT);
	}

	private void missed(boolean settled) {
		if (settled && misses.merge(aimed, 1, Integer::sum) % MISSES_PER_POINT == 0) {
			Pilot.debug("crosshair misses " + aimed + ", trying another point");
		}
	}

	private Result fail() {
		Pilot.debug("cannot dig " + digging + " " + Terrain.id(terrain.state(digging)));
		digging = null;
		return Result.FAILED;
	}

	/**
	 * Aims at an exact spot and right-clicks once. DONE means the click went out this tick. The camera first holds
	 * still for a few ticks, because the server only hears about a turn after the tick it happens in.
	 */
	Result press(Placer.Click click, Predicate<ItemStack> item, int hold, java.util.function.Predicate<BlockHitResult> check) {
		if (!click.equals(pressing)) {
			pressing = click;
			pressTicks = 0;
			steady = 0;
		}
		if (++pressTicks > PRESS_LIMIT || bag.settled() && bag.count(item) == 0 && !item.test(ItemStack.EMPTY)) {
			Pilot.debug("gave up on " + click + " after " + pressTicks + " ticks");
			pressing = null;
			return Result.FAILED;
		}
		controls.sneak = click.sneak();
		// The bag knows what is the player's own and must not be used up. Only when an empty hand will do does it not matter.
		boolean ready = item.test(ItemStack.EMPTY) && item.test(terrain.player.getMainHandItem()) ? bag.settled() : bag.equip(item);
		boolean posed = Math.abs(terrain.player.getEyeHeight() - placer.eyeHeight(click.sneak())) < 0.01
				&& terrain.player.isShiftKeyDown() == click.sneak();
		boolean still = terrain.player.getDeltaMovement().horizontalDistanceSqr() < 1.0e-4;
		boolean aimed = Controls.lookAt(terrain.player, click.point());
		if (!ready || !posed || !still || !aimed) {
			steady = 0;
			return Result.BUSY;
		}
		BlockHitResult crosshair = Rules.liquid(terrain.state(click.block())) ? terrain.waterline() : terrain.crosshair();
		boolean right = crosshair != null && crosshair.getBlockPos().equals(click.block()) && crosshair.getDirection() == click.face()
				&& check.test(crosshair);
		if (!right) {
			Pilot.debug("wanted " + click + " but the crosshair is on " + (crosshair == null ? "nothing" : crosshair.getBlockPos().toShortString() + " "
					+ crosshair.getDirection() + " at " + crosshair.getLocation()) + ", eye " + terrain.player.getEyePosition() + " yaw " + terrain.player.getYRot()
					+ " pitch " + terrain.player.getXRot());
			pressing = null;
			return Result.FAILED;
		}
		if (Guard.inFront(terrain.player, crosshair.getLocation().distanceTo(terrain.player.getEyePosition())) != null) {
			// The click would go to the animal or villager standing there. It may walk on.
			steady = 0;
			return Result.BUSY;
		}
		if (++steady <= hold) {
			return Result.BUSY;
		}
		pressing = null;
		controls.clickUse = true;
		if (click.sneak() && Placer.reacts(terrain.state(click.block()))) {
			Pilot.leans(terrain.level.getGameTime());
		}
		return Result.DONE;
	}

	/** Aims at a block such as a bed and, when asked, right-clicks it. */
	void use(BlockPos block, boolean click) {
		Vec3 aim = aim(block, null);
		if (aim == null) {
			return;
		}
		boolean settled = Controls.lookAt(terrain.player, aim);
		BlockHitResult crosshair = terrain.crosshair();
		if (crosshair == null || !crosshair.getBlockPos().equals(block)) {
			missed(settled);
		} else if (click) {
			controls.use = true;
		}
	}

	/** Right-clicks a face of a block with an item, or any face when it is null. The caller checks the world to see when it worked. */
	Result useOn(BlockPos block, Direction face, Predicate<ItemStack> item) {
		if (bag.count(item) == 0) {
			return bag.settled() ? Result.FAILED : Result.BUSY;
		}
		Vec3 aim = aim(block, face);
		if (aim == null) {
			return Result.FAILED;
		}
		boolean itemReady = bag.equip(item);
		boolean settled = Controls.lookAt(terrain.player, aim);
		BlockHitResult crosshair = terrain.crosshair();
		if (crosshair == null || !crosshair.getBlockPos().equals(block) || face != null && crosshair.getDirection() != face) {
			missed(settled);
		} else if (itemReady) {
			controls.use = true;
		}
		return Result.BUSY;
	}
}
