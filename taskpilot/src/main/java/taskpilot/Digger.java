package taskpilot;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket.Action;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * Digs several blocks at once by telling the server so, without looking at them. The server has two places for blocks that
 * take a while: the one that was started last, which it takes for dug out from 70 % on, and one that was reported too early,
 * which it finishes by itself. Starting any other block sets the first one back, so nothing goes out while that is under way.
 */
final class Digger {
	/** The server counts from the middle of the eyes to the nearest point of the block, and allows 1 more than the game does. */
	static final double START_REACH = 0.7;
	private static final double STOP_REACH = 0.9;
	/** From here a few steps don't take the player out of reach before a block is done. */
	private static final double CLOSE = 4.2;
	/** The tests try more. */
	static int most = 4;
	private static final float DONE = 0.7f;
	/** Slower than this and the second place would be taken for too long. */
	private static final float WORTH_IT = 0.05f;
	private static final int TOOL_TICKS = 2;
	private static final int MAX_TRIES = 3;
	private static final int UNKNOWN_ANSWER = 20;
	private static final int UNEVEN = 4;
	private static final int FORGET = 400;
	private static final int AIR_LIMIT = 20;
	/** Further than one step down, and telling the server that this is firm ground could hurt. */
	private static final double STEP = 1.2;
	/** So long after it was asked for a block can still go at the cost of the tool. */
	private static final int STRAGGLERS = 60;
	private static final int NEWS_APART = 3;
	private static final int JUDGE_AFTER = 40;
	/** Half of what a spare tick costs in that time. With less than that lost by asking too early, one tick less is worth a try. */
	private static final int CHEAP = 20;
	private static final int MAX_SPARE = 8;
	private static final int MAX_ROUNDS = 8;
	/** Several ticks of the client can arrive as one, so the clock on the wall has to agree. */
	private static final double EARLY_MS = 10;
	private static final int TICKS_MEASURED = 100;

	private enum Place { FIRST, SECOND, AT_ONCE }

	private static final class Asked {
		final Block block;
		Place place;
		int last;
		int again;
		int tries;
		boolean over;

		Asked(Block block) {
			this.block = block;
		}
	}

	private final Terrain terrain;
	private final Bag bag;
	private final LocalPlayer player;
	private final Set<BlockPos> urgent = new LinkedHashSet<>();
	private final Set<BlockPos> wished = new LinkedHashSet<>();
	private final Map<BlockPos, Asked> asked = new HashMap<>();
	private final Set<BlockPos> gone = new HashSet<>();
	private final List<Integer> spent = new ArrayList<>();
	private final Map<BlockState, Integer> tools = new HashMap<>();
	private int toolsAt = -1;
	private int clock;

	private BlockPos current;
	private int since;
	/** Ticks the last one in the first place needed. */
	private int needed;
	private long sinceNanos;
	private int secondFree;

	private int slot = -1;
	private Item held;
	private int damage;
	private int heldSince;

	private int airTicks;
	private int lastNews;
	private double answer;
	private int answers;
	private int spare;
	private int judged;
	private int early;
	private int calm;
	/** Good rounds before it takes a tick back. More each time that turned out to be wrong. */
	private int rounds = 1;
	private boolean tookBack;
	private final long[] ticks = new long[TICKS_MEASURED];
	private int counted;

	private int sentFirst;
	private int sentSecond;
	private int sentAtOnce;
	private int repeated;
	private int late;
	/** Nothing but worn tools to hold, so blocks that need none are left to the attack key. */
	private boolean noHand;
	/** On nothing but water or air, and whether the server has heard in this tick that this counts as standing. */
	private boolean onWater;
	private boolean told;
	/** The walker tells it about the next few steps, so tunnels are dug while walking. */
	boolean ahead;
	/** Goes on digging on the way down a step. */
	boolean steps;

	Digger(Terrain terrain, Bag bag) {
		this.terrain = terrain;
		this.bag = bag;
		this.player = terrain.player;
		this.clock = player.tickCount;
	}

	// ---- What it should dig. Counts for this tick only, so whatever else takes over, nothing new is started. ----

	/** One block that something is waiting for. */
	void want(BlockPos pos) {
		urgent.add(pos.immutable());
	}

	/** Best first. The caller has made sure that each of them may go. */
	void want(Collection<BlockPos> blocks) {
		wished.addAll(blocks);
	}

	/** A block for this and not for the attack key. */
	boolean can(BlockPos pos) {
		Asked before = asked.get(pos);
		if ((before != null && before.over && before.tries >= MAX_TRIES) || airTicks > AIR_LIMIT) {
			return false;
		}
		BlockState state = terrain.state(pos);
		// Ice leaves water behind, all but these two, and the others do something else when they are hit.
		return !state.isAir() && state.getFluidState().isEmpty() && (!state.is(BlockTags.ICE) || state.is(Blocks.PACKED_ICE) || state.is(Blocks.BLUE_ICE)) && !state.is(Blocks.NOTE_BLOCK) && !state.is(Blocks.DRAGON_EGG)
				&& state.getDestroySpeed(terrain.level, pos) >= 0 && (tool(state) >= 0 || (!noHand && !state.requiresCorrectToolForDrops()));
	}

	boolean reaches(BlockPos pos) {
		return distance(player.getEyePosition(), pos) < range() + START_REACH;
	}

	/** The longer reach is only this side's idea, and what the server allows on top of the usual one is counted in already. */
	double range() {
		return Math.min(player.blockInteractionRange(), Tricks.HAND);
	}

	static double distance(Vec3 eye, BlockPos pos) {
		return Math.sqrt(new AABB(pos).distanceToSqr(eye));
	}

	/** As good as gone: the server has been told, or will be in a moment. */
	boolean pending(BlockPos pos) {
		Asked ask = asked.get(pos);
		return (ask != null && !ask.over) || (pos.equals(current) && distance(player.getEyePosition(), pos) < CLOSE);
	}

	/** The server has been told to dig it out and hasn't answered yet. */
	boolean asked(BlockPos pos) {
		Asked ask = asked.get(pos);
		return ask != null && !ask.over;
	}

	/** It has begun this one, and only goes on with it when it is asked again. */
	boolean busyWith(BlockPos pos) {
		return pos.equals(current);
	}

	/** Still waiting for the server to say that something is gone. */
	boolean waiting() {
		return current != null || asked.values().stream().anyMatch(ask -> !ask.over);
	}

	/** The same for ore, which the server would finish with whatever is in hand by then. */
	boolean waitsForOre() {
		return asked.values().stream().anyMatch(ask -> !ask.over && Terrain.ore(ask.block.defaultBlockState()));
	}

	/** One of these blocks may still be there after all, above this height. */
	boolean waitsAbove(int y) {
		return asked.entrySet().stream().anyMatch(entry -> !entry.getValue().over && entry.getKey().getY() > y);
	}

	/** Has begun a block. The time it has put into it is lost when it is told to dig others now. */
	boolean underWay() {
		return current != null;
	}

	/** Ticks the block it has begun takes from start to end. */
	int takes() {
		return current == null ? 0 : count(progress(current), DONE) + spare;
	}

	/** Walking on now could take it out of reach of a block it has begun. */
	boolean holds() {
		return current != null && player.onGround() && distance(player.getEyePosition(), current) > CLOSE;
	}

	/** What the world has shown to be gone since the last time. */
	Set<BlockPos> takeGone() {
		Set<BlockPos> taken = Set.copyOf(gone);
		gone.clear();
		return taken;
	}

	void stop() {
		current = null;
		urgent.clear();
		wished.clear();
	}

	String report() {
		return String.format(java.util.Locale.ROOT, "%d one by one, %d on the side, %d at once, %d asked again, %d too early, answer after %.1f ticks, spare %d",
				sentFirst, sentSecond, sentAtOnce, repeated, late, answer, spare);
	}

	// ---- Every tick ----

	/** Goes out ahead of the player's position of the same tick. */
	void act(Controls controls, boolean onWater) {
		clock = player.tickCount;
		// The server moves the player on by itself between two ticks. At an edge it takes them to be falling already.
		AABB below = player.getBoundingBox().move(0, -0.08, 0);
		this.onWater = onWater || !player.onGround() || terrain.level.noCollision(player, below) || terrain.level.noCollision(player, below.move(player.getX() - player.xo, 0, player.getZ() - player.zo));
		told = false;
		ticks[counted++ % TICKS_MEASURED] = System.nanoTime();
		airTicks = player.onGround() ? 0 : airTicks + 1;
		look();
		List<BlockPos> wishes = new ArrayList<>(urgent);
		wished.stream().filter(pos -> !urgent.contains(pos)).forEach(wishes::add);
		urgent.clear();
		wished.clear();
		noteTool();
		if (wishes.isEmpty() || controls.attack || player.isUsingItem()) {
			// Attacking starts a block of its own, or needs another item.
			current = null;
			return;
		}
		if (current != null && (!wishes.contains(current) || gone(current, terrain.state(current).getBlock()) || distance(player.getEyePosition(), current) > range() + STOP_REACH
				|| !fits(current, player.getInventory().getSelectedSlot()))) {
			// With something else in hand it would take for ever, and keep the player standing here meanwhile.
			current = null;
		}
		if (!player.onGround() && !(steps && player.fallDistance < STEP && player.getDeltaMovement().y < 0)) {
			// The server takes five times as long for a player in the air.
			return;
		}
		if (current != null) {
			if (!done()) {
				return;
			}
			send(Action.STOP_DESTROY_BLOCK, current);
			ask(current, Place.FIRST, 0);
			sentFirst++;
			current = null;
		}
		start(wishes);
	}

	/** What it may still dig out: with no news at all everything that was asked for, and after a hiccup also what was given up already. */
	private boolean open(Asked ask) {
		return ask != null && (!ask.over || lastNews < ask.last || clock - ask.last < STRAGGLERS);
	}

	/** The tool for this may be worn out by the time all that it was asked for is dug. Only the server's answers can tell. */
	boolean scant(BlockState state) {
		int best = tool(state);
		ItemStack stack = player.getInventory().getItem(best < 0 ? player.getInventory().getSelectedSlot() : best);
		int spoken = reserved();
		return spoken > 0 && stack.isDamageableItem() && stack.getMaxDamage() - stack.getDamageValue() - Bag.MIN_DURABILITY <= spoken;
	}

	/** Uses of the tool that are as good as spent. That a block is gone can be known a tick or two before what it cost. */
	private int reserved() {
		spent.removeIf(at -> clock - at > NEWS_APART);
		return spent.size() + (int) asked.values().stream().filter(this::open).count();
	}

	/** What asking for this one can cost the tool on top of what it was asked for already: only one of two asks gets the block. */
	private int cost(BlockPos pos) {
		return open(asked.get(pos)) ? 0 : 1;
	}

	private void start(List<BlockPos> wishes) {
		Vec3 eye = player.getEyePosition();
		Vec3 moved = new Vec3(player.getX() - player.xo, 0, player.getZ() - player.zo);
		List<BlockPos> ready = new ArrayList<>();
		for (BlockPos pos : wishes) {
			if (!pending(pos) && can(pos) && distance(eye, pos) < range() + START_REACH) {
				ready.add(pos);
			}
		}
		if (ready.isEmpty()) {
			return;
		}
		int now = player.getInventory().getSelectedSlot();
		if (ready.stream().noneMatch(pos -> fits(pos, now))) {
			int next = tool(terrain.state(ready.getFirst()));
			// The second block is dug with whatever is in hand, and late news about a slot would undo a swap.
			// Whoever climbs or fights needs the hand more, or both would change the item back and forth and get nowhere.
			if (bag.taken() || clock < secondFree || (!Inventory.isHotbarSlot(next) && waiting())) {
				return;
			}
			// Ore the server gets to a moment late would be dug without the Fortune, or with a shovel.
			if (bag.fortuneFirst && waitsForOre() && Bag.usablePickaxe(player.getInventory().getSelectedItem())) {
				return;
			}
			if (next < 0) {
				noHand = !bag.putAway();
			} else {
				bag.select(next);
			}
			noteTool();
		}
		int hand = player.getInventory().getSelectedSlot();
		boolean settled = clock - heldSince >= TOOL_TICKS;
		int left = usesLeft() - Bag.MIN_DURABILITY - reserved();
		int atOnce = 0;
		boolean more = false;
		List<BlockPos> slow = new ArrayList<>();
		for (BlockPos pos : ready) {
			if (!fits(pos, hand) || left < cost(pos)) {
				continue;
			}
			if (progress(pos) < DONE) {
				slow.add(pos);
			} else if (!settled || atOnce == most) {
				more = true;
			} else {
				send(Action.START_DESTROY_BLOCK, pos);
				send(Action.STOP_DESTROY_BLOCK, pos);
				left -= cost(pos);
				ask(pos, Place.AT_ONCE, 0);
				sentAtOnce++;
				atOnce++;
			}
		}
		// The server goes on with that one between two ticks, and then takes a player who moves on water to be in the air.
		if (settled && !onWater && clock >= secondFree && slow.size() > (more ? 0 : 1)) {
			// Never the first one, which takes the faster place.
			for (BlockPos pos : slow.subList(more ? 0 : 1, slow.size())) {
				float progress = progress(pos);
				// Ore would be lost if it got finished with a sword in hand.
				if (progress >= WORTH_IT && left >= cost(pos) && !Terrain.ore(terrain.state(pos))) {
					int needs = Math.max(1, count(progress, 1));
					send(Action.START_DESTROY_BLOCK, pos);
					send(Action.STOP_DESTROY_BLOCK, pos);
					left -= cost(pos);
					ask(pos, Place.SECOND, needs);
					secondFree = clock + needs + 1;
					sentSecond++;
					slow.remove(pos);
					break;
				}
			}
		}
		if (more) {
			return;
		}
		for (BlockPos pos : slow) {
			int needs = Math.min(5, count(progress(pos), DONE));
			if (left >= cost(pos) && distance(eye.add(moved.scale(needs)), pos) < range() + START_REACH) {
				send(Action.START_DESTROY_BLOCK, pos);
				current = pos;
				since = clock;
				sinceNanos = System.nanoTime();
				return;
			}
		}
	}

	private void send(Action action, BlockPos pos) {
		if (onWater && !told) {
			// Its last position said that it is in the air, and then digging takes five times as long.
			player.connection.send(new ServerboundMovePlayerPacket.StatusOnly(true, player.horizontalCollision));
			told = true;
		}
		// Without a number the game doesn't guess ahead, so the world only shows what the server has done.
		player.connection.send(new ServerboundPlayerActionPacket(action, pos, Direction.UP));
	}

	private boolean done() {
		needed = count(progress(current), DONE);
		return clock - since >= needed + spare && (System.nanoTime() - sinceNanos) / 1.0e6 >= needed * tickLength() - EARLY_MS && clock - heldSince >= TOOL_TICKS;
	}

	/** How long a tick really takes here, in milliseconds. After a hiccup a few come at once, but on average that evens out. */
	private double tickLength() {
		double normal = terrain.level.tickRateManager().millisecondsPerTick();
		if (counted <= TICKS_MEASURED) {
			return normal;
		}
		return Math.min(normal, (ticks[(counted - 1) % TICKS_MEASURED] - ticks[counted % TICKS_MEASURED]) / 1.0e6 / (TICKS_MEASURED - 1));
	}

	/** Ticks from the start of a block until the server has counted this much of it. */
	static int count(float progress, float enough) {
		int ticks = 0;
		while (progress * (ticks + 1) < enough && ticks < 10000) {
			ticks++;
		}
		return ticks;
	}

	/** Ticks for one of many blocks of the same kind. full: how long it takes by hand. */
	static double each(double full) {
		if (full <= 1 / DONE) {
			return 1.0 / most;
		}
		float progress = (float) (1 / full);
		double first = 1.0 / Math.max(1, count(progress, DONE));
		return 1 / (progress < WORTH_IT ? first : first + 1.0 / (count(progress, 1) + 1));
	}

	// ---- What came of it ----

	private void ask(BlockPos pos, Place place, int more) {
		Asked ask = asked.computeIfAbsent(pos, p -> new Asked(terrain.state(p).getBlock()));
		repeated += ask.tries++ > 0 ? 1 : 0;
		ask.last = clock;
		ask.again = clock + patience() + more;
		ask.place = place;
		ask.over = false;
	}

	private int patience() {
		return answers < 3 ? UNKNOWN_ANSWER : (int) Math.ceil(answer) + UNEVEN;
	}

	private boolean gone(BlockPos pos, Block block) {
		BlockState state = terrain.state(pos);
		return state.isAir() || !state.getFluidState().isEmpty() || state.getBlock() != block;
	}

	private void look() {
		if (gone.size() > FORGET) {
			gone.clear();
		}
		for (Iterator<Map.Entry<BlockPos, Asked>> entries = asked.entrySet().iterator(); entries.hasNext();) {
			Map.Entry<BlockPos, Asked> entry = entries.next();
			Asked ask = entry.getValue();
			int waited = clock - ask.last;
			if (gone(entry.getKey(), ask.block)) {
				entries.remove();
				gone.add(entry.getKey());
				spent.add(clock);
				lastNews = clock;
				if (ask.tries == 1 && ask.place != Place.SECOND) {
					answer = answers++ == 0 ? waited : answer + (waited - answer) / 8;
				}
				if (ask.place == Place.FIRST) {
					judge(true);
				}
			} else if (ask.over) {
				if (waited > FORGET) {
					entries.remove();
				}
			} else if (clock >= ask.again && (lastNews >= ask.last || waited >= 3 * patience())) {
				// With no news of any block at all the server is only late, and that says nothing about the timing.
				ask.over = true;
				if (ask.place == Place.FIRST && lastNews >= ask.last) {
					late++;
					judge(false);
				}
			}
		}
	}

	/** Leaves the server a tick more when being asked too early costs more than that, and takes it back once it hardly costs anything. */
	private void judge(boolean good) {
		early += good ? 0 : 1;
		if (++judged < JUDGE_AFTER) {
			return;
		}
		int lost = early * (needed + spare + 1);
		if (lost > JUDGE_AFTER && spare == MAX_SPARE) {
			// Waiting this much longer didn't help, so they are refused for something else.
			spare = 0;
			calm = 0;
		} else if (lost > JUDGE_AFTER) {
			spare++;
			rounds = tookBack ? Math.min(MAX_ROUNDS, 2 * rounds) : rounds;
			calm = 0;
		} else if (lost < CHEAP) {
			// Fine without the tick it took back last, so the ground is better now.
			rounds = tookBack ? 1 : rounds;
			calm++;
		}
		tookBack = spare > 0 && calm >= rounds;
		if (tookBack) {
			spare--;
			calm = 0;
		}
		judged = 0;
		early = 0;
	}

	// ---- Tools ----

	private void noteTool() {
		Inventory inventory = player.getInventory();
		ItemStack stack = inventory.getSelectedItem();
		boolean changed = inventory.getSelectedSlot() != slot || stack.getItem() != held || stack.getDamageValue() < damage;
		slot = inventory.getSelectedSlot();
		held = stack.getItem();
		damage = stack.getDamageValue();
		if (changed) {
			heldSince = clock;
			noHand = false;
			// What was found out earlier in this tick belongs to the slots as they were.
			tools.clear();
		}
	}

	/** The slot of the best tool, or -1 when a hand does as well. */
	private int tool(BlockState state) {
		if (toolsAt != player.tickCount) {
			toolsAt = player.tickCount;
			tools.clear();
		}
		return tools.computeIfAbsent(state, bag::bestTool);
	}

	private boolean fits(BlockPos pos, int hand) {
		int best = tool(terrain.state(pos));
		return best == hand || (best < 0 && usesLeft() > Bag.MIN_DURABILITY && !Bag.sword(player.getInventory().getItem(hand)));
	}

	private int usesLeft() {
		ItemStack stack = player.getInventory().getSelectedItem();
		return stack.isDamageableItem() ? stack.getMaxDamage() - stack.getDamageValue() : Integer.MAX_VALUE;
	}

	/** Whether this one goes in a single tick, so that several of them do. */
	boolean atOnce(BlockPos pos) {
		return progress(pos) >= DONE;
	}

	/** The part of the block that goes in one tick, standing on the ground. */
	private float progress(BlockPos pos) {
		BlockState state = terrain.state(pos);
		float progress = state.getDestroyProgress(player, terrain.level, pos);
		ItemStack stack = player.getInventory().getSelectedItem();
		float base = stack.getDestroySpeed(state);
		if (base > 1) {
			// What the server says about the enchantment still belongs to the tool before.
			progress *= (base + Bag.efficiency(stack)) / (base + (float) player.getAttributeValue(Attributes.MINING_EFFICIENCY));
		}
		return player.onGround() ? progress : progress * 5;
	}

}
