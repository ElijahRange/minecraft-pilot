package schematicpilot;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.player.Input;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.PlaceOnFluidBlockItem;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.LiquidBlockContainer;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * Finds a click that puts the right block down the right way round. It asks the game's own placement code what each
 * possible click would produce, so it needs no list of how every block turns.
 */
final class Placer {
	/** One right-click: which face of which block, where on it, and whether sneaking. */
	record Click(BlockPos block, Direction face, Vec3 point, boolean sneak) { }

	/**
	 * Something to put at a position.
	 *
	 * @param goal the block to end up with, or null when any full block will do
	 * @param item what to hold
	 * @param sample an item to try placements with
	 * @param loneChest a double chest may start out as a single one
	 */
	record Job(BlockPos cell, BlockState goal, Predicate<ItemStack> item, Item sample, boolean loneChest) {
		boolean bucket() {
			return sample == Items.WATER_BUCKET || sample == Items.LAVA_BUCKET;
		}

		/** Lily pads go on whatever water the player looks at, not against a block. */
		boolean floats() {
			return sample instanceof PlaceOnFluidBlockItem;
		}
	}

	/** Never exactly in the middle: there the game switches between top and bottom half, or left and right hinge. */
	private static final double[] FEW = {0.44, 0.2, 0.8};
	private static final double[] MANY = {0.44, 0.6, 0.25, 0.78, 0.08, 0.92};
	/** What it leaves of the reach when it looks for a place to stand, when nothing else is left, and for the click itself. */
	private static final double PLAN_SPARE = 0.3;
	private static final double FAR_SPARE = 0.15;
	private static final double SPARE = 0.1;
	private static final float MARGIN = 3;
	private static final Map<Class<?>, Boolean> REACTS = new HashMap<>();
	private static Method placementState;

	private static final ItemStack WATER = new ItemStack(Items.WATER_BUCKET);

	/** Plan with nearly all of the player's reach, for when nothing else is left. */
	boolean stretch;

	private final Terrain terrain;
	private final LocalPlayer player;

	Placer(Terrain terrain) {
		this.terrain = terrain;
		this.player = terrain.player;
	}

	/** Whether right-clicking this block does something of its own unless the player sneaks. */
	static boolean reacts(BlockState state) {
		return REACTS.computeIfAbsent(state.getBlock().getClass(), type -> {
			for (Class<?> c = type; c != null && c != BlockBehaviour.class; c = c.getSuperclass()) {
				for (Method method : c.getDeclaredMethods()) {
					if (method.getName().equals("useWithoutItem") || method.getName().equals("useItemOn")) {
						return true;
					}
				}
			}
			return false;
		});
	}

	double eyeHeight(boolean sneak) {
		return player.getEyeHeight(sneak ? Pose.CROUCHING : Pose.STANDING);
	}

	private double range(boolean own, boolean planning, boolean far) {
		return (own ? terrain.ownReach() : player.blockInteractionRange()) - (!planning ? SPARE : far ? FAR_SPARE : PLAN_SPARE);
	}

	/** A click that works for a player with their feet here, or null. */
	Click find(Vec3 feet, Job job, boolean planning) {
		BlockPos cell = job.cell;
		double range = range(job.bucket() || job.floats(), planning, stretch);
		Vec3 middle = Vec3.atCenterOf(cell);
		if (feet.add(0, 1.4, 0).distanceTo(middle) > range + 1) {
			return null;
		}
		// Nobody stops exactly in the middle of a block, so leave room when planning.
		if (blocked(feet, job, planning ? 0.15 : 0)) {
			return null;
		}
		if (job.floats()) {
			return onWater(feet, cell.below(), range);
		}
		BlockState have = terrain.state(cell);
		boolean detailed = job.goal != null && Rules.directional(job.goal);
		List<BlockPos> clickable = new ArrayList<>();
		if (!have.isAir() && !job.bucket()) {
			clickable.add(cell);
		}
		for (Direction side : Direction.values()) {
			clickable.add(cell.relative(side));
		}
		for (boolean sneak : new boolean[] {true, false}) {
			Vec3 eye = feet.add(0, eyeHeight(sneak), 0);
			for (BlockPos block : clickable) {
				BlockState state = terrain.state(block);
				if (state.isAir() || (!block.equals(cell) && state.canBeReplaced()) || state.getShape(terrain.level, block).isEmpty()) {
					continue;
				}
				if (!sneak && reacts(state) && !block.equals(cell)) {
					continue;
				}
				if (job.bucket() && state.getBlock() instanceof LiquidBlockContainer) {
					continue;
				}
				for (Direction face : Direction.values()) {
					if (!block.equals(cell) && !block.relative(face).equals(cell)) {
						continue;
					}
					Vec3 point = point(eye, block, state, face, range, detailed, job, sneak);
					if (point != null) {
						return new Click(block.immutable(), face, point, sneak);
					}
				}
			}
			if (job.bucket()) {
				break;
			}
		}
		return null;
	}

	private Click onWater(Vec3 feet, BlockPos water, double range) {
		Vec3 eye = feet.add(0, eyeHeight(true), 0);
		for (double u : FEW) {
			for (double v : FEW) {
				Vec3 point = new Vec3(water.getX() + u, water.getY() + 0.85, water.getZ() + v);
				BlockHitResult hit = eye.distanceTo(point) > range ? null : terrain.surface(eye, point.add(point.subtract(eye).scale(0.02)));
				if (hit != null && hit.getBlockPos().equals(water)) {
					return new Click(water.immutable(), hit.getDirection(), point, true);
				}
			}
		}
		return null;
	}

	private Vec3 point(Vec3 eye, BlockPos block, BlockState state, Direction face, double range, boolean detailed, Job job, boolean sneak) {
		VoxelShape shape = state.getShape(terrain.level, block);
		AABB box = shape.bounds().move(block);
		// The face has to be turned towards the eye to be seen at all.
		double side = switch (face) {
			case UP -> eye.y - box.minY;
			case DOWN -> box.maxY - eye.y;
			case NORTH -> box.maxZ - eye.z;
			case SOUTH -> eye.z - box.minZ;
			case WEST -> box.maxX - eye.x;
			case EAST -> eye.x - box.minX;
		};
		if (side <= 0) {
			return null;
		}
		double[] steps = detailed ? MANY : FEW;
		for (double u : steps) {
			for (double v : steps) {
				Vec3 point = Terrain.facePoint(box, face, u, v);
				BlockHitResult hit = terrain.look(eye, point, block, face, range);
				if (hit != null && works(job, eye, hit, sneak)) {
					return point;
				}
			}
		}
		return null;
	}

	private boolean works(Job job, Vec3 eye, BlockHitResult hit, boolean sneak) {
		if (job.bucket()) {
			return true;
		}
		Vec3 d = hit.getLocation().subtract(eye);
		float yaw = Controls.yaw(d, player.getYRot());
		float pitch = Controls.pitch(d);
		if (!works(job, hit, yaw, pitch, sneak)) {
			return false;
		}
		// Right on the line between two directions, the smallest shift would turn the block. Stay clear of that.
		return job.goal == null || !Rules.directional(job.goal) || works(job, hit, yaw - MARGIN, pitch, sneak) && works(job, hit, yaw + MARGIN, pitch, sneak)
				&& works(job, hit, yaw, Math.max(-90, pitch - MARGIN), sneak) && works(job, hit, yaw, Math.min(90, pitch + MARGIN), sneak);
	}

	/** Whether this exact click, looking this way, makes the block the job asks for. */
	boolean works(Job job, BlockHitResult hit, float yaw, float pitch, boolean sneak) {
		if (job.floats()) {
			return hit.getBlockPos().equals(job.cell.below());
		}
		BlockState result = simulate(job.sample, hit, yaw, pitch, sneak, job.cell);
		if (result == null) {
			return false;
		}
		return job.goal == null || Rules.progress(terrain.state(job.cell), result, job.goal, job.loneChest);
	}

	/** The player's own body is in the way of the block. */
	boolean blocked(Vec3 feet, Job job, double room) {
		BlockState goal = job.goal == null ? net.minecraft.world.level.block.Blocks.STONE.defaultBlockState() : job.goal;
		// A tripwire or a pressure plate goes off when it is put where the player stands.
		VoxelShape shape = Rules.group(goal) == 5 ? net.minecraft.world.phys.shapes.Shapes.block() : goal.getCollisionShape(terrain.level, job.cell);
		if (shape.isEmpty()) {
			return false;
		}
		AABB body = new AABB(feet.x - 0.3, feet.y, feet.z - 0.3, feet.x + 0.3, feet.y + 1.8, feet.z + 0.3);
		return shape.bounds().move(job.cell).intersects(body.inflate(room, 0, room).deflate(1.0e-4));
	}

	/** What the game would place for this click, or null when it would not place anything in that position. */
	BlockState simulate(Item item, BlockHitResult hit, float yaw, float pitch, boolean sneak, BlockPos cell) {
		if (!(item instanceof BlockItem blockItem)) {
			return null;
		}
		if (Rules.floats(item)) {
			hit = hit.withPosition(hit.getBlockPos().above());
		}
		float oldYaw = player.getYRot();
		float oldPitch = player.getXRot();
		Input keys = player.input.keyPresses;
		AABB body = player.getBoundingBox();
		try {
			// The game also checks that nobody is in the way. The player will not be where they are now, see blocked().
			player.setBoundingBox(body.move(0, 1000, 0));
			player.setYRot(yaw);
			player.setXRot(pitch);
			player.input.keyPresses = new Input(false, false, false, false, false, sneak, false);
			BlockPlaceContext context = new BlockPlaceContext(player, InteractionHand.MAIN_HAND, new ItemStack(item), hit);
			if (!context.canPlace()) {
				return null;
			}
			context = blockItem.updatePlacementContext(context);
			return context == null || !context.getClickedPos().equals(cell) ? null : placementState(blockItem, context);
		} finally {
			player.setYRot(oldYaw);
			player.setXRot(oldPitch);
			player.input.keyPresses = keys;
			player.setBoundingBox(body);
		}
	}

	private static BlockState placementState(BlockItem item, BlockPlaceContext context) {
		try {
			if (placementState == null) {
				Method method = BlockItem.class.getDeclaredMethod("getPlacementState", BlockPlaceContext.class);
				method.setAccessible(true);
				placementState = method;
			}
			// Torches, signs and banners override this to choose between standing and hanging on a wall.
			Method method = placementState;
			return (BlockState) method.invoke(item, context);
		} catch (ReflectiveOperationException e) {
			Block block = item.getBlock();
			return block.getStateForPlacement(context);
		}
	}

	/**
	 * Sides of an empty position that a block would have to be on for this job to work, going by the game's rules
	 * alone. Used to decide where a temporary support would help.
	 */
	List<Direction> usefulSides(Job job) {
		List<Direction> sides = new ArrayList<>();
		if (!terrain.state(job.cell).canBeReplaced()) {
			return sides;
		}
		for (Direction side : new Direction[] {Direction.DOWN, Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST, Direction.UP}) {
			if (job.bucket() || job.goal == null || worksFrom(job, side)) {
				sides.add(side);
			}
		}
		return sides;
	}

	private boolean worksFrom(Job job, Direction side) {
		Direction face = side.getOpposite();
		AABB cell = new AABB(job.cell);
		for (double u : FEW) {
			Vec3 point = Terrain.facePoint(cell, side, u, 0.44);
			// Clicking the empty position itself stands in for clicking a neighbour that is not there yet.
			BlockHitResult hit = new BlockHitResult(point, face, job.cell, false);
			for (float yaw = -180; yaw < 180; yaw += 30) {
				for (float pitch : new float[] {20, 80, -80}) {
					// Nobody sees the face of a block on this side while looking the other way.
					if (Vec3.directionFromRotation(pitch, yaw).dot(side.getUnitVec3()) > 0.05 && works(job, hit, yaw, pitch, true)) {
						return true;
					}
				}
			}
		}
		return false;
	}

	/** Clear of the direction the player must not look in, with some room to spare. */
	private boolean looksRight(Rules.Use use, Vec3 eye, Vec3 point) {
		float yaw = Controls.yaw(point.subtract(eye), player.getYRot());
		return use.never() == null || Direction.fromYRot(yaw - MARGIN) != use.never() && Direction.fromYRot(yaw + MARGIN) != use.never();
	}

	/** A click on the block itself, to change it with a tool, a bucket or an empty hand. */
	Click findUse(Vec3 feet, BlockPos cell, Rules.Use use, boolean planning) {
		double range = range(use.item().test(WATER) && !use.item().test(ItemStack.EMPTY), planning, false);
		Vec3 eye = feet.add(0, eyeHeight(use.sneak()), 0);
		if (eye.distanceTo(Vec3.atCenterOf(cell)) > range + 1) {
			return null;
		}
		BlockState state = terrain.state(cell);
		VoxelShape shape = state.getShape(terrain.level, cell);
		if (shape.isEmpty()) {
			return null;
		}
		AABB box = shape.bounds().move(cell);
		for (Direction face : new Direction[] {Direction.UP, Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST, Direction.DOWN}) {
			if (use.topOnly() && face != Direction.UP) {
				break;
			}
			for (double u : MANY) {
				for (double v : MANY) {
					Vec3 point = Terrain.facePoint(box, face, u, v);
					if (terrain.look(eye, point, cell, face, range) != null && looksRight(use, eye, point)) {
						return new Click(cell.immutable(), face, point, use.sneak());
					}
				}
			}
		}
		return null;
	}
}