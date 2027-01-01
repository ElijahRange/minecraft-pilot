package taskpilot;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntList;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.tags.EnchantmentTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.inventory.EnchantmentMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.item.enchantment.EnchantmentInstance;

/**
 * Knows what the enchanting table is going to give before it is paid for. Everything there comes out of one number that the server draws
 * anew after each enchantment. It sends half of that number along, and the costs and hints it shows only fit very few of the other halves.
 */
final class Oracle {
	private static final int HALF = 1 << 16;
	private static final int OPTIONS = 3;
	private static final int SAMPLES = 3000;
	/** Rarer than this isn't worth waiting for. */
	private static final double RAREST = 1.0 / 400;
	/** So many numbers may fit and still be looked at one by one. */
	static final int FEW = 24;

	/** What one of the three buttons costs and gives. */
	record Offer(int cost, List<EnchantmentInstance> gives) {}

	private record Key(Holder<Enchantment> enchantment, int level) {}

	private final Registry<Enchantment> registry;
	private final List<Holder<Enchantment>> pool;
	private final RandomSource random = RandomSource.create();
	/** The numbers that still fit, or null as long as nothing has been seen. */
	private IntList seeds;
	private short half;
	/** How often one new number offers this in a book, on any of the three buttons. */
	private Map<Key, Double> odds;

	Oracle(Registry<Enchantment> registry) {
		this.registry = registry;
		List<Holder<Enchantment>> pool = new ArrayList<>();
		// In the order of the server, because the order counts.
		registry.get(EnchantmentTags.IN_ENCHANTING_TABLE).ifPresent(tag -> tag.forEach(pool::add));
		this.pool = pool;
	}

	void forget() {
		seeds = null;
	}

	int fitting() {
		return seeds == null ? 0 : seeds.size();
	}

	IntList seeds() {
		return seeds;
	}

	/** Looks at what the table shows for the item that is in it. Returns false when no number fits, so something is not as it should be. */
	boolean read(EnchantmentMenu menu, ItemStack item, int shelves) {
		short seen = (short) menu.getEnchantmentSeed();
		if (seeds == null || seen != half) {
			half = seen;
			seeds = null;
		}
		IntList left = new IntArrayList();
		int count = seeds == null ? HALF : seeds.size();
		for (int i = 0; i < count; i++) {
			int seed = seeds == null ? i << 16 | seen & 0xFFFF : seeds.getInt(i);
			if (fits(seed, menu, item, shelves)) {
				left.add(seed);
			}
		}
		Pilot.debug("oracle: " + left.size() + " of " + count + " numbers fit " + Bag.id(item) + " with costs " + java.util.Arrays.toString(menu.costs));
		seeds = left;
		return !left.isEmpty();
	}

	private boolean fits(int seed, EnchantmentMenu menu, ItemStack item, int shelves) {
		int[] costs = costs(seed, item, shelves);
		if (!java.util.Arrays.equals(costs, menu.costs)) {
			return false;
		}
		for (int option = 0; option < OPTIONS; option++) {
			if (costs[option] == 0) {
				continue;
			}
			List<EnchantmentInstance> gives = gives(seed, item, option, costs[option]);
			if (gives.isEmpty()) {
				if (menu.enchantClue[option] >= 0) {
					return false;
				}
				continue;
			}
			EnchantmentInstance hint = gives.get(random.nextInt(gives.size()));
			if (hint.level() != menu.levelClue[option] || registry.asHolderIdMap().getId(hint.enchantment()) != menu.enchantClue[option]) {
				return false;
			}
		}
		return true;
	}

	/** Draws from the number in the same order as the server does. */
	private int[] costs(int seed, ItemStack item, int shelves) {
		random.setSeed(seed);
		int[] costs = new int[OPTIONS];
		for (int option = 0; option < OPTIONS; option++) {
			costs[option] = EnchantmentHelper.getEnchantmentCost(random, option, shelves, item);
			if (costs[option] < option + 1) {
				costs[option] = 0;
			}
		}
		return costs;
	}

	private List<EnchantmentInstance> gives(int seed, ItemStack item, int option, int cost) {
		random.setSeed(seed + option);
		List<EnchantmentInstance> gives = EnchantmentHelper.selectEnchantment(random, item, cost, pool.stream());
		if (item.is(Items.BOOK) && gives.size() > 1) {
			gives.remove(random.nextInt(gives.size()));
		}
		return gives;
	}

	List<Offer> offers(int seed, ItemStack item, int shelves) {
		int[] costs = costs(seed, item, shelves);
		List<Offer> offers = new ArrayList<>();
		for (int option = 0; option < OPTIONS; option++) {
			offers.add(new Offer(costs[option], costs[option] == 0 ? List.of() : gives(seed, item, option, costs[option])));
		}
		return offers;
	}

	/** All it can say when it can't foresee anything: the hint is one of the things that come. */
	EnchantmentInstance hint(EnchantmentMenu menu, int option) {
		Holder<Enchantment> enchantment = menu.enchantClue[option] < 0 ? null : registry.asHolderIdMap().byId(menu.enchantClue[option]);
		return enchantment == null ? null : new EnchantmentInstance(enchantment, menu.levelClue[option]);
	}

	/** How many new numbers it takes on average until a book with this comes up, or 0 when the table never gives it. */
	double wait(Holder<Enchantment> enchantment, int level) {
		if (odds == null) {
			sample();
		}
		double share = odds.getOrDefault(new Key(enchantment, level), 0.0);
		return share < RAREST ? 0 : 1 / share;
	}

	/** What a level 30 book costs more than getting rid of a draw, and one more go on the anvil, both counted in draws. */
	private static final double BOOK = 7;
	private static final double ANVIL = 4;

	/**
	 * How many draws it takes about to get from one level to the full one with books. Two books one level lower make a full one as well, and
	 * for some that is five times quicker. Infinite when the table can't do it.
	 */
	double price(Holder<Enchantment> enchantment, int full, int has) {
		if (has >= full) {
			return 0;
		}
		double whole = book(enchantment, full);
		if (full == 1) {
			return whole;
		}
		double half = book(enchantment, full - 1);
		return has == full - 1 ? half : Math.min(whole, 2 * half + ANVIL);
	}

	private double book(Holder<Enchantment> enchantment, int level) {
		double wait = wait(enchantment, level);
		return wait == 0 ? Double.POSITIVE_INFINITY : wait + BOOK;
	}

	private void sample() {
		Map<Key, Integer> seen = new HashMap<>();
		ItemStack book = new ItemStack(Items.BOOK);
		RandomSource draw = RandomSource.create();
		for (int i = 0; i < SAMPLES; i++) {
			Map<Holder<Enchantment>, Integer> best = new HashMap<>();
			for (Offer offer : offers(draw.nextInt(), book, 15)) {
				offer.gives.forEach(gift -> best.merge(gift.enchantment(), gift.level(), Math::max));
			}
			best.forEach((enchantment, level) -> {
				for (int l = 1; l <= level; l++) {
					seen.merge(new Key(enchantment, l), 1, Integer::sum);
				}
			});
		}
		odds = new HashMap<>();
		seen.forEach((key, count) -> odds.put(key, (double) count / SAMPLES));
	}
}
