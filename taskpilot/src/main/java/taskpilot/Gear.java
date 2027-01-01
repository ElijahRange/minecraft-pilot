package taskpilot;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.component.DataComponents;
import net.minecraft.resources.ResourceKey;
import net.minecraft.tags.EnchantmentTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.item.enchantment.ItemEnchantments;

/** What a finished set of gear looks like, and which of the player's things become one. */
final class Gear {
	/** In the order in which they get done. The sword does the work here, so it comes first. */
	enum Kind {
		SWORD("sword", ItemTags.SWORDS, null),
		HELMET("helmet", ItemTags.HEAD_ARMOR, EquipmentSlot.HEAD),
		CHESTPLATE("chestplate", ItemTags.CHEST_ARMOR, EquipmentSlot.CHEST),
		LEGGINGS("leggings", ItemTags.LEG_ARMOR, EquipmentSlot.LEGS),
		BOOTS("boots", ItemTags.FOOT_ARMOR, EquipmentSlot.FEET),
		PICKAXE("pickaxe with Fortune", ItemTags.PICKAXES, null),
		SILK("pickaxe with Silk Touch", ItemTags.PICKAXES, null),
		AXE("axe", ItemTags.AXES, null),
		SHOVEL("shovel", ItemTags.SHOVELS, null),
		HOE("hoe", ItemTags.HOES, null);

		final String title;
		final TagKey<Item> tag;
		/** Where it is worn, or null. */
		final EquipmentSlot slot;

		Kind(String title, TagKey<Item> tag, EquipmentSlot slot) {
			this.title = title;
			this.tag = tag;
			this.slot = slot;
		}
	}

	/** On until switched off, like every setting. */
	private static final String PLAIN = "plainenchants";
	private static final int FULL = 10;
	private static final int CONFLICT = 15;
	private static final int MATERIAL = 1000;

	private final Registry<Enchantment> registry;
	private final boolean extras;
	/** Whether there is a grindstone to take something off again. */
	boolean grinds = true;

	Gear(Registry<Enchantment> registry) {
		this.registry = registry;
		this.extras = extras();
	}

	/** Thorns wears the armor down and Knockback pushes away what one wants to hit, so both are off unless somebody asks for them. */
	static boolean extras() {
		return !Tricks.setting(PLAIN);
	}

	static boolean extras(boolean on) {
		return Tricks.set(PLAIN, !on);
	}

	static String extrasText() {
		return "Thorns III on armor and Knockback II on the sword are " + (extras() ? "wanted" : "left out");
	}

	Holder<Enchantment> of(ResourceKey<Enchantment> key) {
		return registry.getOrThrow(key);
	}

	private Map<Holder<Enchantment>, Integer> wishes(Kind kind, ItemStack stack) {
		Map<ResourceKey<Enchantment>, Integer> keys = new LinkedHashMap<>();
		switch (kind) {
			case SWORD -> {
				keys.put(Enchantments.SHARPNESS, 5);
				keys.put(Enchantments.LOOTING, 3);
				keys.put(Enchantments.SWEEPING_EDGE, 3);
				keys.put(Enchantments.FIRE_ASPECT, 2);
				if (extras) {
					keys.put(Enchantments.KNOCKBACK, 2);
				}
			}
			case HELMET, CHESTPLATE, LEGGINGS, BOOTS -> {
				keys.put(Enchantments.PROTECTION, 4);
				if (kind == Kind.HELMET) {
					keys.put(Enchantments.RESPIRATION, 3);
					keys.put(Enchantments.AQUA_AFFINITY, 1);
				} else if (kind == Kind.LEGGINGS) {
					keys.put(Enchantments.SWIFT_SNEAK, 3);
				} else if (kind == Kind.BOOTS) {
					keys.put(Enchantments.DEPTH_STRIDER, 3);
					keys.put(Enchantments.FEATHER_FALLING, 4);
					keys.put(Enchantments.SOUL_SPEED, 3);
				}
				if (extras) {
					keys.put(Enchantments.THORNS, 3);
				}
			}
			default -> {
				keys.put(Enchantments.EFFICIENCY, 5);
				if (kind == Kind.AXE) {
					keys.put(Enchantments.SHARPNESS, 5);
				}
				boolean silk = kind == Kind.SILK || kind == Kind.SHOVEL;
				if (kind == Kind.AXE || kind == Kind.SHOVEL || kind == Kind.HOE) {
					// Either is fine on these, so what is on there already stays.
					silk = level(stack, of(Enchantments.SILK_TOUCH)) > 0 || silk && level(stack, of(Enchantments.FORTUNE)) == 0;
				}
				keys.put(silk ? Enchantments.SILK_TOUCH : Enchantments.FORTUNE, silk ? 1 : 3);
			}
		}
		keys.put(Enchantments.UNBREAKING, 3);
		keys.put(Enchantments.MENDING, 1);
		Map<Holder<Enchantment>, Integer> wishes = new LinkedHashMap<>();
		keys.forEach((key, level) -> wishes.put(of(key), level));
		return wishes;
	}

	static int level(ItemStack stack, Holder<Enchantment> enchantment) {
		return enchantments(stack).getLevel(enchantment);
	}

	/** Also what is stored in a book. */
	static ItemEnchantments enchantments(ItemStack stack) {
		return EnchantmentHelper.getEnchantmentsForCrafting(stack);
	}

	static Map<Holder<Enchantment>, Integer> levels(ItemStack stack) {
		Map<Holder<Enchantment>, Integer> levels = new LinkedHashMap<>();
		for (var entry : enchantments(stack).entrySet()) {
			levels.put(entry.getKey(), entry.getIntValue());
		}
		return levels;
	}

	static int repairCost(ItemStack stack) {
		return stack.getOrDefault(DataComponents.REPAIR_COST, 0);
	}

	/** The same thing for this job, however worn it is by now. */
	static boolean same(ItemStack a, ItemStack b) {
		if (Packer.box(a)) {
			return ItemStack.isSameItemSameComponents(a, b);
		}
		return !a.isEmpty() && ItemStack.isSameItem(a, b) && enchantments(a).equals(enchantments(b)) && repairCost(a) == repairCost(b)
				&& java.util.Objects.equals(a.get(DataComponents.CUSTOM_NAME), b.get(DataComponents.CUSTOM_NAME));
	}

	static String name(Holder<Enchantment> enchantment, int level) {
		return Enchantment.getFullname(enchantment, level).getString();
	}

	static String names(Map<Holder<Enchantment>, Integer> enchantments) {
		return String.join(", ", enchantments.entrySet().stream().map(e -> name(e.getKey(), e.getValue())).toList());
	}

	/** Diamond and netherite only. Nobody wants a finished set of iron. */
	private static int material(ItemStack stack) {
		String id = Bag.id(stack);
		return id.startsWith("netherite_") ? 2 : id.startsWith("diamond_") ? 1 : 0;
	}

	static boolean gear(ItemStack stack) {
		return !stack.isEmpty() && material(stack) > 0 && java.util.Arrays.stream(Kind.values()).anyMatch(kind -> stack.is(kind.tag));
	}

	/** place: anything the caller finds it by again. */
	record Found(ItemStack stack, int place, boolean worn) {}

	final class Piece {
		final Kind kind;
		final ItemStack stack;
		final int place;
		final boolean worn;
		final Map<Holder<Enchantment>, Integer> wishes;
		/** Shuts out something better, and stays on all the same because no table gives back what else is on there. */
		final Holder<Enchantment> stuck;

		private Piece(Kind kind, Found found) {
			this.kind = kind;
			this.stack = found.stack;
			this.place = found.place;
			this.worn = found.worn;
			this.wishes = wishes(kind, stack);
			this.stuck = wipes() ? null : conflict();
			if (stuck != null) {
				List<Holder<Enchantment>> stay = enchantments(stack).keySet().stream().filter(has -> !wishes.containsKey(has)).toList();
				wishes.keySet().removeIf(wish -> stay.stream().anyMatch(has -> !Enchantment.areCompatible(has, wish)));
			}
		}

		int has(Holder<Enchantment> enchantment) {
			return level(stack, enchantment);
		}

		Map<Holder<Enchantment>, Integer> missing() {
			Map<Holder<Enchantment>, Integer> missing = new LinkedHashMap<>();
			wishes.forEach((enchantment, level) -> {
				if (has(enchantment) < level) {
					missing.put(enchantment, level);
				}
			});
			return missing;
		}

		/** Nothing on it yet, so the table takes it. */
		boolean blank() {
			return stack.isEnchantable();
		}

		/** Something on it that keeps a wish from ever coming true, or null. */
		Holder<Enchantment> conflict() {
			for (Holder<Enchantment> has : enchantments(stack).keySet()) {
				if (!wishes.containsKey(has) && wishes.keySet().stream().anyMatch(wish -> !Enchantment.areCompatible(has, wish))) {
					return has;
				}
			}
			return null;
		}

		/** Whether the grindstone may have it. What no table gives back stays on, even if that means the piece never gets finished. */
		boolean wipes() {
			List<Holder<Enchantment>> own = enchantments(stack).keySet().stream().filter(has -> !has.is(EnchantmentTags.CURSE)).toList();
			return grinds && !bound() && !own.isEmpty() && own.stream().noneMatch(has -> has.is(EnchantmentTags.TREASURE));
		}

		/** Only leftovers on it: a new start at the table is cheaper than books on top of them. */
		boolean poor() {
			return !blank() && wishes.entrySet().stream().noneMatch(wish -> has(wish.getKey()) >= Math.max(1, wish.getValue() - 1));
		}

		/** It can't be taken off. */
		boolean bound() {
			return worn && enchantments(stack).keySet().stream().anyMatch(has -> has.is(Enchantments.BINDING_CURSE));
		}

		private int progress() {
			int sum = conflict() == null && stuck == null ? 0 : -CONFLICT;
			for (var wish : wishes.entrySet()) {
				int has = has(wish.getKey());
				sum += has >= wish.getValue() ? FULL : has > 0 ? FULL / 2 * has / wish.getValue() : 0;
			}
			return sum;
		}

		private double worth() {
			double wear = stack.isDamageableItem() ? (double) stack.getDamageValue() / stack.getMaxDamage() : 0;
			return material(stack) * MATERIAL + progress() * FULL + (worn ? 3 : 0) - wear;
		}

		String title() {
			return (material(stack) == 2 ? "netherite " : "diamond ") + kind.title;
		}

		boolean done() {
			return missing().isEmpty();
		}
	}

	/** The one best thing for every kind. */
	List<Piece> choose(List<Found> all) {
		return choose(all, true);
	}

	/** two: a pickaxe of each sort, if there are two. */
	List<Piece> choose(List<Found> all, boolean two) {
		List<Piece> chosen = new ArrayList<>();
		for (Kind kind : Kind.values()) {
			if (kind == Kind.PICKAXE) {
				chosen.addAll(pickaxes(all, two));
			} else if (kind != Kind.SILK) {
				Piece best = best(kind, all, found -> true);
				if (best != null) {
					chosen.add(best);
				}
			}
		}
		return chosen;
	}

	private Piece best(Kind kind, List<Found> all, Predicate<Found> which) {
		Piece best = null;
		for (Found found : all) {
			if (material(found.stack) > 0 && found.stack.is(kind.tag) && which.test(found)) {
				Piece piece = new Piece(kind, found);
				if (best == null || piece.worth() > best.worth()) {
					best = piece;
				}
			}
		}
		return best;
	}

	/** Two of them, each for what it is closer to. */
	private List<Piece> pickaxes(List<Found> all, boolean two) {
		Piece fortune = best(Kind.PICKAXE, all, found -> true);
		if (fortune == null) {
			return List.of();
		}
		Piece silk = best(Kind.SILK, all, found -> found.place != fortune.place);
		Piece silkFirst = best(Kind.SILK, all, found -> true);
		Piece fortuneThen = best(Kind.PICKAXE, all, found -> found.place != silkFirst.place);
		if (!two || silk == null || fortuneThen == null) {
			// Only one.
			return List.of(silkFirst.worth() > fortune.worth() ? silkFirst : fortune);
		}
		return fortune.worth() + silk.worth() >= silkFirst.worth() + fortuneThen.worth() ? List.of(fortune, silk) : List.of(fortuneThen, silkFirst);
	}
}
