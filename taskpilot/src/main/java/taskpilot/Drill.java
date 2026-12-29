package taskpilot;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket.Action;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;

/**
 * Digs what takes long, two blocks at a time. The server lets a block go once 70 % of its time is over and it is told so. One that it is
 * told about too early goes on by itself until all of its time is over, while the next one is begun. Only one block at a time can wait
 * like that, and it keeps the time it has had already. So whenever that place gets free, the block that was begun last moves there if it
 * is still young, and another one is begun: four blocks in 1.7 times what one takes. The Digger leaves that place alone for slow blocks,
 * because it would hold up the quick ones beside them.
 */
final class Drill {
	/** From the eyes to the nearest point of the block. The server allows 5.5. */
	static final double REACH = 5.2;
	private static final float EARLY = 0.7f;
	/** Older than this part of the time it needs, a block is better off where it is. */
	private static final double YOUNG = 0.7;
	private static final int TOOL_TICKS = 2;
	private static final int ANSWER = 12;
	/** So many good ones before it takes a tick back. Twice as many each time that turned out to be wrong. */
	private static final int JUDGE = 30;
	private static final int MAX_JUDGE = 480;
	private static final int MAX_SPARE = 30;
	/** The tests compare it with one at a time. */
	static boolean both = true;

	private static final class Begun {
		final BlockPos pos;
		final int from;

		Begun(BlockPos pos, int from) {
			this.pos = pos;
			this.from = from;
		}
	}

	private record Told(int at, boolean waited) { }

	private final Terrain terrain;
	private final Bag bag;
	private final LocalPlayer player;
	private Begun first;
	private Begun second;
	/** The server should have let these go, and the news of it are on their way. */
	private final Map<BlockPos, Told> told = new HashMap<>();
	private int clock;
	private int slot = -1;
	private int heldSince;
	/** Ticks more than calculated, for a server that is a little slower than this side. */
	private int spare = 1;
	private int spareWaiting = 2;
	private int good;
	private int goodWaiting;
	private int judge = JUDGE;
	private int judgeWaiting = JUDGE;
	private int gone;
	private int early;
	private int earlyWaiting;

	/** The part of a block's time after which it asks for it, and whether another one may wait beside it. Both are cheats that can be off. */
	private final float done;
	private final boolean pair;

	/** Pickaxes that are needed for something else. */
	private final Predicate<ItemStack> spared;

	Drill(Terrain terrain, Bag bag, boolean quick, boolean pair, Predicate<ItemStack> spared) {
		this.spared = spared;
		this.done = quick ? EARLY : 1;
		this.pair = pair && both;
		this.terrain = terrain;
		this.bag = bag;
		this.player = terrain.player;
	}

	/** Nothing begun that would be lost by doing something else now. */
	boolean idle() {
		return first == null;
	}

	/** The block that it has to stay close to. */
	BlockPos current() {
		return first == null ? null : first.pos;
	}

	/** Begun, or as good as gone. */
	boolean has(BlockPos pos) {
		return first != null && first.pos.equals(pos) || second != null && second.pos.equals(pos) || told.containsKey(pos);
	}

	void stop() {
		first = null;
		second = null;
		told.clear();
	}

	int gone() {
		return gone;
	}

	/** Ticks for one block from start to end with what is in hand. */
	int takes(BlockPos pos) {
		return Digger.count(progress(pos), 1);
	}

	String report() {
		return gone + " blocks, asked too early for " + early + " and " + earlyWaiting + ", spare " + spare + " and " + spareWaiting;
	}

	private void send(Action action, BlockPos pos) {
		player.connection.send(new ServerboundPlayerActionPacket(action, pos, Direction.UP));
	}

	private boolean stands(BlockPos pos, BlockState like) {
		return terrain.state(pos).is(like.getBlock());
	}

	private static int latency(LocalPlayer player) {
		var info = player.connection.getPlayerInfo(player.getUUID());
		return info == null ? 0 : Math.clamp(info.getLatency() / 50, 0, 40);
	}

	private int best(BlockState kind) {
		int best = bag.bestTool(kind);
		if (best < 0 || !spared.test(player.getInventory().getItem(best))) {
			return best;
		}
		best = -1;
		float most = 0;
		for (int i = 0; i < 36; i++) {
			ItemStack stack = player.getInventory().getItem(i);
			float speed = stack.getDestroySpeed(kind) + Bag.efficiency(stack);
			if (Bag.usablePickaxe(stack) && stack.isCorrectToolForDrops(kind) && !spared.test(stack) && speed > most) {
				best = i;
				most = speed;
			}
		}
		return best;
	}

	/** Every tick while it digs, also with nothing left to begin. wishes: the best first, all of the same kind. */
	void tick(List<BlockPos> wishes, BlockState kind) {
		clock = player.tickCount;
		look(kind);
		int best = best(kind);
		if (best < 0) {
			return;
		}
		int selected = player.getInventory().getSelectedSlot();
		if (best != selected) {
			bag.select(best);
			selected = player.getInventory().getSelectedSlot();
		}
		if (selected != slot) {
			slot = selected;
			heldSince = clock;
		}
		if (clock - heldSince < TOOL_TICKS || !player.onGround() || !player.getInventory().getSelectedItem().isCorrectToolForDrops(kind)) {
			// In the air the server takes five times as long for it.
			return;
		}
		float progress = progress(kind, wishes.isEmpty() ? first == null ? player.blockPosition() : first.pos : wishes.getFirst());
		int needs = Digger.count(progress, done);
		int whole = Digger.count(progress, 1);
		if (second != null && clock - second.from >= whole + spareWaiting) {
			told.put(second.pos, new Told(clock, true));
			second = null;
		}
		List<BlockPos> next = new ArrayList<>();
		for (BlockPos pos : wishes) {
			if (!has(pos) && stands(pos, kind) && Digger.distance(player.getEyePosition(), pos) < REACH) {
				next.add(pos);
			}
		}
		if (first != null) {
			int age = clock - first.from;
			if (Digger.distance(player.getEyePosition(), first.pos) > REACH) {
				if (age >= needs + spare) {
					// Moved away by something. It begins anew once it is close again.
					first = null;
				}
			} else if (age >= needs + spare) {
				ground();
				send(Action.STOP_DESTROY_BLOCK, first.pos);
				told.put(first.pos, new Told(clock, false));
				first = null;
			} else if (pair && second == null && age < needs * YOUNG && !next.isEmpty() && uses() > 0) {
				send(Action.STOP_DESTROY_BLOCK, first.pos);
				second = first;
				first = null;
			}
		}
		if (first != null || next.isEmpty() || uses() < 1) {
			return;
		}
		ground();
		if (pair && second == null && next.size() > 1 && uses() > 1) {
			BlockPos waits = next.remove(1);
			send(Action.START_DESTROY_BLOCK, waits);
			send(Action.STOP_DESTROY_BLOCK, waits);
			second = new Begun(waits, clock);
		}
		BlockPos pos = next.getFirst();
		send(Action.START_DESTROY_BLOCK, pos);
		first = new Begun(pos, clock);
	}

	/** At an edge the server moves the player on by itself between two ticks and takes them to be falling. As in Digger. */
	private void ground() {
		AABB below = player.getBoundingBox().move(0, -0.08, 0);
		if (terrain.level.noCollision(player, below) || terrain.level.noCollision(player, below.move(player.getX() - player.xo, 0, player.getZ() - player.zo))) {
			player.connection.send(new ServerboundMovePlayerPacket.StatusOnly(true, player.horizontalCollision));
		}
	}

	/** What has become of those it has told the server about. */
	private void look(BlockState kind) {
		if (second != null && !stands(second.pos, kind)) {
			count(true);
			second = null;
		}
		if (first != null && !stands(first.pos, kind)) {
			first = null;
			gone++;
		}
		for (Iterator<Map.Entry<BlockPos, Told>> all = told.entrySet().iterator(); all.hasNext();) {
			Map.Entry<BlockPos, Told> one = all.next();
			boolean waited = one.getValue().waited;
			if (!stands(one.getKey(), kind)) {
				all.remove();
				count(waited);
			} else if (clock - one.getValue().at > ANSWER + 2 * latency(player)) {
				// Still there, so that was too early. It goes back on the list.
				all.remove();
				if (waited) {
					earlyWaiting++;
					spareWaiting = Math.min(MAX_SPARE, spareWaiting + 2);
					judgeWaiting = Math.min(MAX_JUDGE, 2 * judgeWaiting);
					goodWaiting = 0;
				} else {
					early++;
					spare = Math.min(MAX_SPARE, spare + Math.max(1, spare / 2));
					judge = Math.min(MAX_JUDGE, 2 * judge);
					good = 0;
				}
			}
		}
	}

	private void count(boolean waited) {
		gone++;
		if (waited && ++goodWaiting >= judgeWaiting) {
			goodWaiting = 0;
			spareWaiting = Math.max(1, spareWaiting - 1);
		} else if (!waited && ++good >= judge) {
			good = 0;
			spare = Math.max(1, spare - 1);
		}
	}

	/** What the pickaxe in hand is still good for, without what is spoken for already. */
	private int uses() {
		ItemStack stack = player.getInventory().getSelectedItem();
		int spoken = (first == null ? 0 : 1) + (second == null ? 0 : 1) + told.size();
		return (stack.isDamageableItem() ? stack.getMaxDamage() - stack.getDamageValue() : Integer.MAX_VALUE) - Bag.MIN_DURABILITY - spoken;
	}

	private float progress(BlockPos pos) {
		return progress(terrain.state(pos), pos);
	}

	/** The part of the block that goes in one tick, standing on the ground. As in Digger. */
	private float progress(BlockState kind, BlockPos pos) {
		float progress = kind.getDestroyProgress(player, terrain.level, pos);
		ItemStack stack = player.getInventory().getSelectedItem();
		float base = stack.getDestroySpeed(kind);
		if (base > 1) {
			// What the server says about the enchantment still belongs to the tool before.
			progress *= (base + Bag.efficiency(stack)) / (base + (float) player.getAttributeValue(Attributes.MINING_EFFICIENCY));
		}
		return player.onGround() ? progress : progress * 5;
	}
}
