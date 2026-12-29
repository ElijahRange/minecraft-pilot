package taskpilot;

import java.util.Collection;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;

/**
 * Puts blocks into water, lava and air without looking at them, several in one tick. The server only checks how far away
 * the space is and that nobody is in it, so nothing has to be in view and there need be nothing to lean on. The clicks go
 * out without a number. The game then doesn't guess ahead, and a block shows up here only once the server has put it there.
 */
final class Mason {
	private static final int AT_ONCE = 8;
	/** The server allows 5.5 to the nearest point of the space, from where it last saw the player. */
	private static final double REACH = 5.2;
	private static final double REACH_MOVING = 4.8;
	private static final int MAX_REFUSED = 3;
	private static final int UNKNOWN_ANSWER = 20;
	private static final int UNEVEN = 4;

	private final Terrain terrain;
	private final Bag bag;
	private final LocalPlayer player;
	/** Spaces the server has been asked about, and when. */
	private final Map<BlockPos, Integer> sent = new HashMap<>();
	private final Map<BlockPos, Integer> refused = new HashMap<>();
	private int lastNews;
	private double answer;
	private int answers;

	Mason(Terrain terrain, Bag bag) {
		this.terrain = terrain;
		this.bag = bag;
		this.player = terrain.player;
	}

	/** A block can go in here right now. */
	boolean reaches(BlockPos cell) {
		return near(cell) && free(cell);
	}

	/** Near enough, and not something the server keeps refusing. That is left to the ordinary way. */
	private boolean near(BlockPos cell) {
		boolean still = player.position().distanceToSqr(player.xo, player.yo, player.zo) < 1.0e-4;
		double reach = still ? REACH : REACH_MOVING;
		return refused.getOrDefault(cell, 0) < MAX_REFUSED && terrain.state(cell).canBeReplaced()
				&& new AABB(cell).distanceToSqr(player.getEyePosition()) < reach * reach;
	}

	/** Nobody is in it, the player included. The server asks the same. */
	private boolean free(BlockPos cell) {
		return terrain.level.isUnobstructed(Blocks.COBBLESTONE.defaultBlockState(), cell, CollisionContext.empty());
	}

	/** Refused so often that something else has to be tried. */
	boolean gaveUp(BlockPos cell) {
		return refused.getOrDefault(cell, 0) >= MAX_REFUSED;
	}

	void forget() {
		refused.clear();
	}

	/**
	 * Fills as many of these spaces as it can this tick, in this order. Call every tick. Returns false once there is nothing
	 * left that it could do from here, and then every block it has put down is really there.
	 */
	boolean lay(Collection<BlockPos> cells) {
		look();
		List<BlockPos> open = cells.stream().filter(cell -> !sent.containsKey(cell) && near(cell)).toList();
		if (open.isEmpty()) {
			return !sent.isEmpty();
		}
		if (!bag.settled()) {
			return true;
		}
		if (!bag.equip(Bag::scaffold)) {
			return !sent.isEmpty() || bag.count(Bag::scaffold) > 0;
		}
		List<BlockPos> ready = open.stream().filter(this::free).toList();
		// The number on the stack is as old as the last answer.
		int left = Math.min(AT_ONCE, player.getInventory().getSelectedItem().getCount() - sent.size());
		for (BlockPos cell : ready.subList(0, Math.clamp(left, 0, ready.size()))) {
			click(cell.immutable());
		}
		return !sent.isEmpty() || !ready.isEmpty();
	}

	private void click(BlockPos cell) {
		player.connection.send(new ServerboundUseItemOnPacket(InteractionHand.MAIN_HAND, new BlockHitResult(Vec3.atCenterOf(cell), side(cell), cell, false), 0));
		sent.put(cell, player.tickCount);
	}

	/** If the space has filled up by itself in the meantime, the block goes to this side of it. So better one with no room. */
	private Direction side(BlockPos cell) {
		for (Direction side : Direction.values()) {
			if (!terrain.state(cell.relative(side)).canBeReplaced()) {
				return side;
			}
		}
		return Direction.DOWN;
	}

	private void look() {
		int now = player.tickCount;
		int patience = answers < 3 ? UNKNOWN_ANSWER : (int) Math.ceil(answer) + UNEVEN;
		for (Iterator<Map.Entry<BlockPos, Integer>> entries = sent.entrySet().iterator(); entries.hasNext();) {
			Map.Entry<BlockPos, Integer> entry = entries.next();
			BlockPos cell = entry.getKey();
			int waited = now - entry.getValue();
			if (!terrain.state(cell).canBeReplaced()) {
				entries.remove();
				refused.remove(cell);
				lastNews = now;
				answer = answers++ == 0 ? waited : answer + (waited - answer) / 8;
			} else if (waited > patience && (lastNews >= entry.getValue() || waited > 3 * patience)) {
				// With no news of any block at all the server is only late.
				entries.remove();
				Pilot.debug("the server put nothing at " + cell.toShortString() + ", " + Terrain.id(terrain.state(cell)));
				refused.merge(cell, 1, Integer::sum);
			}
		}
	}
}
