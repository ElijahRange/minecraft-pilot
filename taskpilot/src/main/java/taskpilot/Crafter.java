package taskpilot;

import java.util.List;
import java.util.function.Predicate;

import net.minecraft.client.player.LocalPlayer;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.inventory.AbstractCraftingMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;

/** Lays out a recipe by hand in the open crafting grid, or in the player's own small one, and takes the result. */
final class Crafter {
	/** grid: what goes in each cell, row by row, null for empty. */
	record Recipe(Predicate<ItemStack> result, int width, List<Predicate<ItemStack>> grid) {
		static Recipe of(Predicate<ItemStack> result, int width, List<Predicate<ItemStack>> grid) {
			return new Recipe(result, width, java.util.Collections.unmodifiableList(grid));
		}
	}

	private static final Predicate<ItemStack> NOTHING = null;
	private static final Predicate<ItemStack> STICK = named("stick");

	static final Recipe PLANKS = Recipe.of(Crafter::plank, 1, List.of(Crafter::log));
	static final Recipe STICKS = Recipe.of(STICK, 1, List.of(Crafter::plank, Crafter::plank));
	static final Recipe TABLE = Recipe.of(named("crafting_table"), 2, List.of(Crafter::plank, Crafter::plank, Crafter::plank, Crafter::plank));
	static final Recipe BREAD = Recipe.of(named("bread"), 3, List.of(named("wheat"), named("wheat"), named("wheat")));
	static final Recipe STONE_PICKAXE = pickaxe("stone_pickaxe", s -> s.is(ItemTags.STONE_TOOL_MATERIALS));
	static final Recipe IRON_PICKAXE = pickaxe("iron_pickaxe", named("iron_ingot"));
	static final Recipe DIAMOND_PICKAXE = pickaxe("diamond_pickaxe", named("diamond"));

	private static final int LIMIT = 300;
	private static final int CLICKS = 30;
	private static final int TRIES = 4;
	private static final int CALM = 20;

	private final LocalPlayer player;
	private final Boxes boxes;
	private Recipe recipe;
	private Slot source;
	private int ticks;
	private int before;
	private boolean taken;
	private int tries;
	/** Everything goes back into the bag before the next try. */
	private boolean clearing;

	Crafter(LocalPlayer player, Boxes boxes) {
		this.player = player;
		this.boxes = boxes;
	}

	static boolean log(ItemStack stack) {
		return stack.is(ItemTags.LOGS);
	}

	static boolean plank(ItemStack stack) {
		return stack.is(ItemTags.PLANKS);
	}

	private static Predicate<ItemStack> named(String id) {
		return s -> Bag.id(s).equals(id);
	}

	private static Recipe pickaxe(String id, Predicate<ItemStack> head) {
		return Recipe.of(named(id), 3, java.util.Arrays.asList(head, head, head, NOTHING, STICK, NOTHING, NOTHING, STICK, NOTHING));
	}

	/** Makes one batch. Call every tick with the same recipe until it stops being BUSY. */
	Hands.Result tick(Recipe wanted) {
		if (!(player.containerMenu instanceof AbstractCraftingMenu menu)) {
			recipe = null;
			return Hands.Result.FAILED;
		}
		if (wanted != recipe) {
			recipe = wanted;
			source = null;
			ticks = 0;
			taken = false;
			tries = 0;
			clearing = false;
			before = count(wanted.result);
		}
		if (++ticks > LIMIT + CLICKS * boxes.lag()) {
			return again("crafting timed out");
		}
		if (!boxes.ready()) {
			return Hands.Result.BUSY;
		}
		if (taken) {
			if (count(wanted.result) > before) {
				recipe = null;
				return Hands.Result.DONE;
			}
			return Hands.Result.BUSY;
		}
		List<Slot> grid = menu.getInputGridSlots();
		ItemStack held = menu.getCarried();
		if (clearing) {
			Slot full = grid.stream().filter(Slot::hasItem).findFirst().orElse(null);
			if (!held.isEmpty()) {
				putBack();
				return Hands.Result.BUSY;
			}
			if (full != null) {
				click(full, 0, ContainerInput.QUICK_MOVE);
				return Hands.Result.BUSY;
			}
			clearing = false;
		}
		for (int i = 0; i < grid.size(); i++) {
			Slot slot = grid.get(i);
			Predicate<ItemStack> need = need(wanted, i, menu.getGridWidth());
			if (slot.hasItem()) {
				if (need == null || !need.test(slot.getItem())) {
					click(slot, 0, ContainerInput.QUICK_MOVE);
					return Hands.Result.BUSY;
				}
				continue;
			}
			if (need == null) {
				continue;
			}
			if (held.isEmpty()) {
				source = Boxes.find(boxes.bagSlots(), need);
				if (source == null) {
					return again("nothing for cell " + i + " of the recipe");
				}
				click(source, 0, ContainerInput.PICKUP);
			} else if (need.test(held)) {
				click(slot, 1, ContainerInput.PICKUP);
			} else {
				putBack();
			}
			return Hands.Result.BUSY;
		}
		if (!held.isEmpty()) {
			putBack();
			return Hands.Result.BUSY;
		}
		Slot result = menu.getResultSlot();
		if (result.hasItem() && wanted.result.test(result.getItem())) {
			click(result, 0, ContainerInput.QUICK_MOVE);
			taken = true;
		}
		return Hands.Result.BUSY;
	}

	/**
	 * Waits for the server's answer before the next click. It answers a click that was made too early with everything as it
	 * was then, and that wipes out in the player's own game what was clicked since.
	 */
	private void click(Slot slot, int button, ContainerInput input) {
		boxes.click(slot, button, input);
		boxes.pause(boxes.lag() + 2);
	}

	/** Puts everything back and starts over, each time after a longer pause. After a few tries it gives up. */
	private Hands.Result again(String why) {
		Pilot.debug(why + ", try " + ++tries);
		if (tries >= TRIES) {
			recipe = null;
			return Hands.Result.FAILED;
		}
		clearing = true;
		taken = false;
		source = null;
		ticks = 0;
		boxes.pause(CALM * tries);
		return Hands.Result.BUSY;
	}

	private static Predicate<ItemStack> need(Recipe recipe, int cell, int gridWidth) {
		int column = cell % gridWidth;
		int index = cell / gridWidth * recipe.width + column;
		return column >= recipe.width || index >= recipe.grid.size() ? null : recipe.grid.get(index);
	}

	private void putBack() {
		Slot empty = source != null && !source.hasItem() ? source
				: boxes.bagSlots().stream().filter(s -> !s.hasItem()).findFirst().orElse(null);
		if (empty != null) {
			click(empty, 0, ContainerInput.PICKUP);
		}
	}

	private int count(Predicate<ItemStack> wanted) {
		return boxes.bagSlots().stream().map(Slot::getItem).filter(s -> !s.isEmpty() && wanted.test(s)).mapToInt(ItemStack::getCount).sum();
	}
}
