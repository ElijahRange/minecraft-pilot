package taskpilot;

import java.util.HashSet;
import java.util.Set;
import java.util.function.Predicate;

import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;

/** Answers questions about the world: what can be walked through, stood on, or safely dug. */
final class Terrain {
	static final int SAFE_DROP = 3;
	/** How far down to look for lava beside a ledge. */
	private static final int DEEP = 40;
	private static final Set<String> HAZARDS = Set.of("fire", "soul_fire", "cactus", "sweet_berry_bush", "wither_rose",
			"magma_block", "campfire", "soul_campfire", "powder_snow", "cobweb", "nether_portal", "end_portal", "pointed_dripstone", "icicle", "brittle_ice");
	private static final Set<String> NATURAL = Set.of("grass_block", "dirt", "coarse_dirt", "rooted_dirt", "podzol", "mycelium",
			"mud", "gravel", "clay", "sand", "red_sand", "sandstone", "red_sandstone", "stone", "deepslate", "granite", "diorite",
			"andesite", "tuff", "calcite", "dripstone_block", "smooth_basalt", "basalt", "blackstone", "netherrack", "soul_sand",
			"soul_soil", "ancient_debris", "end_stone", "moss_block", "snow", "snow_block", "terracotta", "crimson_nylium", "warped_nylium");

	final Level level;
	final LocalPlayer player;
	/** Blocks this mod placed to climb, which it may remove again. */
	final Set<BlockPos> placed = new HashSet<>();
	/** Extra blocks the current task is allowed to break. */
	Predicate<BlockPos> extraBreakable = p -> false;
	/** Blocks the current task must never break. */
	Predicate<BlockPos> forbidden = p -> false;
	/** Digs through packed ice and puts things on it, as in an ice cave. Elsewhere it is mostly somebody's road. */
	boolean icy;
	/** Routes go around edges with lava beside them. */
	boolean wary;
	/** Blocks with water behind them may be broken too. Never those with lava. */
	boolean wet;
	/** Where routes may go. */
	Predicate<BlockPos> bounds = p -> true;
	/** Doors that may be opened to get through. */
	Predicate<BlockPos> doorway = p -> false;
	/** The shulker box this mod put down, which it may mine again. */
	BlockPos box;
	/** How far routes may drop in one go. More than 3 hurts. */
	int maxDrop = SAFE_DROP;
	/** Deeper drops don't hurt right now, so a route may use them like any other way. */
	boolean soft;
	/** Digs by its own packets, or null when that is switched off. */
	Digger digger;
	/** Places blocks without aiming, or null when that is switched off. */
	Mason mason;
	/** The player walks up a whole block without jumping. */
	boolean strides;
	/** Where a route must not climb by stacking blocks. */
	Predicate<BlockPos> noStack = p -> false;

	/** What a task may break, must not break, where it may go and how far it may drop. */
	record Rules(Predicate<BlockPos> breakable, Predicate<BlockPos> keep, Predicate<BlockPos> bounds, int maxDrop) {
		/** Natural ground only, wherever it is. */
		static final Rules ANYWHERE = new Rules(p -> false, p -> false, p -> true, SAFE_DROP);
	}

	Rules rules() {
		return new Rules(extraBreakable, forbidden, bounds, maxDrop);
	}

	void use(Rules rules) {
		extraBreakable = rules.breakable;
		forbidden = rules.keep;
		bounds = rules.bounds;
		maxDrop = rules.maxDrop;
		soft = false;
		noStack = p -> false;
	}

	Terrain(Level level, LocalPlayer player) {
		this.level = level;
		this.player = player;
	}

	/** Goes by what the world is like, because servers can have more than one Nether, with names of their own. */
	boolean nether() {
		return level.dimensionType().hasCeiling() && !level.dimensionType().hasSkyLight();
	}

	BlockState state(BlockPos pos) {
		return level.getBlockState(pos);
	}

	static String id(BlockState state) {
		return BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath();
	}

	boolean loaded(BlockPos pos) {
		return level.isLoaded(pos);
	}

	boolean liquid(BlockPos pos) {
		return !state(pos).getFluidState().isEmpty();
	}

	boolean lava(BlockPos pos) {
		return state(pos).getFluidState().is(FluidTags.LAVA);
	}

	/** One step or one knock to the side from here ends in lava, right there or after a fall. */
	boolean besideLava(BlockPos feet) {
		for (Direction side : Direction.Plane.HORIZONTAL) {
			if (fallsInLava(feet.relative(side))) {
				return true;
			}
		}
		return false;
	}

	/** Whatever is let go here ends up in lava. */
	boolean fallsInLava(BlockPos pos) {
		for (int fall = 0; fall < DEEP && passable(pos); fall++) {
			pos = pos.below();
		}
		return lava(pos);
	}

	boolean water(BlockPos pos) {
		BlockState state = state(pos);
		return state.getFluidState().is(FluidTags.WATER) && state.getCollisionShape(level, pos).isEmpty();
	}

	/** The player's body fits here without breaking anything. */
	boolean passable(BlockPos pos) {
		BlockState state = state(pos);
		if (state.isAir()) {
			return true;
		}
		if (!state.getFluidState().isEmpty() || HAZARDS.contains(id(state))) {
			return false;
		}
		VoxelShape shape = state.getCollisionShape(level, pos);
		return shape.isEmpty() || shape.max(Direction.Axis.Y) <= 0.2;
	}

	/** Nothing in there that the body would touch, that hurts, or that closes an elytra. */
	boolean free(BlockPos pos) {
		BlockState state = state(pos);
		if (state.isAir()) {
			return true;
		}
		if (!state.getFluidState().isEmpty() || state.is(BlockTags.CLIMBABLE) || HAZARDS.contains(id(state))) {
			return false;
		}
		return state.getCollisionShape(level, pos).isEmpty();
	}

	/** The body fits here in flight. */
	boolean airy(BlockPos feet) {
		return free(feet) && free(feet.above()) && !tall(feet.below()) && !hot(feet);
	}

	/** Two free blocks in flight on every side as well, and one more overhead. */
	boolean spacious(BlockPos feet) {
		if (!free(feet.above(2))) {
			return false;
		}
		for (Direction side : Direction.Plane.HORIZONTAL) {
			if (!free(feet.relative(side)) || !free(feet.above().relative(side))) {
				return false;
			}
		}
		return true;
	}

	/** Fences and walls reach up into the block above them. */
	private boolean tall(BlockPos pos) {
		BlockState state = state(pos);
		if (state.isAir()) {
			return false;
		}
		VoxelShape shape = state.getCollisionShape(level, pos);
		return !shape.isEmpty() && shape.max(Direction.Axis.Y) > 1;
	}

	private boolean hot(BlockPos feet) {
		if (lava(feet.below())) {
			return true;
		}
		for (Direction side : Direction.Plane.HORIZONTAL) {
			if (lava(feet.relative(side))) {
				return true;
			}
		}
		return false;
	}

	/** Somewhere to come down on that takes no harm from it. Farmland would turn to dirt, and what is being dug is about to go. */
	boolean lands(BlockPos feet) {
		BlockPos floor = feet.below();
		return passable(feet) && passable(feet.above()) && !hot(feet) && floor(floor) && !state(floor).is(Blocks.FARMLAND) && !state(floor).is(Blocks.SLIME_BLOCK)
				&& (digger == null || !digger.pending(floor));
	}

	/** Something to walk through, such as a rail or a torch, that still keeps a block from being placed here. */
	boolean occupied(BlockPos pos) {
		BlockState state = state(pos);
		boolean thickSnow = state.hasProperty(SnowLayerBlock.LAYERS) && state.getValue(SnowLayerBlock.LAYERS) > 1;
		return !state.isAir() && state.getFluidState().isEmpty() && (thickSnow || !state.canBeReplaced()) && !floor(pos);
	}

	/** The player can stand on top of this block. */
	boolean floor(BlockPos pos) {
		BlockState state = state(pos);
		if (state.isAir() || HAZARDS.contains(id(state))) {
			return false;
		}
		VoxelShape shape = state.getCollisionShape(level, pos);
		if (shape.isEmpty()) {
			return false;
		}
		double top = shape.max(Direction.Axis.Y);
		return top > 0.85 && top <= 1.0;
	}

	boolean natural(BlockState state) {
		if (state.is(BlockTags.LEAVES)) {
			return state.hasProperty(LeavesBlock.PERSISTENT) && !state.getValue(LeavesBlock.PERSISTENT);
		}
		return ground(state) || state.canBeReplaced() || state.is(BlockTags.FLOWERS) || icy && (state.is(Blocks.PACKED_ICE) || state.is(Blocks.ICE_CRYSTAL));
	}

	static boolean ground(BlockState state) {
		String id = id(state);
		return NATURAL.contains(id) || id.endsWith("_ore");
	}

	/** Dug with the tool that gets something out of it, or not at all. Ancient debris is ore in all but name. */
	static boolean ore(BlockState state) {
		String id = id(state);
		return id.endsWith("_ore") || id.equals("ancient_debris");
	}

	/** Only natural terrain with no water or lava behind it. Player-made blocks are never on this list. */
	boolean mayBreak(BlockPos pos) {
		BlockState state = state(pos);
		if (pos.equals(box)) {
			return state.is(BlockTags.SHULKER_BOXES);
		}
		if (state.isAir() || forbidden.test(pos) || state.hasBlockEntity() || state.getDestroySpeed(level, pos) < 0) {
			return false;
		}
		if (!state.getFluidState().isEmpty()) {
			// Water plants and waterlogged blocks. Only for tasks that deal with the water left behind.
			return !state.canBeReplaced() && extraBreakable.test(pos);
		}
		if (runsOut(pos.above()) || runsOut(pos.north()) || runsOut(pos.south()) || runsOut(pos.east()) || runsOut(pos.west())) {
			return false;
		}
		return natural(state) || placed.contains(pos) || extraBreakable.test(pos);
	}

	private boolean runsOut(BlockPos pos) {
		return wet ? lava(pos) : liquid(pos);
	}

	/** A plain solid block that is safe to click when placing another block against it. */
	boolean supports(BlockPos pos) {
		BlockState state = state(pos);
		return !state.hasBlockEntity() && state.isCollisionShapeFullBlock(level, pos)
				&& (natural(state) || Bag.scaffold(id(state)) || id(state).equals("bedrock"));
	}

	/** The block the player is standing in, allowing for standing on an edge. */
	BlockPos feet() {
		double y = player.getY() + 0.2;
		BlockPos middle = BlockPos.containing(player.getX(), y, player.getZ());
		if (standable(middle)) {
			return middle;
		}
		for (double dx = -0.3; dx <= 0.3; dx += 0.3) {
			for (double dz = -0.3; dz <= 0.3; dz += 0.3) {
				BlockPos edge = BlockPos.containing(player.getX() + dx, y, player.getZ() + dz);
				if (standable(edge)) {
					return edge;
				}
			}
		}
		return middle;
	}

	/** The player is standing on this block, or above it. */
	boolean underfoot(BlockPos pos) {
		AABB box = player.getBoundingBox();
		return pos.getY() < player.getY() && box.minX < pos.getX() + 1 && box.maxX > pos.getX()
				&& box.minZ < pos.getZ() + 1 && box.maxZ > pos.getZ();
	}

	/** Whether falling through this block would end on solid ground within a number of blocks. */
	boolean groundWithin(BlockPos pos, int drop) {
		for (int fall = 1; fall <= drop; fall++) {
			if (floor(pos.below(fall))) {
				return true;
			}
			if (!passable(pos.below(fall))) {
				return false;
			}
		}
		return false;
	}

	/** A deep drop, lava or something that burns right beside this place, or below its neighbours. */
	boolean risky(BlockPos pos) {
		for (BlockPos q : BlockPos.betweenClosed(pos.offset(-1, 0, -1), pos.offset(1, 0, 1))) {
			if (passable(q) ? !groundWithin(q, SAFE_DROP) : !floor(q) && !water(q)) {
				return true;
			}
		}
		return false;
	}

	/** The cheat for a longer reach is on. */
	boolean farHand() {
		return player.blockInteractionRange() > Tricks.HAND + 0.1;
	}

	/** How far away something may be for a route to end there. Less than the hand reaches, because it never stands exactly in the middle. */
	double planReach() {
		return player.blockInteractionRange() - 0.5;
	}

	/** Half of a door that a hand can open and that this mod may use. */
	boolean door(BlockPos pos) {
		return state(pos).getBlock() instanceof DoorBlock door && door.type().canOpenByHand() && doorway.test(pos);
	}

	boolean shut(BlockPos door) {
		return door(door) && !state(door).getValue(DoorBlock.OPEN);
	}

	/** Whether going this way leads through an open door, not into the side of it. */
	boolean through(BlockPos door, Direction way) {
		return state(door).getValue(DoorBlock.FACING).getAxis() == way.getAxis();
	}

	/** Walks on water. */
	boolean rides;

	/** Whether the player can go along on top of this, as long as there is room above it. */
	boolean carries(BlockPos pos) {
		return floor(pos) || rides && water(pos);
	}

	/** Nothing but water below. */
	boolean afloat(BlockPos feet) {
		return rides && !floor(feet.below()) && water(feet.below());
	}

	boolean standable(BlockPos pos) {
		return ((passable(pos) || door(pos)) && floor(pos.below())) || water(pos);
	}

	BlockHitResult clip(Vec3 from, Vec3 to) {
		BlockHitResult hit = level.clip(new ClipContext(from, to, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
		return hit.getType() == HitResult.Type.BLOCK ? hit : null;
	}

	/** What the crosshair is on right now, within normal reach. */
	BlockHitResult crosshair() {
		HitResult hit = player.pick(player.blockInteractionRange(), 1f, false);
		return hit instanceof BlockHitResult block && hit.getType() == HitResult.Type.BLOCK ? block : null;
	}

	/** A visible point on the block, or null when something is in the way or it is too far. */
	Vec3 aimAt(BlockPos pos, Direction wantedFace) {
		return aimAt(pos, wantedFace, 0);
	}

	/** skip: how many visible points to pass over, for when the first ones turned out not to work. */
	Vec3 aimAt(BlockPos pos, Direction wantedFace, int skip) {
		return aimFrom(player.getEyePosition(), pos, wantedFace, player.blockInteractionRange() - 0.05, skip);
	}

	Vec3 aimFrom(Vec3 eye, BlockPos pos, Direction wantedFace, double range, int skip) {
		VoxelShape shape = state(pos).getShape(level, pos);
		if (shape.isEmpty()) {
			return null;
		}
		AABB box = shape.bounds().move(pos);
		if (wantedFace == null) {
			Vec3 center = box.getCenter();
			if (sees(eye, center, pos, null, range) && skip-- <= 0) {
				return center;
			}
		}
		for (Direction face : Direction.values()) {
			if (wantedFace != null && face != wantedFace) {
				continue;
			}
			for (double u : new double[] {0.5, 0.2, 0.8}) {
				for (double v : new double[] {0.5, 0.2, 0.8}) {
					Vec3 point = facePoint(box, face, u, v);
					if (sees(eye, point, pos, wantedFace, range) && skip-- <= 0) {
						return point;
					}
				}
			}
		}
		return null;
	}

	private boolean sees(Vec3 eye, Vec3 point, BlockPos pos, Direction face, double range) {
		Vec3 dir = point.subtract(eye);
		double length = dir.length();
		if (length > range || length < 1.0e-4) {
			return false;
		}
		BlockHitResult hit = clip(eye, eye.add(dir.scale((length + 0.1) / length)));
		return hit != null && hit.getBlockPos().equals(pos) && (face == null || hit.getDirection() == face);
	}

	private static Vec3 facePoint(AABB b, Direction face, double u, double v) {
		double x = b.minX + (b.maxX - b.minX) * u;
		double z = b.minZ + (b.maxZ - b.minZ) * v;
		double yu = b.minY + (b.maxY - b.minY) * u;
		return switch (face) {
			case UP -> new Vec3(x, b.maxY, z);
			case DOWN -> new Vec3(x, b.minY, z);
			case NORTH -> new Vec3(b.minX + (b.maxX - b.minX) * v, yu, b.minZ);
			case SOUTH -> new Vec3(b.minX + (b.maxX - b.minX) * v, yu, b.maxZ);
			case WEST -> new Vec3(b.minX, yu, z);
			case EAST -> new Vec3(b.maxX, yu, z);
		};
	}
}
