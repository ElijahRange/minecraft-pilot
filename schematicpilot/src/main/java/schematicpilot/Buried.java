package schematicpilot;

import java.util.HashMap;
import java.util.Map;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket.Action;
import net.minecraft.world.entity.item.FallingBlockEntity;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Gets the player out when the head is stuck in a block, mostly gravel or sand that came down. That hurts twice a second
 * whatever armour is worn, so it goes before everything else. Digging the gravel away only makes room for more of it, so this
 * takes the quickest way out, and that is often to the side. The game itself pushes the player out once there is room.
 */
final class Buried {
	/** Tests switch it off to see what happens without. */
	static boolean on = true;
	private static final int NEVER = 100000;
	/** For blocks that belong to somebody. Better than dying. */
	private static final int LAST_RESORT = 1000;
	/** How long a block of gravel takes to come down after the one below it, and a step to the side. */
	private static final int LANDS = 9;
	private static final int STEP = 8;
	/** Sticks with a way unless another one is this much quicker. */
	private static final int KEEP = 6;
	/** With the head free it goes on for so long, as long as more is coming down or the body is still stuck. */
	private static final int AFTER = 60;
	/** The same when nothing is on its way down yet. */
	private static final int SOON = 20;
	/** With only the feet in gravel for so long, the game is not going to push the player out. */
	private static final int SUNK = 15;
	/** So long without getting one more block out of the way, and it is not getting anywhere. */
	private static final int TOO_LONG = 100;
	/** Two more hits and it would be over. */
	private static final float LAST_HEALTH = 3;
	private static final double DONE = 0.7;
	/** Until the server knows what is in hand. */
	private static final int TOOL_TICKS = 2;
	/** How long to wait for the server before asking again. */
	private static final int PATIENCE = 30;
	/** Goes on to the next block only after saying so many times that this one is done. */
	private static final int SAY_AGAIN = 2;
	/** After so long it tells of a start again, in case the server didn't take the first one. */
	private static final int ANEW = 60;

	private final Minecraft mc;
	private final Terrain terrain;
	private final LocalPlayer player;
	private final Bag bag;
	private final Controls controls;
	private final double done;
	private int ticks;
	private int free;
	private int sunk;
	/** When the last block went. */
	private int progress;
	private float before;
	private Direction way;
	private boolean chosen;
	/** The block the server was last told of a start on, and when. */
	private BlockPos begun;
	private int since;
	private int needs;
	private int slot = -1;
	private int slotSince;
	/** What the server has been told is done, and when. */
	private final Map<BlockPos, Integer> told = new HashMap<>();

	Buried(Minecraft mc, Terrain terrain, Bag bag, Controls controls, Tricks tricks) {
		this.mc = mc;
		this.terrain = terrain;
		this.player = terrain.player;
		this.bag = bag;
		this.controls = controls;
		this.done = tricks.on(Tricks.Kind.DIG) ? DONE : 1;
	}

	boolean stuck() {
		return on && player.isInWall();
	}

	/** Every tick. Gravel around the feet does not hurt, but no route leads out of it. */
	void watch() {
		sunk = on && loose(feet()) > 0 && bodyStuck() ? sunk + 1 : 0;
	}

	/** Between two blocks of gravel the head is free for a moment, but that is not the end of it. */
	boolean busy() {
		return stuck() || ticks > 0 || sunk > SUNK;
	}

	/** Busy getting out, and likely to make it. Stopping now would leave the player in there. */
	boolean hopeful() {
		return busy() && ticks - progress < TOO_LONG && player.getHealth() > LAST_HEALTH;
	}

	/** Returns true while it needs the hands. */
	boolean tick() {
		boolean stuck = stuck();
		if (stuck) {
			free = 0;
		} else if (ticks == 0 && sunk == 0 || ++free > (sunk > 0 || falling() ? AFTER : SOON) || !bodyStuck() && !moreComing()) {
			if (ticks > 0) {
				Pilot.debug("out of the block after " + ticks + " ticks, health " + before + " to " + player.getHealth());
			}
			end();
			return false;
		}
		if (ticks++ == 0) {
			before = player.getHealth();
			// Tells the server to forget the block that was being dug, or it would forget the first one from here instead.
			mc.gameMode.stopDestroyBlock();
			BlockPos in = stuck ? head() : feet();
			Pilot.debug((stuck ? "head" : "feet") + " stuck in " + Terrain.id(terrain.state(in)) + " at " + in.toShortString() + ", health " + before);
		}
		// Whatever is in a place that was free in between is a new block.
		if (told.keySet().removeIf(terrain::passable)) {
			progress = ticks;
		}
		if (player.getInventory().getSelectedSlot() != slot) {
			slot = player.getInventory().getSelectedSlot();
			slotSince = player.tickCount;
		}
		choose();
		if (way == null) {
			if (!terrain.passable(head()) || head().equals(begun) && moreComing()) {
				dig(head());
			} else if (stuck) {
				// Only the edge of the head is in the gravel next door.
				walkTo(feet());
			} else if (!terrain.passable(feet()) && (terrain.mayBreak(feet()) || loose(feet()) > 0) && !moreComing()) {
				// Gravel that came down goes even where a build allows no digging.
				dig(feet());
			}
			return true;
		}
		BlockPos side = feet().relative(way);
		boolean open = true;
		boolean digs = false;
		for (BlockPos pos = head().relative(way); pos.getY() >= side.getY(); pos = pos.below()) {
			if (!terrain.passable(pos)) {
				open = false;
				// The next one doesn't wait for the answer to this one.
				digs = digs || dig(pos);
			}
		}
		if (open) {
			walkTo(side);
		}
		return true;
	}

	/** To the middle, so the player doesn't hang on the corner of the wall beside it. */
	private void walkTo(BlockPos cell) {
		double dx = cell.getX() + 0.5 - player.getX();
		double dz = cell.getZ() + 0.5 - player.getZ();
		if (dx * dx + dz * dz > 0.01) {
			controls.forward = Controls.turn(player, (float) Math.toDegrees(Math.atan2(dz, dx)) - 90f, 0);
		}
	}

	private void end() {
		ticks = 0;
		free = 0;
		progress = 0;
		way = null;
		chosen = false;
		begun = null;
		told.clear();
	}

	private BlockPos head() {
		return BlockPos.containing(player.getEyePosition());
	}

	private BlockPos feet() {
		return BlockPos.containing(player.getX(), player.getY() + 0.2, player.getZ());
	}

	private boolean bodyStuck() {
		return terrain.level.collidesWithSuffocatingBlock(player, player.getBoundingBox().deflate(1.0e-3));
	}

	/** Gravel on its way down to where the player stands. */
	private boolean moreComing() {
		return loose(head().above()) > 0 || falling();
	}

	private boolean falling() {
		return !terrain.level.getEntitiesOfClass(FallingBlockEntity.class, player.getBoundingBox().expandTowards(0, 12, 0)).isEmpty();
	}

	// ---- Which way ----

	private void choose() {
		Direction best = null;
		int least = up() - (chosen && way == null ? KEEP : 0);
		for (Direction side : Direction.Plane.HORIZONTAL) {
			int cost = aside(side) - (chosen && way == side ? KEEP : 0);
			if (cost < least) {
				least = cost;
				best = side;
			}
		}
		if (!chosen || best != way) {
			Pilot.debug("getting out " + (best == null ? "upwards" : best.getName()) + ", about " + least + " ticks");
		}
		way = best;
		chosen = true;
	}

	/** Digging away what the head is in, and everything that comes down after it. */
	private int up() {
		BlockPos head = head();
		BlockState state = terrain.state(head);
		if (terrain.passable(head)) {
			return loose(head.above()) * LANDS;
		}
		if (state.hasBlockEntity() || state.getDestroySpeed(terrain.level, head) < 0) {
			return NEVER;
		}
		return ticks(state) + loose(head.above()) * LANDS + (terrain.mayBreak(head) ? 0 : LAST_RESORT);
	}

	/** Opening the space beside the player and stepping into it. */
	private int aside(Direction side) {
		BlockPos low = feet().relative(side);
		if (!terrain.groundWithin(low, Terrain.SAFE_DROP)) {
			return NEVER;
		}
		int cost = STEP;
		boolean shut = false;
		BlockPos pos = low;
		for (; pos.getY() <= head().getY(); pos = pos.above()) {
			if (terrain.passable(pos)) {
				continue;
			}
			if (!terrain.mayBreak(pos)) {
				return NEVER;
			}
			shut = true;
			cost += ticks(terrain.state(pos));
		}
		// What lies on top comes down in there as well.
		return cost + (shut ? loose(pos) * (LANDS + ticks(terrain.state(pos))) : 0);
	}

	private int loose(BlockPos from) {
		int count = 0;
		for (BlockPos pos = from; terrain.state(pos).getBlock() instanceof FallingBlock; pos = pos.above()) {
			count++;
		}
		return count;
	}

	/** Roughly, with the best tool there is. */
	private int ticks(BlockState state) {
		float hard = state.getDestroySpeed(terrain.level, player.blockPosition());
		return hard < 0 ? NEVER : (int) Math.ceil(done * hard * (bag.canHarvest(state) ? 30 : 100) / bag.toolSpeed(state));
	}

	// ---- Digging ----

	/**
	 * With its own messages, because the crosshair can't get past the block the head is in. The server counts its ticks from
	 * the start it was told of, for as long as nothing else is begun, and then every word of an end breaks what is there now.
	 * Said only once it is easily lost: when both arrive together there was no time in between, and of such blocks the server
	 * finishes only one by itself. Said every tick, the next gravel also goes as soon as it lands. Returns false when the
	 * next block can be begun.
	 */
	private boolean dig(BlockPos pos) {
		int now = player.tickCount;
		BlockState state = terrain.state(pos);
		boolean gone = terrain.passable(pos);
		Integer asked = told.get(pos);
		if (asked != null && now - asked < PATIENCE && !pos.equals(begun)) {
			return false;
		}
		boolean ready = gone || bag.equipTool(state);
		if (!pos.equals(begun) || now - since >= Math.max(ANEW, 2 * needs)) {
			send(Action.START_DESTROY_BLOCK, pos);
			begun = pos.immutable();
			since = now;
			told.remove(pos);
		}
		if (!gone) {
			float each = state.getDestroyProgress(player, terrain.level, pos);
			needs = each > 0 ? (int) Math.ceil(done / each) - 1 : NEVER;
		}
		if (!ready || now - slotSince < TOOL_TICKS || now - since < needs) {
			return true;
		}
		send(Action.STOP_DESTROY_BLOCK, pos);
		if (!gone) {
			told.putIfAbsent(begun, now);
		}
		return now - since < needs + SAY_AGAIN;
	}

	private void send(Action action, BlockPos pos) {
		// Without a number the game does not guess ahead, so the world only shows what the server has done.
		player.connection.send(new ServerboundPlayerActionPacket(action, pos, Direction.UP));
	}
}
