package schematicpilot;

import java.util.List;

import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.AbstractCraftingMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;

/** Crafts one recipe a number of times by filling the grid slot by slot. */
final class CraftTask extends Task {
	private static final int RESULT_WAIT = 60;
	private static final int SYNC_WAIT = 20;
	private static final int MAX_BATCH = 64;

	static final String FULL = "Inventory is full.";

	private enum Stage { OPEN, FILL, RESULT, TAKE, EMPTY }

	private final Supply.Batch batch;
	private final Slots slots;
	private final Station table;
	private final Item result;
	private final int before;
	private Stage stage = Stage.OPEN;
	private int left;
	private int now;
	private int expected;
	private int waited;
	private boolean squeezed;

	CraftTask(Pilot pilot, Supply.Batch batch) {
		super(pilot);
		this.batch = batch;
		this.left = batch.times();
		this.result = batch.recipe().result();
		this.slots = new Slots(pilot.mc);
		this.before = bag.count(s -> s.is(result));
		this.table = batch.recipe().needsTable() ? new Station(pilot, p -> terrain.state(p).is(Blocks.CRAFTING_TABLE) && !pilot.site.test(p),
				Items.CRAFTING_TABLE) : null;
	}

	@Override
	String status() {
		return "Crafting " + Rules.name(result) + ", " + left * batch.recipe().count() + " to go";
	}

	@Override
	boolean usesScreen() {
		return table != null;
	}

	private AbstractContainerMenu menu() {
		return table == null ? terrain.player.inventoryMenu : terrain.player.containerMenu;
	}

	@Override
	void tick() {
		if (table == null && Slots.asking(terrain.player, bag.answer())) {
			return;
		}
		if (stage != Stage.OPEN && !(menu() instanceof AbstractCraftingMenu)) {
			// Something closed the window, such as a mob attack.
			slots.reset();
			stage = Stage.OPEN;
		}
		switch (stage) {
			case OPEN -> {
				if (table != null) {
					switch (table.tick()) {
						case FAILED -> finish("Could not use a crafting table.");
						case OPEN -> next();
						default -> { }
					}
				} else if (terrain.player.containerMenu == terrain.player.inventoryMenu) {
					next();
				}
			}
			case FILL -> {
				if (!slots.tick()) {
					stage = Stage.RESULT;
					waited = 0;
				}
			}
			case EMPTY -> {
				if (!slots.tick()) {
					next();
				}
			}
			case RESULT -> {
				if (menu().getSlot(0).getItem().is(result)) {
					slots.reset();
					expected = bag.count(s -> s.is(result)) + now * batch.recipe().count();
					slots.shift(0);
					slots.tick();
					stage = Stage.TAKE;
					waited = 0;
				} else if (++waited > RESULT_WAIT) {
					close();
					finish("Crafting " + Rules.name(result) + " did not work here.");
				}
			}
			case TAKE -> {
				if (menu().getSlot(0).hasItem() && ++waited < RESULT_WAIT) {
					if (waited % 10 == 0) {
						slots.shift(0);
						slots.tick();
					}
					return;
				}
				// Only the first one shows until the server has sent the rest, and the next plan needs to know about all.
				if (bag.count(s -> s.is(result)) < expected && ++waited < SYNC_WAIT) {
					return;
				}
				if (menu().getSlot(0).getItem().is(result) && bag.full()) {
					close();
					finish(FULL + " Made " + (bag.count(s -> s.is(result)) - before) + " " + Rules.name(result) + ".");
					return;
				}
				left -= now;
				stage = Stage.EMPTY;
				empty();
			}
		}
	}

	/** Takes what is left in the grid back out, such as empty buckets. */
	private void empty() {
		slots.reset();
		int cells = table == null ? 4 : 9;
		for (int slot = 1; slot <= cells; slot++) {
			if (menu().getSlot(slot).hasItem()) {
				slots.shift(slot);
			}
		}
	}

	private void next() {
		if (left <= 0) {
			close();
			finish("Done: made " + (bag.count(s -> s.is(result)) - before) + " " + Rules.name(result) + ".");
			return;
		}
		fill(left);
	}

	private void fill(int most) {
		slots.reset();
		now = Math.min(MAX_BATCH, most);
		for (Item option : batch.options()) {
			if (option != null) {
				now = Math.min(now, option.getDefaultMaxStackSize());
			}
		}
		int gridWidth = table == null ? 2 : 3;
		for (int i = 0; i < batch.options().size(); i++) {
			Item option = batch.options().get(i);
			int slot = 1 + i / batch.recipe().width() * gridWidth + i % batch.recipe().width();
			if (option != null && slots.put(menu(), option, slot, now) > 0) {
				close();
				finish("Ran out of " + Rules.name(option) + " while crafting.");
				return;
			}
		}
		// What does not fit would end up on the ground, so make no more than there is room for.
		int fits = (bag.room(result) + slots.freed() * result.getDefaultMaxStackSize()) / batch.recipe().count();
		if (fits < now) {
			List<Item> kinds = batch.options().stream().filter(o -> o != null).toList();
			int stack = bag.count(s -> s.is(kinds.getFirst()) && Bag.material(s));
			if (fits == 0 && !squeezed && kinds.size() == 1 && stack * batch.recipe().count() <= result.getDefaultMaxStackSize()) {
				// Using up a whole small stack makes the room that is needed for the result.
				squeezed = true;
				left = Math.max(left, stack);
			} else if (fits == 0) {
				close();
				finish(FULL + " There is no room for " + Rules.name(result) + ".");
				return;
			}
			fill(fits == 0 ? left : fits);
			return;
		}
		stage = Stage.FILL;
	}

	private void close() {
		slots.reset();
		if (table != null) {
			terrain.player.closeContainer();
			return;
		}
		for (int slot = 1; slot <= 4; slot++) {
			if (menu().getSlot(slot).hasItem()) {
				slots.shift(slot);
			}
		}
		slots.tick();
	}
}