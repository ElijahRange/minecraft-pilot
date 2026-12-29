package schematicpilot;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket.Action;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * Digs out its own climbing blocks without looking at them, also behind walls. The server asks how far away a block is and how
 * long ago it was begun, but not whether anything stands in between.
 */
final class FarDig {
	/** The server counts to the nearest point of the block and allows 5.5. */
	private static final double REACH = 5.2;
	/** Routes are planned from the middle of a block, and the player may stand at its edge. */
	static final double PLAN_REACH = 4.5;
	/** The server takes a block for dug out from here on. */
	private static final float DONE = 0.7f;
	/** Until the server knows what is in hand. */
	private static final int TOOL_TICKS = 2;
	private static final int PATIENCE = 30;
	private static final int MAX_TRIES = 3;
	private static final int MAX_TICKS = 200;
	static final int AT_ONCE = 4;

	private final Terrain terrain;
	private final Bag bag;
	private final LocalPlayer player;
	private final boolean on;
	private BlockPos digging;
	private int since;
	private int lastTick = -1;
	private int slot = -1;
	private int slotSince;
	/** What the server has been told is done: when, how long to wait for it, and with the tool in which slot. */
	private final Map<BlockPos, Told> told = new HashMap<>();
	private final Map<BlockPos, Integer> tries = new HashMap<>();
	private final Set<BlockPos> gone = new HashSet<>();

	/** hasty: with an answer time of its own, so silence from the server says nothing about the block. */
	private record Told(int at, int patience, int slot, boolean hasty) { }

	/** Uses of a tool that are gone although the bag does not show it yet. */
	private record Spent(int at, int slot) { }

	FarDig(Terrain terrain, Bag bag, boolean on) {
		this.terrain = terrain;
		this.bag = bag;
		this.player = terrain.player;
		this.on = on;
	}

	/** When it last made way for a route. */
	int routeAt = -100;

	boolean on() {
		return on;
	}

	/** Whether it can get at this from here. What did not work a few times is left to the ordinary way. */
	boolean can(BlockPos pos) {
		return player.onGround() && distance(player.getEyePosition(), pos) < REACH && suits(pos);
	}

	/** Whether it could from close enough. If not, going to where only this reaches is no use. */
	boolean suits(BlockPos pos) {
		return on && tries.getOrDefault(pos, 0) < MAX_TRIES && terrain.mayBreak(pos) && bag.canHarvest(terrain.state(pos))
				&& ticks(pos) / bag.gain(terrain.state(pos)) < MAX_TICKS;
	}

	/** What failed a while ago may only have been a moment without an answer. */
	void forget() {
		tries.clear();
	}

	/** In the middle of a block, or waiting to hear that one is gone. */
	boolean busy() {
		look(player.tickCount);
		return digging != null && player.tickCount - lastTick <= 1 || !told.isEmpty();
	}

	static double distance(Vec3 eye, BlockPos pos) {
		return Math.sqrt(new AABB(pos).distanceToSqr(eye));
	}

	/**
	 * Digs out all of these, one after the other. Call it every tick, with whatever still stands, until it returns false.
	 * The caller has made sure with can() that each of them is in reach.
	 */
	boolean tick(Collection<BlockPos> blocks) {
		routeAt = player.tickCount;
		int now = player.tickCount;
		look(now);
		if (now - lastTick > 1) {
			// Something else had the hands in between, and may have begun another block.
			digging = null;
		}
		lastTick = now;
		if (player.getInventory().getSelectedSlot() != slot) {
			slot = player.getInventory().getSelectedSlot();
			slotSince = now;
		}
		if (digging != null) {
			if (!blocks.contains(digging) || !bag.equipTool(terrain.state(digging))) {
				digging = null;
			} else if (now - since < ticks(digging) || now - slotSince < TOOL_TICKS) {
				return true;
			} else {
				// A tick too early does no harm. The server then finishes it by itself while the next one is under way.
				send(Action.STOP_DESTROY_BLOCK, digging);
				told.put(digging, patiently(now));
				digging = null;
			}
		}
		int atOnce = 0;
		for (BlockPos pos : blocks) {
			if (told.containsKey(pos)) {
				continue;
			}
			if (atOnce == AT_ONCE || !bag.equipTool(terrain.state(pos))) {
				return true;
			}
			send(Action.START_DESTROY_BLOCK, pos);
			if (ticks(pos) > 0 || now - slotSince < TOOL_TICKS) {
				digging = pos.immutable();
				since = now;
				return true;
			}
			// Gone at the first blow.
			send(Action.STOP_DESTROY_BLOCK, pos);
			told.put(pos.immutable(), patiently(now));
			atOnce++;
		}
		return blocks.stream().anyMatch(told::containsKey);
	}

	private Told patiently(int now) {
		return new Told(now, PATIENCE + 2 * bag.answer(), player.getInventory().getSelectedSlot(), false);
	}

	// ---- A whole site

	/** Slower than this and the second place would be taken for too long. */
	private static final float WORTH_IT = 0.05f;
	private static final int UNKNOWN_ANSWER = 20;
	private static final int UNEVEN = 4;
	private static final int NEWS_APART = 3;
	/** When the server is free to finish another block by itself. */
	private int secondFree;
	private final List<Spent> spent = new ArrayList<>();
	private double answer;
	private int answers;
	private int lastNews;
	private final Map<BlockState, Integer> tools = new HashMap<>();
	private int toolsAt = -1;
	/** What the server has in its hand right now, which is only for the length of these messages not the same as here. */
	private int carried;
	private int saidAt = -1;

	/** Whether sweep() can take this one out from here. */
	boolean sweeps(BlockPos pos) {
		return distance(player.getEyePosition(), pos) < REACH && suits(pos) && slotFor(terrain.state(pos), pos) >= 0;
	}

	/** The same from close enough. */
	boolean able(BlockPos pos) {
		return suits(pos) && slotFor(terrain.state(pos), pos) >= 0;
	}

	boolean reaches(BlockPos pos) {
		return distance(player.getEyePosition(), pos) < REACH;
	}

	/** Goes in a single tick, so that several of them do. */
	boolean atOnce(BlockPos pos) {
		return progress(pos) >= DONE;
	}

	/** It has begun this one, and only goes on with it when it is asked again. */
	boolean busyWith(BlockPos pos) {
		return pos.equals(digging);
	}

	/** In the air for a moment. The server only looks at the end whether the player stands, so the block it has begun is not lost. */
	void hold() {
		if (digging != null && player.tickCount - lastTick <= 1) {
			lastTick = player.tickCount;
		}
	}

	/** Has begun a block that takes its time. */
	boolean underWay() {
		return digging != null;
	}

	/** The server has been told to dig it out and has not answered yet. */
	boolean asked(BlockPos pos) {
		return told.containsKey(pos);
	}

	/**
	 * Digs out all of these, as many at once as the server lets through. Call it every tick, with the best first.
	 * The server goes by the plain speed of whatever is in hand when it is told that a block is done, but it only looks once a tick
	 * for what that is enchanted with. So the tool with the most Efficiency stays in hand and speeds up all others, which are
	 * swapped in for just that message. The wear and the drops belong to the one that was swapped in.
	 */
	void sweep(List<BlockPos> blocks) {
		int now = player.tickCount;
		look(now);
		if (now - lastTick > 1) {
			digging = null;
		}
		lastTick = now;
		Inventory inventory = player.getInventory();
		if (inventory.getSelectedSlot() != slot) {
			slot = inventory.getSelectedSlot();
			slotSince = now;
		}
		if (digging != null && !blocks.contains(digging)) {
			digging = null;
		}
		List<BlockPos> open = blocks.stream().filter(p -> !told.containsKey(p)).toList();
		if (open.isEmpty() || !player.onGround() || player.isUsingItem() || !bag.settled()) {
			// In the air the server takes five times as long.
			return;
		}
		carried = slot;
		if (digging != null) {
			// Any other block would set this one back, and so would another tool in hand.
			// A tick too early, it would take the second place from the one that is in there.
			if (now - since < count(progress(digging), DONE) + (now <= secondFree ? 1 : 0)) {
				return;
			}
			int with = slotFor(terrain.state(digging), digging);
			if (Inventory.isHotbarSlot(with) && left(with) > 0) {
				carry(with);
				send(Action.STOP_DESTROY_BLOCK, digging);
				ask(digging, now, 0);
				carry(slot);
			}
			digging = null;
			open = open.stream().filter(p -> !told.containsKey(p)).toList();
			if (open.isEmpty()) {
				return;
			}
		}
		for (BlockPos pos : open) {
			int tool = tool(terrain.state(pos));
			if (tool >= Inventory.getSelectionSize()) {
				bag.hold(tool);
				return;
			}
		}
		int first = tool(terrain.state(open.getFirst()));
		int lender = bag.quickest();
		if (lender < 0 && first >= 0 && now >= secondFree && open.stream().noneMatch(p -> tool(terrain.state(p)) == slot)) {
			// The second place is dug with what is in hand, so it should be of use for something.
			lender = first;
		} else if (lender < 0 && first < 0 && inventory.getSelectedItem().isDamageableItem() && open.stream().noneMatch(p -> tool(terrain.state(p)) == slot)) {
			// A server that is a tick late finishes a block with whatever is in hand, and that wears a sword down.
			lender = bag.bareSlot();
		}
		if (lender >= 0 && lender != slot) {
			bag.hold(lender);
			return;
		}
		if (now - slotSince < TOOL_TICKS) {
			return;
		}
		spend(open, now);
		carry(slot);
	}

	private void spend(List<BlockPos> open, int now) {
		List<BlockPos> quick = new ArrayList<>();
		List<BlockPos> slow = new ArrayList<>();
		boolean more = false;
		for (BlockPos pos : open) {
			if (told.containsKey(pos) || slotFor(terrain.state(pos), pos) < 0) {
				continue;
			}
			if (progress(pos) < DONE) {
				slow.add(pos);
			} else if (quick.size() < AT_ONCE) {
				quick.add(pos);
			} else {
				more = true;
				break;
			}
		}
		// All with the same tool one after the other.
		quick.sort(Comparator.comparingInt(p -> slotFor(terrain.state(p), p)));
		for (BlockPos pos : quick) {
			int with = slotFor(terrain.state(pos), pos);
			if (left(with) > 0) {
				carry(with);
				send(Action.START_DESTROY_BLOCK, pos);
				send(Action.STOP_DESTROY_BLOCK, pos);
				ask(pos, now, 0);
			}
		}
		if (now >= secondFree && slow.size() > (more ? 0 : 1)) {
			for (BlockPos pos : slow.subList(more ? 0 : 1, slow.size())) {
				// Asked too early, the server finishes it by itself while the next ones are under way, with what is in hand by then.
				if (progress(pos) >= WORTH_IT && slotFor(terrain.state(pos), pos) == slot && left(slot) > 0) {
					int needs = Math.max(1, count(progress(pos), 1));
					carry(slot);
					send(Action.START_DESTROY_BLOCK, pos);
					send(Action.STOP_DESTROY_BLOCK, pos);
					ask(pos, now, needs);
					secondFree = now + needs + 1;
					slow.remove(pos);
					break;
				}
			}
		}
		if (!more && !slow.isEmpty()) {
			send(Action.START_DESTROY_BLOCK, slow.getFirst());
			digging = slow.getFirst().immutable();
			since = now;
		}
	}

	private void carry(int with) {
		if (with != carried) {
			player.connection.send(new ServerboundSetCarriedItemPacket(with));
			carried = with;
		}
	}

	private void ask(BlockPos pos, int now, int more) {
		int patience = answers < 3 ? UNKNOWN_ANSWER : (int) Math.ceil(answer) + UNEVEN;
		told.put(pos.immutable(), new Told(now, patience + more, carried, true));
		bag.touch(carried);
	}

	/** Uses a tool has left when all that it was asked for is dug. */
	private int left(int with) {
		spent.removeIf(s -> player.tickCount - s.at > NEWS_APART);
		return bag.usesIn(with) - (int) told.values().stream().filter(t -> t.slot == with).count() - (int) spent.stream().filter(s -> s.slot == with).count();
	}

	/** The slot of the best tool, or -1 when a hand does as well. */
	private int tool(BlockState state) {
		if (toolsAt != player.tickCount) {
			toolsAt = player.tickCount;
			tools.clear();
		}
		return tools.computeIfAbsent(state, bag::bestTool);
	}

	/** What to have in hand when it breaks, or -1 when it would cost a tool that is worn or wanted for something else. */
	private int slotFor(BlockState state, BlockPos pos) {
		int tool = tool(state);
		if (tool >= 0) {
			return tool;
		}
		int now = player.getInventory().getSelectedSlot();
		return state.getDestroySpeed(terrain.level, pos) == 0 || !player.getInventory().getSelectedItem().isDamageableItem() ? now : bag.bareSlot();
	}

	/** The part of a block that goes in one tick with the right tool, as long as the one in hand lends it its enchantment. */
	private float progress(BlockPos pos) {
		BlockState state = terrain.state(pos);
		float hardness = state.getDestroySpeed(terrain.level, pos);
		if (hardness <= 0) {
			return hardness < 0 ? 0 : 1;
		}
		int with = tool(state);
		ItemStack stack = with < 0 ? ItemStack.EMPTY : player.getInventory().getItem(with);
		float speed = with < 0 ? 1 : stack.getDestroySpeed(state);
		if (speed > 1) {
			speed += Bag.efficiency(player.getInventory().getSelectedItem());
		}
		boolean right = !state.requiresCorrectToolForDrops() || with >= 0 && stack.isCorrectToolForDrops(state);
		// Of air nothing depends on the tool, so this is what haste, water and the like make of it.
		return speed * player.getDestroySpeed(Blocks.AIR.defaultBlockState()) / hardness / (right ? 30 : 100);
	}

	/** Ticks from the start of a block until the server has counted this much of it. */
	private static int count(float progress, float enough) {
		int ticks = 0;
		while (progress * (ticks + 1) < enough && ticks < MAX_TICKS) {
			ticks++;
		}
		return ticks;
	}

	/** What the world has shown to be gone since the last time. */
	Set<BlockPos> takeGone() {
		look(player.tickCount);
		Set<BlockPos> taken = Set.copyOf(gone);
		gone.clear();
		return taken;
	}

	private boolean away(BlockPos pos) {
		return terrain.state(pos).isAir() || terrain.state(pos).getBlock() instanceof LiquidBlock;
	}

	private void look(int now) {
		if (digging != null && away(digging)) {
			gone.add(digging);
			digging = null;
		}
		for (Iterator<Map.Entry<BlockPos, Told>> entries = told.entrySet().iterator(); entries.hasNext();) {
			Map.Entry<BlockPos, Told> entry = entries.next();
			Told ask = entry.getValue();
			int waited = now - ask.at;
			if (away(entry.getKey())) {
				gone.add(entry.getKey());
				entries.remove();
				if (ask.hasty) {
					spent.add(new Spent(now, ask.slot));
					lastNews = now;
					if (ask.patience <= UNKNOWN_ANSWER) {
						answer = answers++ == 0 ? waited : answer + (waited - answer) / 8;
					}
				}
			} else if (waited > ask.patience && (!ask.hasty || lastNews >= ask.at || waited > 3 * ask.patience)) {
				// With no news of any block at all the server is probably only late, so it gets more time.
				tries.merge(entry.getKey(), 1, Integer::sum);
				entries.remove();
			}
		}
	}

	/** Ticks from the start of a block until the server lets it go. */
	private int ticks(BlockPos pos) {
		float progress = terrain.state(pos).getDestroyProgress(player, terrain.level, pos);
		return progress <= 0 ? MAX_TICKS : Math.max(0, (int) Math.ceil(DONE / progress) - 1);
	}

	private void send(Action action, BlockPos pos) {
		if (saidAt != player.tickCount) {
			saidAt = player.tickCount;
			if (player.onGround() && player.level().noCollision(player, player.getBoundingBox().move(0, -0.06, 0))) {
				// Walking on water, its last position said that it is in the air, and then digging takes five times as long.
				player.connection.send(new ServerboundMovePlayerPacket.StatusOnly(true, player.horizontalCollision));
			}
		}
		// Without a number the game does not guess ahead, so the world only shows what the server has done.
		player.connection.send(new ServerboundPlayerActionPacket(action, pos, Direction.UP));
	}
}
