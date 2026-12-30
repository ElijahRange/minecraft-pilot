package taskpilot;

import java.util.function.Predicate;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;

/**
 * Puts full shulker boxes into the ender chest the player carries, where nothing can happen to them, takes a spare pickaxe out of it, and
 * takes the chest along again. Only with a pickaxe with Silk Touch: without it the chest would break into obsidian.
 */
final class Vault {
	private enum Step { NONE, PUT, OPEN, TAKE, FETCH }

	private static final int REACH = 2;
	private static final int LIMIT = 300;
	private static final int FAILURES = 3;
	private static final int TOOL_TICKS = 2;
	private static final int SPARE = 3;
	private static final int AGAIN = 20;
	private static final int FETCH_RADIUS = 8;

	/** One that is still standing there, for when a job ends halfway. */
	private static BlockPos standing;

	/** For another version, which has to know of it. */
	static BlockPos left() {
		return standing;
	}

	static void left(BlockPos pos) {
		standing = pos;
	}

	private final Pilot pilot;
	private final Task task;
	private final Terrain terrain;
	private final Bag bag;
	/** What goes in, what is worth taking out, and where it may stand. */
	private final Predicate<ItemStack> full;
	private final Predicate<ItemStack> wanted;
	private final Predicate<BlockPos> free;
	private Step step = Step.NONE;
	private BlockPos spot;
	private int ticks;
	private int had;
	private int failures;
	private int held;
	private int begun = -1;
	/** Boxes it has put in there since the last time somebody asked. */
	private int moved;
	private int items;
	private boolean looked;

	Vault(Pilot pilot, Task task, Predicate<ItemStack> full, Predicate<ItemStack> wanted, Predicate<BlockPos> free) {
		this.pilot = pilot;
		this.task = task;
		this.terrain = pilot.terrain;
		this.bag = pilot.bag;
		this.full = full;
		this.wanted = wanted;
		this.free = free;
	}

	static boolean chest(ItemStack stack) {
		return stack.is(Blocks.ENDER_CHEST.asItem());
	}

	static boolean silky(ItemStack stack) {
		return Bag.usablePickaxe(stack) && stack.getEnchantments().keySet().stream().anyMatch(e -> e.is(Enchantments.SILK_TOUCH));
	}

	boolean busy() {
		return step != Step.NONE;
	}

	/** The chest and what it takes to get it back are there. */
	boolean usable() {
		return failures < FAILURES && bag.count(Vault::chest) > 0 && bag.count(Vault::silky) > 0;
	}

	/** There is a box for it, or it may hold a pickaxe that is needed now. */
	boolean wants(boolean needy) {
		return usable() && (bag.count(full) > 0 || needy && !looked);
	}

	/** Call with nothing being dug. Returns true once it has begun. */
	boolean due(boolean needy) {
		if (!wants(needy) || !terrain.player.onGround()) {
			return false;
		}
		had = bag.count(Vault::chest);
		spot = null;
		enter(Step.PUT);
		return true;
	}

	/** Goes on with a chest from before a stop. */
	boolean recover() {
		if (standing == null || !terrain.loaded(standing) || !standing.closerThan(terrain.player.blockPosition(), 16) || !stands(standing)) {
			return false;
		}
		if (bag.count(Vault::silky) == 0) {
			pilot.say("Your ender chest is still standing at " + standing.toShortString() + ".");
			standing = null;
			return false;
		}
		spot = standing;
		had = bag.count(Vault::chest) + 1;
		enter(bag.count(full) > 0 ? Step.OPEN : Step.TAKE);
		return true;
	}

	/** How many boxes have gone in there since the last call. */
	int takeMoved() {
		int count = moved;
		moved = 0;
		return count;
	}

	/** The same for what is in them. */
	int takeItems() {
		int count = items;
		items = 0;
		return count;
	}

	private boolean stands(BlockPos pos) {
		return pos != null && terrain.state(pos).is(Blocks.ENDER_CHEST);
	}

	private void enter(Step next) {
		Pilot.debug("ender chest: " + next + " at " + spot + ", full boxes " + bag.count(full));
		step = next;
		ticks = 0;
		begun = -1;
	}

	private void end(boolean good) {
		failures = good ? 0 : failures + 1;
		step = Step.NONE;
		// What changed while the chest was being closed never arrived.
		bag.resync();
	}

	void tick() {
		ticks++;
		switch (step) {
			case PUT -> put();
			case OPEN -> open();
			case TAKE -> take();
			case FETCH -> fetch();
			case NONE -> { }
		}
	}

	private void put() {
		if (stands(spot)) {
			standing = spot;
			enter(Step.OPEN);
			return;
		}
		if (ticks > LIMIT) {
			end(false);
			return;
		}
		if (spot == null || !fits(spot)) {
			spot = find();
			if (spot == null) {
				return;
			}
		}
		if (pilot.hands.useOn(spot.below(), Direction.UP, Vault::chest) == Hands.Result.FAILED) {
			spot = null;
		}
	}

	private boolean fits(BlockPos pos) {
		return free.test(pos) && terrain.state(pos).isAir() && terrain.state(pos.above()).isAir() && terrain.floor(pos.below())
				&& !terrain.player.getBoundingBox().intersects(new AABB(pos)) && terrain.aimAt(pos.below(), Direction.UP) != null;
	}

	private BlockPos find() {
		BlockPos feet = terrain.feet();
		BlockPos best = null;
		for (BlockPos pos : BlockPos.betweenClosed(feet.offset(-REACH, -1, -REACH), feet.offset(REACH, 1, REACH))) {
			if (fits(pos) && (best == null || pos.distSqr(feet) < best.distSqr(feet))) {
				best = pos.immutable();
			}
		}
		return best;
	}

	private void open() {
		if (!stands(spot)) {
			// Taken back by the server.
			pilot.boxes.close();
			enter(Step.FETCH);
			return;
		}
		if (ticks > LIMIT) {
			pilot.boxes.close();
			enter(Step.TAKE);
			return;
		}
		switch (pilot.boxes.open(spot)) {
			case BUSY -> { }
			case FAILED -> enter(Step.TAKE);
			case DONE -> {
				if (!pilot.boxes.ready() || terrain.player.containerMenu.getStateId() == 0) {
					// Until the server has sent what is in there it looks empty.
					return;
				}
				looked = true;
				Slot box = Boxes.find(pilot.boxes.bagSlots(), full);
				if (box != null && pilot.boxes.roomFor(box.getItem())) {
					moved++;
					items += Packer.inside(box.getItem(), s -> true);
					pilot.boxes.click(box, 0, ContainerInput.QUICK_MOVE);
					return;
				}
				Slot spare = Boxes.find(pilot.boxes.boxSlots(), wanted);
				if (spare != null && !bag.full()) {
					pilot.boxes.click(spare, 0, ContainerInput.QUICK_MOVE);
					return;
				}
				pilot.boxes.close();
				if (box != null) {
					// No room in there. The boxes stay in the bag from here on.
					failures = FAILURES;
				}
				enter(Step.TAKE);
			}
		}
	}

	/** Digs it by its own messages, because the usual way takes the fastest pickaxe, not the one that keeps it whole. */
	private void take() {
		if (!stands(spot)) {
			enter(Step.FETCH);
			return;
		}
		if (ticks > 2 * LIMIT) {
			pilot.say("I can't get my ender chest at " + spot.toShortString() + " back. It's still standing there.");
			standing = null;
			end(false);
			return;
		}
		if (!bag.equip(Vault::silky)) {
			held = 0;
			begun = -1;
			return;
		}
		if (++held < TOOL_TICKS || !terrain.player.onGround()) {
			return;
		}
		BlockState state = terrain.state(spot);
		if (Digger.distance(terrain.player.getEyePosition(), spot) > Drill.REACH) {
			pilot.walker.center(spot, 1.5);
			return;
		}
		int needs = Digger.count(state.getDestroyProgress(terrain.player, terrain.level, spot), 0.7f) + SPARE;
		if (begun < 0 || ticks - begun > needs + AGAIN) {
			begun = ticks;
			send(ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK);
		} else if (ticks - begun == needs) {
			send(ServerboundPlayerActionPacket.Action.STOP_DESTROY_BLOCK);
		}
	}

	private void send(ServerboundPlayerActionPacket.Action action) {
		terrain.player.connection.send(new ServerboundPlayerActionPacket(action, spot, Direction.UP));
	}

	private void fetch() {
		if (bag.count(Vault::chest) >= had) {
			standing = null;
			end(true);
		} else if (stands(spot)) {
			enter(Step.TAKE);
		} else if (task.collect(Vault::chest, FETCH_RADIUS)) {
			ticks = Math.min(ticks, LIMIT / 2);
		} else if (ticks > LIMIT) {
			pilot.say("My ender chest hasn't come back. It should be lying near " + spot.toShortString() + ".");
			standing = null;
			end(false);
		}
	}
}
