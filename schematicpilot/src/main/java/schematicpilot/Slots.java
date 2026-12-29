package schematicpilot;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Predicate;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.HashedStack;
import net.minecraft.network.protocol.game.ServerboundContainerClickPacket;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

import it.unimi.dsi.fastutil.ints.Int2ObjectMaps;

/** Moves items between slots with ordinary clicks, a few per tick. */
final class Slots {
	private static final int CLICKS_PER_TICK = 6;
	private static final int BAG_SIZE = 36;
	/** Counted, so that others know that things have moved. */
	static int clicks;

	private record Click(int slot, int button, ContainerInput input) { }

	private final Minecraft mc;
	private final LocalPlayer player;
	private final Deque<Click> queue = new ArrayDeque<>();
	/** What each bag slot will hold once the queued clicks are done. */
	private final Map<Integer, Integer> counts = new HashMap<>();

	Slots(Minecraft mc) {
		this.mc = mc;
		this.player = mc.player;
	}

	/** Returns true while clicks are still going out. */
	boolean tick() {
		for (int i = 0; i < CLICKS_PER_TICK && !queue.isEmpty(); i++) {
			Click click = queue.poll();
			clicks++;
			movedAt = player.tickCount;
			mc.gameMode.handleContainerInput(player.containerMenu.containerId, click.slot, click.button, click.input, player);
		}
		return !queue.isEmpty();
	}

	void reset() {
		queue.clear();
		counts.clear();
	}

	static boolean ofBag(Slot slot) {
		return slot.container instanceof Inventory && slot.getContainerSlot() < BAG_SIZE;
	}

	/** Queues clicks that put exactly this many of an item into a slot. Returns how many it could not find. */
	int put(AbstractContainerMenu menu, Item item, int target, int amount) {
		for (Slot slot : menu.slots) {
			ItemStack stack = slot.getItem();
			if (amount == 0) {
				break;
			}
			if (!ofBag(slot) || !stack.is(item) || !Bag.material(stack)) {
				continue;
			}
			int count = counts.getOrDefault(slot.index, stack.getCount());
			if (count == 0) {
				continue;
			}
			queue.add(new Click(slot.index, 0, ContainerInput.PICKUP));
			if (count <= amount) {
				queue.add(new Click(target, 0, ContainerInput.PICKUP));
				counts.put(slot.index, 0);
				amount -= count;
			} else {
				for (int i = 0; i < amount; i++) {
					queue.add(new Click(target, 1, ContainerInput.PICKUP));
				}
				queue.add(new Click(slot.index, 0, ContainerInput.PICKUP));
				counts.put(slot.index, count - amount);
				amount = 0;
			}
		}
		return amount;
	}

	/** How many slots in the bag are empty once what is queued is done. */
	int freed() {
		return (int) counts.values().stream().filter(c -> c == 0).count();
	}

	/** Queues clicks that fill up one stack from another. What is left of that goes back where it was, instead of into a new slot. */
	void fill(int from, int to) {
		queue.add(new Click(from, 0, ContainerInput.PICKUP));
		queue.add(new Click(to, 0, ContainerInput.PICKUP));
		queue.add(new Click(from, 0, ContainerInput.PICKUP));
	}

	/** Queues a shift-click, which sends a whole stack to the other side. */
	void shift(int slot) {
		queue.add(new Click(slot, 0, ContainerInput.QUICK_MOVE));
	}

	/** Queues throwing out a whole stack. */
	void drop(int slot) {
		queue.add(new Click(slot, 1, ContainerInput.THROW));
	}

	/**
	 * Has the server send the whole bag. What it puts right in a window that is closed by then gets lost, and it believes all the same
	 * that it has arrived. A new shovel it had no room for stayed in hand here, and the site was dug without any for half an hour.
	 * A click on no slot does nothing, but one with an old number is answered with everything there is.
	 */
	private static void askAnew(LocalPlayer player) {
		int old = player.inventoryMenu.getStateId() + 0x4000 & 0x7FFF;
		player.connection.send(new ServerboundContainerClickPacket(player.inventoryMenu.containerId, old, (short) -1, (byte) 0, ContainerInput.QUICK_MOVE,
				Int2ObjectMaps.emptyMap(), HashedStack.EMPTY));
	}

	private static final int CALM = 5;
	private static final int PATIENCE = 60;
	private static boolean doubtful;
	private static int waited;
	/** When something was last moved, and when the bag was last asked for, by the age of the player. */
	static int movedAt = -PATIENCE;
	private static int askedAt = -PATIENCE;

	/** What shows here may not be what the server has. It gets asked as soon as nothing is being moved. */
	static void doubt() {
		doubtful = true;
	}

	/**
	 * Once a tick. The answer shows the bag as it was when the question got there. Whatever has been moved since then looks undone
	 * for a moment, and a stop just then left the planks for some sticks lying in the grid. So it asks in between, not in the middle.
	 */
	static void ask(LocalPlayer player) {
		if (!doubtful || player.containerMenu != player.inventoryMenu || loose(player)
				|| Math.abs(player.tickCount - movedAt) < CALM && ++waited < PATIENCE) {
			return;
		}
		doubtful = false;
		waited = 0;
		askedAt = player.tickCount;
		askAnew(player);
	}

	/** The answer is still on its way, so nothing should be moved in the bag. */
	static boolean asking(LocalPlayer player, int answer) {
		int gone = player.tickCount - askedAt;
		return gone >= 0 && gone < answer;
	}

	/** Something is on the cursor or in the small grid. */
	static boolean loose(LocalPlayer player) {
		return !player.inventoryMenu.getCarried().isEmpty() || player.inventoryMenu.slots.subList(1, 5).stream().anyMatch(Slot::hasItem);
	}

	static Map<Item, Integer> contents(AbstractContainerMenu menu, Predicate<Slot> which) {
		Map<Item, Integer> contents = new HashMap<>();
		for (Slot slot : menu.slots) {
			// Pickaxes, shovels and axes are of use when they are a little worn, but only as such.
			ItemStack stack = slot.getItem();
			if (which.test(slot) && slot.hasItem() && (Bag.material(stack) || Bag.sparePickaxe(stack) || Bag.spareShovel(stack) || Bag.spareAxe(stack))) {
				contents.merge(slot.getItem().getItem(), slot.getItem().getCount(), Integer::sum);
			}
		}
		return contents;
	}
}