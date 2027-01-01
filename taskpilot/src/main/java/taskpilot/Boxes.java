package taskpilot;

import java.util.List;
import java.util.function.Predicate;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.inventory.AbstractCraftingMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;

/** Opens chests, crafting tables and furnaces, and clicks in them at a pace a person could. */
final class Boxes {
	private static final int CLICK_GAP = 3;
	private static final int OPEN_LIMIT = 600;
	private static final int SETTLE = 6;
	private static final int MAX_WALKS = 3;
	private static final int BAG_SLOTS = 36;
	/** Time to aim before the first click, and how long to wait for an answer before the next one. */
	private static final int AIM = 5;
	private static final int CLICK_AGAIN = 40;
	/** With another answer on its way, it waits after the last click before it touches anything in the box: as long as this one took and some more, at most this long. */
	private static final int OWED = 200;
	private static final int SPARE = 20;
	/** So long it waits for the answers to clicks on an earlier box before it clicks the next one. After that they count as lost. */
	private static final int LOST = 100;
	/** After so many ticks a click that got no answer never will. */
	private static final int NO_ANSWER = 600;

	/** Clicks the server has not answered yet: on the box it wants open now, and on earlier ones. They outlive the job. */
	private static int asked;
	private static java.lang.ref.WeakReference<LocalPlayer> asker = new java.lang.ref.WeakReference<>(null);
	private static int late;
	private static long askedAt;
	/** When it made the oldest of the clicks on this box that have no answer yet. */
	private static long firstAt;
	/** Ticks the last answer took. */
	private static int answer;
	private static final int MOST_LAG = 60;

	/** The server still owes an answer to a click on a box. */
	static boolean waits() {
		return asked + late > 0;
	}

	private final Minecraft mc;
	private final LocalPlayer player;
	private final Terrain terrain;
	private final Hands hands;
	private final Walker walker;
	private BlockPos target;
	private int ticks;
	private int settle;
	private int walks;
	private int gap;
	/** The screen that was open in the last tick. */
	private int seen;
	/** A click every tick, for moving whole boxes of stone. */
	boolean quick;

	Boxes(Minecraft mc, Terrain terrain, Hands hands, Walker walker) {
		this.mc = mc;
		this.player = terrain.player;
		this.terrain = terrain;
		this.hands = hands;
		this.walker = walker;
		if (asker.get() != player) {
			// Nobody answers clicks made in another world.
			asker = new java.lang.ref.WeakReference<>(player);
			asked = 0;
			late = 0;
		}
	}

	/** Whether the screen that is open now was opened from here. */
	boolean isOpen() {
		return target != null && player.containerMenu != player.inventoryMenu && mc.gui.screen() instanceof AbstractContainerScreen;
	}

	/**
	 * Call every tick. With lag the answer to a click can come after it has moved on to something else, and nothing would
	 * ever close that screen again. One that the player opened stays open.
	 */
	void tick() {
		if (Math.abs(terrain.level.getGameTime() - askedAt) > NO_ANSWER) {
			asked = 0;
			late = 0;
		}
		boolean open = player.containerMenu != player.inventoryMenu && mc.gui.screen() instanceof AbstractContainerScreen;
		int id = open ? player.containerMenu.containerId : 0;
		if (open && id != seen) {
			settle = SETTLE;
			if (late > 0) {
				Pilot.debug("closing a box that opened too late, wanted now: " + target);
				late--;
				player.closeContainer();
				id = 0;
			} else if (asked > 0) {
				asked--;
				answer = (int) (terrain.level.getGameTime() - firstAt);
				firstAt = askedAt;
			}
		}
		seen = id;
	}

	/** For a task that clicks a block itself: call it with every click, then the screen that comes next belongs to that task. */
	void expect(BlockPos block) {
		long now = terrain.level.getGameTime();
		if (!block.equals(target)) {
			close();
			target = block.immutable();
		}
		gap = 0;
		firstAt = asked++ == 0 ? now : firstAt;
		askedAt = now;
	}

	/** Walks up to a block and opens it. Call until it stops being BUSY. */
	Hands.Result open(BlockPos block) {
		if (!block.equals(target)) {
			close();
			target = block.immutable();
			ticks = 0;
			walks = 0;
			settle = SETTLE;
			walker.cancel();
		}
		if (isOpen()) {
			if (asked > 0 && terrain.level.getGameTime() - askedAt < Math.min(OWED, answer + SPARE)) {
				// The server may have opened it a second time already. Then it drops every click in this first screen without a word.
				return Hands.Result.BUSY;
			}
			// The contents arrive just after the screen does, all at once, and with them the first number that isn't 0.
			return settle-- > 0 && player.containerMenu.getStateId() == 0 ? Hands.Result.BUSY : Hands.Result.DONE;
		}
		settle = SETTLE;
		if (++ticks > OPEN_LIMIT) {
			return fail();
		}
		if (walker.active()) {
			return walker.tick() == Hands.Result.FAILED && walks > 1 ? fail() : Hands.Result.BUSY;
		}
		if (terrain.aimAt(block, null) == null) {
			if (++walks > MAX_WALKS) {
				return fail();
			}
			// High up in a wall of chests it is nowhere beside one, but sees it from further back.
			walker.start(walks == 1 ? PathSearch.beside(terrain, block) : PathSearch.see(terrain, block, null, true), false, null);
			return Hands.Result.BUSY;
		}
		long now = terrain.level.getGameTime();
		// With earlier answers still coming, nobody could tell which of them opens the next window.
		boolean clear = late == 0 || now - askedAt >= LOST;
		if (hands.use(block, clear && ticks >= AIM && (asked == 0 || now - askedAt >= CLICK_AGAIN))) {
			late = 0;
			firstAt = asked++ == 0 ? now : firstAt;
			askedAt = now;
		}
		return Hands.Result.BUSY;
	}

	private Hands.Result fail() {
		Pilot.debug("could not open " + target);
		walker.cancel();
		close();
		return Hands.Result.FAILED;
	}

	void close() {
		if (isOpen()) {
			player.closeContainer();
		}
		late += asked;
		asked = 0;
		target = null;
	}

	/** Puts back what is on the cursor or in the crafting grid, for when a recipe was cut short. */
	void tidy() {
		if (player.containerMenu.getCarried().isEmpty() && !(player.containerMenu instanceof AbstractCraftingMenu)) {
			return;
		}
		if (!player.containerMenu.getCarried().isEmpty()) {
			bagSlots().stream().filter(s -> !s.hasItem()).findFirst().ifPresent(s -> click(s, 0, ContainerInput.PICKUP));
		}
		if (player.containerMenu instanceof AbstractCraftingMenu crafting) {
			for (Slot slot : crafting.getInputGridSlots()) {
				if (slot.hasItem()) {
					click(slot, 0, ContainerInput.QUICK_MOVE);
				}
			}
		}
	}

	/** About how many ticks it takes until the server's answer to a click is here. */
	int lag() {
		var info = player.connection.getPlayerInfo(player.getUUID());
		return Math.clamp(Math.max(answer, info == null ? 0 : info.getLatency() / 50), 0, MOST_LAG);
	}

	/** Makes the next click wait at least this long. */
	void pause(int ticks) {
		gap = Math.max(gap, ticks);
	}

	/** Leaves a few ticks between clicks. */
	boolean ready() {
		return --gap <= 0;
	}

	void click(Slot slot, int button, ContainerInput input) {
		Pilot.debug(input + " on slot " + slot.index + " with " + slot.getItem() + ", holding " + player.containerMenu.getCarried());
		mc.gameMode.handleContainerInput(player.containerMenu.containerId, slot.index, button, input, player);
		gap = quick ? 1 : CLICK_GAP;
	}

	/** Whether some of this still fits into the box that is open. */
	boolean roomFor(ItemStack stack) {
		return boxSlots().stream().anyMatch(s -> !s.hasItem()
				|| (ItemStack.isSameItemSameComponents(s.getItem(), stack) && s.getItem().getCount() < s.getItem().getMaxStackSize()));
	}

	/** The player's own slots in whatever is open, without armour. */
	List<Slot> bagSlots() {
		return player.containerMenu.slots.stream().filter(s -> s.container == player.getInventory() && s.getContainerSlot() < BAG_SLOTS).toList();
	}

	List<Slot> boxSlots() {
		return player.containerMenu.slots.stream().filter(s -> s.container != player.getInventory()).toList();
	}

	static Slot find(List<Slot> slots, Predicate<ItemStack> wanted) {
		for (Slot slot : slots) {
			if (slot.hasItem() && wanted.test(slot.getItem())) {
				return slot;
			}
		}
		return null;
	}
}
