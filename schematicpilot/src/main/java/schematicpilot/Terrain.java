package schematicpilot;

import java.util.HashMap;
import java.util.Map;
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
import net.minecraft.world.level.block.BasePressurePlateBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.ScaffoldingBlock;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.TripWireBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;

/** Answers questions about the world: what can be walked through, stood on, or safely dug. */
final class Terrain {
	static final int SAFE_DROP = 3;
	/** Without fall damage. Not more, because there has to be a way back up as well. */
	private static final int SOFT_DROP = 12;
	private static final int FAR_UP = 10000;
	private static final Set<String> HAZARDS = Set.of("fire", "soul_fire", "cactus", "sweet_berry_bush", "wither_rose",
			"magma_block", "campfire", "soul_campfire", "powder_snow", "cobweb", "nether_portal", "end_portal", "pointed_dripstone",
			"lava_cauldron", "turtle_egg");
	private static final Set<String> NATURAL = Set.of("grass_block", "dirt", "coarse_dirt", "rooted_dirt", "podzol", "mycelium",
			"mud", "gravel", "clay", "sand", "red_sand", "sandstone", "red_sandstone", "stone", "deepslate", "granite", "diorite",
			"andesite", "tuff", "calcite", "dripstone_block", "smooth_basalt", "basalt", "blackstone", "netherrack", "soul_sand",
			"soul_soil", "end_stone", "moss_block", "snow", "snow_block", "terracotta", "crimson_nylium", "warped_nylium");

	final Level level;
	final LocalPlayer player;
	/** Blocks this mod placed to climb, which it may remove again. */
	final Set<BlockPos> placed = new java.util.LinkedHashSet<>();
	/** Climbing blocks that were just taken out, as far as this side knows, and when. */
	private final Map<BlockPos, Integer> gone = new HashMap<>();
	/** With lag the server puts a block back that it does not take for dug out yet. */
	private static final int COMES_BACK = 100;
	/** What the build wants here is nothing to climb on. */
	Predicate<BlockPos> wanted = p -> false;
	/** Extra blocks the current task is allowed to break. */
	Predicate<BlockPos> extraBreakable = p -> false;
	/** Blocks the current task must never break. */
	Predicate<BlockPos> forbidden = p -> false;
	/** Where routes may go. */
	Predicate<BlockPos> bounds = p -> true;
	/** Costs added for putting a climbing block here, for places that are meant to hold something else. */
	java.util.function.ToDoubleFunction<BlockPos> placeCost = p -> 0;
	/** Costs added for digging a block out, for what has to be put back afterwards. */
	java.util.function.ToDoubleFunction<BlockPos> digCost = p -> 0;
	/** Blocks that may be broken even with water beside them. */
	Predicate<BlockPos> wetBreakable = p -> false;
	/** Routes may step from the bank straight into water. */
	boolean wade;
	/** Blocks with an inventory or other contents that this mod put down itself. */
	Predicate<BlockPos> ownContainer = p -> false;
	/** Where no climbing blocks may be put. */
	Predicate<BlockPos> noClimbing = p -> false;
	/** Doors and gates that may be opened. */
	Predicate<BlockPos> doorway = p -> false;
	/** How far routes may drop in one go. More than 3 hurts. */
	int maxDrop = SAFE_DROP;
	/** The one shulker box that may be dug out right now, full as it is. */
	BlockPos ownBox;
	/** Falling does no harm, so routes may jump down. */
	boolean soft;
	/** The ground at the building site. From high up on the build the whole way down there is fine. */
	int ground = FAR_UP;
	/** Far from anybody's home, where whatever the land is made of counts as such. */
	boolean abroad;
	/** There is something about that goes off, so nothing may be stepped on that sends a signal. */
	boolean armed;

	Terrain(Level level, LocalPlayer player) {
		this.level = level;
		this.player = player;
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

	boolean water(BlockPos pos) {
		BlockState state = state(pos);
		return state.getFluidState().is(FluidTags.WATER) && state.getCollisionShape(level, pos).isEmpty();
	}

	/** A climbing block is no longer there. */
	void gone(BlockPos pos) {
		if (placed.remove(pos)) {
			gone.put(pos.immutable(), player.tickCount);
		}
	}

	/** Forgotten too early, a climbing block that is back would look like somebody else's and stay there for good. */
	void comeBack() {
		gone.entrySet().removeIf(e -> {
			BlockPos pos = e.getKey();
			boolean back = loaded(pos) && !passable(pos) && Bag.scaffold(id(state(pos))) && !wanted.test(pos);
			if (back && placed.add(pos)) {
				Pilot.debug("came back: " + id(state(pos)) + " at " + pos.toShortString());
			}
			return back || player.tickCount - e.getValue() > COMES_BACK;
		});
	}

	/** What stands around a place that no route leads away from. */
	String around(BlockPos pos) {
		StringBuilder text = new StringBuilder("from below ");
		for (int y = -1; y <= 3; y++) {
			text.append(y > -1 ? ", " : "").append(id(state(pos.above(y))));
		}
		for (Direction side : Direction.Plane.HORIZONTAL) {
			text.append("; ").append(side.getName());
			for (int y = 0; y <= 2; y++) {
				text.append(y > 0 ? ", " : " ").append(id(state(pos.relative(side).above(y))));
			}
		}
		return text.toString();
	}

	/** The first free height over everything in this column. */
	int top(BlockPos pos) {
		return level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING, pos.getX(), pos.getZ());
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
		if (ladder(pos)) {
			return true;
		}
		if (armed && (state.getBlock() instanceof BasePressurePlateBlock || state.getBlock() instanceof TripWireBlock)) {
			return false;
		}
		VoxelShape shape = state.getCollisionShape(level, pos);
		return shape.isEmpty() || shape.max(Direction.Axis.Y) <= 0.2;
	}

	/** Room for the head. A closed trapdoor is no obstacle where the feet go, but it is up there. */
	boolean headroom(BlockPos pos) {
		return passable(pos) && (ladder(pos) || state(pos).getCollisionShape(level, pos).isEmpty());
	}

	/** Nothing in there that the body would touch, that hurts, or that closes an elytra. */
	boolean free(BlockPos pos) {
		BlockState state = state(pos);
		if (state.isAir()) {
			return true;
		}
		if (!state.getFluidState().isEmpty() || state.is(BlockTags.CLIMBABLE) || HAZARDS.contains(id(state))
				|| armed && (state.getBlock() instanceof BasePressurePlateBlock || state.getBlock() instanceof TripWireBlock)) {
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
		if (state(feet.below()).getFluidState().is(FluidTags.LAVA)) {
			return true;
		}
		for (Direction side : Direction.Plane.HORIZONTAL) {
			if (state(feet.relative(side)).getFluidState().is(FluidTags.LAVA)) {
				return true;
			}
		}
		return false;
	}

	/** Somewhere to come down on that takes no harm from it. Farmland would turn to dirt. */
	boolean lands(BlockPos feet) {
		if (!headroom(feet.above()) || hot(feet)) {
			return false;
		}
		if (step(feet)) {
			return headroom(feet.above(2));
		}
		return passable(feet) && !ladder(feet) && floor(feet.below()) && !state(feet.below()).is(Blocks.FARMLAND) && !state(feet.below()).is(Blocks.SLIME_BLOCK);
	}
	/** More than one layer of snow. The game does not let a block take its place like it does with thin snow or grass. */
	boolean deepSnow(BlockPos pos) {
		BlockState state = state(pos);
		return state.is(Blocks.SNOW) && state.getValue(SnowLayerBlock.LAYERS) > 1;
	}

	/** A block can be put here without digging. */
	boolean yields(BlockPos pos) {
		return state(pos).canBeReplaced() && !deepSnow(pos);
	}

	/** A ladder or vine. The body fits in front of it, and it can be climbed. */
	boolean ladder(BlockPos pos) {
		BlockState state = state(pos);
		return state.is(BlockTags.CLIMBABLE) && !(state.getBlock() instanceof ScaffoldingBlock) && state.getFluidState().isEmpty();
	}

	/** On honey. Nobody jumps high enough from that to get onto a block, or to put one under their feet. */
	boolean sticky(BlockPos feet) {
		return state(feet.below()).getBlock().getJumpFactor() < 1;
	}

	/** On a ladder with nothing to stand on, which is fine on the way but no place to stay. */
	boolean hanging(BlockPos pos) {
		return ladder(pos) && !floor(pos.below());
	}

	/** A door or gate that a hand can open and that this mod may go through. */
	boolean door(BlockPos pos) {
		BlockState state = state(pos);
		return (state.getBlock() instanceof FenceGateBlock || state.getBlock() instanceof DoorBlock door && door.type().canOpenByHand()) && doorway.test(pos);
	}

	/** Whether a door has to be clicked before walking through it in this direction. */
	boolean shut(BlockPos pos, Direction.Axis way) {
		BlockState state = state(pos);
		return door(pos) && state.getValue(BlockStateProperties.OPEN) != (state.getValue(BlockStateProperties.HORIZONTAL_FACING).getAxis() == way);
	}

	/** The player can stand on top of this block. */
	boolean floor(BlockPos pos) {
		BlockState state = state(pos);
		// Sneaking on scaffolding means sinking into it.
		if (state.isAir() || HAZARDS.contains(id(state)) || state.getBlock() instanceof ScaffoldingBlock) {
			return false;
		}
		VoxelShape shape = state.getCollisionShape(level, pos);
		if (shape.isEmpty()) {
			return false;
		}
		double top = shape.max(Direction.Axis.Y);
		AABB box = shape.bounds();
		return top > 0.85 && top <= 1.0 && box.getXsize() >= 0.5 && box.getZsize() >= 0.5;
	}

	/** A slab, bed or similar that can be walked onto without jumping. The player then stands inside this position. */
	boolean step(BlockPos pos) {
		BlockState state = state(pos);
		if (state.isAir() || !state.getFluidState().isEmpty() || HAZARDS.contains(id(state))) {
			return false;
		}
		VoxelShape shape = state.getCollisionShape(level, pos);
		if (shape.isEmpty()) {
			return false;
		}
		double top = shape.max(Direction.Axis.Y);
		return top > 0.2 && top <= 0.6 && shape.bounds().getXsize() >= 0.5 && shape.bounds().getZsize() >= 0.5;
	}

	/** The height of the player's feet when standing in this position. */
	double standY(BlockPos pos) {
		return pos.getY() + (step(pos) ? state(pos).getCollisionShape(level, pos).max(Direction.Axis.Y) : 0);
	}

	boolean natural(BlockState state) {
		if (state.is(BlockTags.LEAVES)) {
			return state.hasProperty(LeavesBlock.PERSISTENT) && !state.getValue(LeavesBlock.PERSISTENT);
		}
		String id = id(state);
		return NATURAL.contains(id) || id.endsWith("_ore") || state.canBeReplaced() || state.is(BlockTags.FLOWERS) || abroad && !state.is(BlockTags.LOGS) && Sources.natural(level, id);
	}

	/** Something else than the player, such as an animal that fell into the same hole. */
	boolean shared(BlockPos pos) {
		return !level.getEntities(player, new AABB(pos), e -> e.blocksBuilding && !e.isSpectator()).isEmpty();
	}

	/** Only natural terrain with no water or lava behind it. Player-made blocks are never on this list. */
	boolean mayBreak(BlockPos pos) {
		BlockState state = state(pos);
		if (state.isAir() || forbidden.test(pos) || state.getDestroySpeed(level, pos) < 0) {
			return false;
		}
		if (state.hasBlockEntity() && !placed.contains(pos) && !ownContainer.test(pos)) {
			return false;
		}
		if (BoxTask.box(state) && !pos.equals(ownBox) && !ownContainer.test(pos)) {
			return false;
		}
		if (!state.getFluidState().isEmpty()) {
			// Water plants and waterlogged blocks. Only for tasks that deal with the water left behind.
			return !state.canBeReplaced() && extraBreakable.test(pos);
		}
		for (Direction side : Direction.values()) {
			// Also beside a slab or fence with water in it.
			if (side != Direction.DOWN && liquid(pos.relative(side)) && !(state(pos.relative(side)).getFluidState().is(FluidTags.WATER) && wetBreakable.test(pos))) {
				return false;
			}
		}
		return natural(state) || placed.contains(pos) || extraBreakable.test(pos);
	}

	/** A full block whose side another block can be placed against without opening anything. */
	boolean anchor(BlockPos pos) {
		BlockState state = state(pos);
		return state.isCollisionShapeFullBlock(level, pos) && !Placer.reacts(state);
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

	/** On top of a chest, which would not open any more with a block there. */
	boolean lid(BlockPos pos) {
		return ChestTask.holds(state(pos.below()));
	}

	/** The player is standing on this block, or above it. */
	boolean underfoot(BlockPos pos) {
		AABB box = player.getBoundingBox();
		return pos.getY() < player.getY() && box.minX < pos.getX() + 1 && box.maxX > pos.getX()
				&& box.minZ < pos.getZ() + 1 && box.maxZ > pos.getZ();
	}

	/** The player would fall if this was gone. Ground that stays in between holds as well. */
	boolean holds(BlockPos pos) {
		if (!underfoot(pos)) {
			return false;
		}
		for (BlockPos above = pos.above(); above.getY() < player.getY(); above = above.above()) {
			if (floor(above) && !(state(above).getBlock() instanceof net.minecraft.world.level.block.FallingBlock)) {
				return false;
			}
		}
		return true;
	}

	/** How far a fall from here may be without getting hurt. */
	int safeDrop(BlockPos from) {
		return soft ? Math.max(SOFT_DROP, from.getY() - ground + SAFE_DROP) : SAFE_DROP;
	}

	/** How far a route may drop from here. */
	int drop(BlockPos from) {
		return Math.max(maxDrop, safeDrop(from));
	}

	/** Whether falling through this block would end on solid ground within a number of blocks. */
	boolean groundWithin(BlockPos pos, int drop) {
		for (int fall = 1; fall <= drop; fall++) {
			if (floor(pos.below(fall)) || step(pos.below(fall))) {
				return true;
			}
			if (!passable(pos.below(fall))) {
				return false;
			}
		}
		return false;
	}

	/** Blocks that will be gone by the time it gets there, because it digs them on the way. */
	java.util.function.Predicate<BlockPos> fleeting = p -> false;

	/** Walks on water. */
	boolean rides;
	/** Has something to fly with. */
	java.util.function.BooleanSupplier flies = () -> false;

	/** Whether the player can go along on top of this, as long as there is room above it. */
	boolean carries(BlockPos pos) {
		return floor(pos) || rides && water(pos);
	}

	/** Nothing but water below. */
	boolean afloat(BlockPos feet) {
		return rides && !floor(feet.below()) && water(feet.below());
	}

	/** Under a roof or the ground, with more than a little over it. */
	boolean covered(BlockPos pos) {
		return level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, pos.getX(), pos.getZ()) > pos.getY() + 2;
	}

	boolean standable(BlockPos pos) {
		return ((passable(pos) || door(pos)) && floor(pos.below())) || water(pos) || step(pos);
	}

	BlockHitResult clip(Vec3 from, Vec3 to) {
		BlockHitResult hit = level.clip(new ClipContext(from, to, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
		return hit.getType() == HitResult.Type.BLOCK ? hit : null;
	}

	/** The cheat for a longer reach is on. */
	boolean farHand() {
		return player.blockInteractionRange() > Tricks.HAND + 0.1;
	}

	/** How far away something may be for a route to end there. Less than the hand reaches, because it never stands exactly in the middle. */
	double planReach() {
		return player.blockInteractionRange() - 0.5;
	}

	/** The server aims buckets and lily pads by itself, and only as far as an ordinary hand reaches. */
	double ownReach() {
		return Math.min(player.blockInteractionRange(), Tricks.HAND);
	}

	/** What a look from one point to another meets first when still water counts as well. */
	BlockHitResult surface(Vec3 from, Vec3 to) {
		BlockHitResult hit = level.clip(new ClipContext(from, to, ClipContext.Block.OUTLINE, ClipContext.Fluid.SOURCE_ONLY, player));
		return hit.getType() == HitResult.Type.BLOCK ? hit : null;
	}

	BlockHitResult waterline() {
		Vec3 eye = player.getEyePosition();
		return surface(eye, eye.add(player.getViewVector(1f).scale(ownReach())));
	}

	/** What the crosshair is on right now, within normal reach. */
	BlockHitResult crosshair() {
		HitResult hit = player.pick(player.blockInteractionRange(), 1f, false);
		return hit instanceof BlockHitResult block && hit.getType() == HitResult.Type.BLOCK ? block : null;
	}

	/** The same for something that is used on the water itself. */
	BlockHitResult waterCrosshair() {
		HitResult hit = player.pick(ownReach(), 1f, true);
		return hit instanceof BlockHitResult block && hit.getType() == HitResult.Type.BLOCK ? block : null;
	}

	BlockHitResult lookAtWater(Vec3 eye, Vec3 point) {
		Vec3 past = eye.add(point.subtract(eye).scale(1.05));
		BlockHitResult hit = level.clip(new ClipContext(eye, past, ClipContext.Block.OUTLINE, ClipContext.Fluid.SOURCE_ONLY, player));
		return hit.getType() == HitResult.Type.BLOCK ? hit : null;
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
		return look(eye, point, pos, face, range) != null;
	}

	/** What the crosshair would be on when looking at a point, or null when that is not the wanted block and face. */
	BlockHitResult look(Vec3 eye, Vec3 point, BlockPos pos, Direction face, double range) {
		Vec3 dir = point.subtract(eye);
		double length = dir.length();
		if (length > range || length < 1.0e-4) {
			return null;
		}
		BlockHitResult hit = clip(eye, eye.add(dir.scale((length + 0.1) / length)));
		return hit != null && hit.getBlockPos().equals(pos) && (face == null || hit.getDirection() == face) ? hit : null;
	}

	static Vec3 facePoint(AABB b, Direction face, double u, double v) {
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
