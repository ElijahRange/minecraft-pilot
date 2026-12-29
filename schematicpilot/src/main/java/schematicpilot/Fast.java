package schematicpilot;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.ambient.Bat;
import net.minecraft.world.level.block.BaseRailBlock;
import net.minecraft.world.level.block.MultifaceBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Places blocks without turning towards them, several in one tick. The server checks how far away a block is and whether
 * it fits, but not whether the player could see the spot, and not whether there is anything to click against. So blocks
 * can also go up in mid-air, and nothing has to be held up while building.
 */
final class Fast {
	/** How to click so that a block comes out the right way round. */
	private record Aim(Direction side, double u, double v, float yaw, float pitch, boolean against) { }

	/** How many blocks go down in one tick. */
	final int perTick;
	/** The server allows an extra block on top of the usual 4.5. Part of it is left, in case it sees the player elsewhere. */
	private final double reach;
	private final double planReach;
	private static final int MAX_REFUSED = 2;
	private static final double[] ONE = {0.44};
	private static final double[] POINTS = {0.44, 0.2, 0.8};
	private static final float[] YAWS = {0, 90, 180, -90};
	private static final float[] PITCHES = {20, 85, -85};

	private final Minecraft mc;
	private final LocalPlayer player;
	private final Terrain terrain;
	private final Placer placer;
	/** What worked before for a block, which nearly always works again. */
	private final Map<BlockState, Aim> known = new HashMap<>();
	private final Map<BlockPos, Integer> refused = new HashMap<>();
	/** For things on a wall: the side they hang on, or null when it takes a look to get them right. */
	private final Map<BlockState, Direction> hangs = new HashMap<>();
	private boolean turned;

	Fast(Minecraft mc, Terrain terrain, Placer placer, boolean far) {
		this.perTick = far ? 8 : 4;
		this.reach = far ? 5.2 : 4.8;
		this.planReach = far ? 4.8 : 4.3;
		this.mc = mc;
		this.player = terrain.player;
		this.terrain = terrain;
		this.placer = placer;
	}

	/** Buckets and blocks that nothing worked for are left to the ordinary way. */
	boolean handles(Placer.Job job) {
		return !job.bucket() && job.goal() != null && refused.getOrDefault(job.cell(), 0) < MAX_REFUSED && (!byView(job.goal()) || hanging(job) != null);
	}

	/** What only needs a click once it stands, such as a trapdoor that has to be open. */
	boolean taps(Placer.Job job) {
		return refused.getOrDefault(job.cell(), 0) < MAX_REFUSED;
	}

	private static final int STALE = 100;
	private record Tap(int tick, BlockState before) { }
	/** The last click on each block that has not shown yet. */
	private final Map<BlockPos, Tap> taps = new HashMap<>();

	/**
	 * Clicks a block that is there already with what is held. With a trapdoor that shows at once, with a lever or a log
	 * only when the server has answered, and a second click before that would switch the lever off again.
	 *
	 * @return whether it has changed, or null when it has not clicked
	 */
	Boolean tap(Placer.Job job, int wait, boolean sneak) {
		BlockState before = terrain.state(job.cell());
		Tap last = taps.remove(job.cell());
		int ago = last == null || !last.before.equals(before) ? STALE + wait : player.tickCount - last.tick;
		if (ago >= 0 && ago < wait) {
			taps.put(job.cell(), last);
			return null;
		}
		if (ago >= 0 && ago < STALE + wait) {
			refuse(job.cell());
			return null;
		}
		if (player.isSecondaryUseActive() != sneak) {
			return null;
		}
		mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, new BlockHitResult(Vec3.atCenterOf(job.cell()), Direction.UP, job.cell(), false));
		if (!terrain.state(job.cell()).equals(before)) {
			Pilot.debug("tapped " + Terrain.id(before) + " at " + job.cell().toShortString());
			return true;
		}
		taps.put(job.cell(), new Tap(player.tickCount, before));
		return false;
	}

	void refuse(BlockPos pos) {
		refused.merge(pos, 1, Integer::sum);
	}

	/**
	 * Faces the way the head points. The server only moves the head along once a tick, so turning and clicking at once
	 * comes out wrong there.
	 */
	private static boolean byView(BlockState goal) {
		String id = Terrain.id(goal);
		return goal.hasProperty(BlockStateProperties.FACING) || goal.hasProperty(BlockStateProperties.ORIENTATION) || goal.hasProperty(BlockStateProperties.ATTACH_FACE)
				|| goal.hasProperty(BlockStateProperties.BELL_ATTACHMENT) || goal.getBlock() instanceof MultifaceBlock || id.contains("wall_") || id.equals("ladder")
				|| id.equals("vine") || id.equals("cocoa") || id.equals("tripwire_hook") || id.equals("shelf_mushroom");
	}

	/**
	 * A button or a sign on a wall goes by the view only when nothing was clicked. With a click on the wall itself that
	 * wall comes first, wherever the player looks. Returns null while there is no such wall.
	 */
	private Aim hanging(Placer.Job job) {
		if (!hangs.containsKey(job.goal())) {
			for (Direction side : Direction.values()) {
				Aim aim = wall(job, side);
				if (aim == null) {
					continue;
				}
				boolean always = true;
				for (float yaw : YAWS) {
					for (float pitch : PITCHES) {
						always &= placer.works(job, hit(job, aim), yaw, pitch, false);
					}
				}
				if (always) {
					hangs.put(job.goal(), side);
					return aim;
				}
			}
			return null;
		}
		Aim aim = wall(job, hangs.get(job.goal()));
		return aim != null && placer.works(job, hit(job, aim), player.getYRot(), player.getXRot(), player.isSecondaryUseActive()) ? aim : null;
	}

	/** The block this one is clicked onto, or null. */
	BlockPos onto(Placer.Job job) {
		Direction side = byView(job.goal()) ? hangs.get(job.goal()) : null;
		return side == null ? null : job.cell().relative(side);
	}

	private Aim wall(Placer.Job job, Direction side) {
		BlockPos wall = job.cell().relative(side);
		BlockState state = terrain.state(wall);
		return !state.isCollisionShapeFullBlock(terrain.level, wall) || state.canBeReplaced() || Placer.reacts(state) ? null : new Aim(side, 0.5, 0.5, 0, 0, true);
	}

	boolean reaches(Vec3 feet, Placer.Job job, boolean planning) {
		Vec3 eye = feet.add(0, placer.eyeHeight(!planning && player.isShiftKeyDown()), 0);
		double most = planning ? planReach : reach;
		// The server measures to the block that is clicked.
		BlockPos onto = onto(job);
		return new AABB(onto == null ? job.cell() : onto).distanceToSqr(eye) < most * most && !placer.blocked(feet, job, planning ? 0.15 : 0);
	}

	private static final int MAX_SHOO = 80;
	private static final int HIT_AGAIN = 12;
	private final Map<BlockPos, Integer> shooed = new HashMap<>();
	private int hitAt = -HIT_AGAIN;
	private int shooing = -1;

	/** A bat that hangs where a block goes stays there for good, and nothing can be placed. It takes off when it is hit. */
	private boolean shoo(BlockPos cell) {
		Bat bat = terrain.level.getEntitiesOfClass(Bat.class, new AABB(cell), Bat::isAlive).stream().findFirst().orElse(null);
		if (bat == null || shooed.merge(cell, 1, Integer::sum) > MAX_SHOO) {
			return false;
		}
		shooing = player.tickCount;
		// With mending tools on it hits nothing but monsters, and waits until the bat has had enough of the company.
		if (!Mending.on() && bat.isResting() && player.tickCount - hitAt >= HIT_AGAIN) {
			hitAt = player.tickCount;
			mc.gameMode.attack(player, bat);
			Pilot.debug("shoos a bat away from " + cell.toShortString());
		}
		return true;
	}

	/** Something is about to make room, so it is worth waiting here. */
	boolean shooing() {
		return shooing == player.tickCount;
	}

	/** Places what is held. Returns whether the block is there now, as far as this side knows. */
	boolean place(Placer.Job job) {
		if (shoo(job.cell())) {
			return false;
		}
		BlockState before = terrain.state(job.cell());
		Aim aim = aim(job);
		if (aim != null) {
			click(job, aim);
			BlockState now = terrain.state(job.cell());
			if (!now.equals(before) && Rules.sameBlock(now, job.goal())) {
				known.put(job.goal(), aim);
				Pilot.debug("fast " + Terrain.id(job.goal()) + " at " + job.cell().toShortString() + " side " + aim.side + ", slot " + player.getInventory().getSelectedSlot());
				return true;
			}
		}
		Pilot.debug("fast placing failed at " + job.cell().toShortString() + " for " + job.goal() + (aim == null ? ", no way to click" : ", got " + terrain.state(job.cell())));
		refused.merge(job.cell(), 1, Integer::sum);
		return false;
	}

	private static java.lang.reflect.Method predictions;
	private static java.lang.reflect.Field unanswered;

	/** Whether the server has not said yet what became of a click at this position. Until then only this side believes in what stands there. */
	boolean pending(BlockPos pos) {
		try {
			if (unanswered == null) {
				predictions = net.minecraft.client.multiplayer.ClientLevel.class.getDeclaredMethod("getBlockStatePredictionHandler");
				predictions.setAccessible(true);
				var field = net.minecraft.client.multiplayer.prediction.BlockStatePredictionHandler.class.getDeclaredField("serverVerifiedStates");
				field.setAccessible(true);
				unanswered = field;
			}
			return ((it.unimi.dsi.fastutil.longs.Long2ObjectMap<?>) unanswered.get(predictions.invoke(mc.level))).containsKey(pos.asLong());
		} catch (ReflectiveOperationException | RuntimeException e) {
			// Then it goes by the ping alone, as before.
			return false;
		}
	}

	/** Gives everything another try, because things have changed. */
	void forget() {
		refused.clear();
		taps.clear();
		shooed.clear();
	}

	private Aim aim(Placer.Job job) {
		if (byView(job.goal())) {
			return hanging(job);
		}
		Aim before = known.get(job.goal());
		if (before != null && !turns(job.goal())) {
			// The view is not changed for these, but a torch still goes by it to choose between the floor and a wall.
			before = new Aim(before.side, before.u, before.v, player.getYRot(), player.getXRot(), false);
		}
		if (before != null && works(job, before)) {
			return before;
		}
		boolean detailed = turns(job.goal());
		float[] yaws = !detailed ? new float[] {player.getYRot()} : Rules.value(job.goal(), "rotation") != null ? sixteen() : YAWS;
		float[] pitches = detailed ? PITCHES : new float[] {player.getXRot()};
		double[] points = detailed ? POINTS : ONE;
		for (Direction side : List.of(Direction.DOWN, Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST, Direction.UP)) {
			for (float yaw : yaws) {
				for (float pitch : pitches) {
					for (double u : points) {
						for (double v : points) {
							Aim aim = new Aim(side, u, v, yaw, pitch, false);
							if (works(job, aim)) {
								return aim;
							}
						}
					}
				}
			}
		}
		return null;
	}

	/** Whether it matters where the player looks. */
	private static boolean turns(BlockState goal) {
		return Rules.directional(goal) || goal.getBlock() instanceof BaseRailBlock;
	}

	/** Signs, banners and heads can stand at sixteen angles. */
	private static float[] sixteen() {
		float[] yaws = new float[16];
		for (int i = 0; i < yaws.length; i++) {
			yaws[i] = i * 22.5f - 180;
		}
		return yaws;
	}

	/** The walker may be sneaking along an edge meanwhile, and then chests and hanging signs come out differently. */
	private boolean works(Placer.Job job, Aim aim) {
		return placer.works(job, hit(job, aim), aim.yaw, aim.pitch, player.isSecondaryUseActive());
	}

	/** A click on the empty position itself, on the side where a neighbour would be. Or on that neighbour. */
	private static BlockHitResult hit(Placer.Job job, Aim aim) {
		return new BlockHitResult(Terrain.facePoint(new AABB(job.cell()), aim.side, aim.u, aim.v), aim.side.getOpposite(), aim.against ? job.cell().relative(aim.side) : job.cell(), false);
	}

	private void click(Placer.Job job, Aim aim) {
		float yaw = player.getYRot();
		float pitch = player.getXRot();
		if (turns(job.goal()) && !aim.against) {
			// The server works out which way the block faces from where it thinks the player looks.
			look(aim.yaw, aim.pitch);
			turned = true;
			player.setYRot(aim.yaw);
			player.setXRot(aim.pitch);
		}
		if (Placer.reacts(job.goal())) {
			// It may stand there already, for the server.
			Pilot.leans(mc.level.getGameTime());
		}
		try {
			mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit(job, aim));
		} finally {
			player.setYRot(yaw);
			player.setXRot(pitch);
		}
	}

	/** Tells the server where the player really looks, once a round of placing is over. */
	void finish() {
		if (turned) {
			turned = false;
			look(player.getYRot(), player.getXRot());
		}
	}

	private void look(float yaw, float pitch) {
		player.connection.send(new ServerboundMovePlayerPacket.Rot(yaw, pitch, player.onGround(), player.horizontalCollision));
	}
}
