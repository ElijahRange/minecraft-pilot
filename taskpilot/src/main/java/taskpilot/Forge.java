package taskpilot;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import net.minecraft.core.Holder;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.Enchantment;

/** Which books a piece needs, and in which order they go together on the anvil for the least experience. */
final class Forge {
	/** From 40 levels on the anvil says that it is too expensive. */
	static final int MOST = 39;
	/** Every book more takes three times as long to think about, and nothing here needs so many. */
	private static final int MOST_BOOKS = 8;

	private Forge() { }

	// ---- Which books ----

	/** has: what it is at with the books that are there already. */
	record Need(Gear.Piece piece, Holder<Enchantment> enchantment, int full, int has) {
		/** What it is at with one more book. Everything lower than one below the full level is no help. */
		int with(int level) {
			return level >= full || level == full - 1 && has == full - 1 ? full : level == full - 1 && level > 0 ? level : has;
		}
	}

	/**
	 * chosen: what goes onto the piece. pairs: two each of those that make one full book. held: half of a pair, no use for anything yet. open: what no book here gives. needs: the books that
	 * would.
	 */
	record Cover(List<ItemStack> chosen, List<ItemStack[]> pairs, List<ItemStack> held, Map<Holder<Enchantment>, Integer> open, List<Need> needs) {}

	/** Whether everything in a book that would go onto the piece is wanted there, and something of it is. */
	static boolean suits(Map<Holder<Enchantment>, Integer> book, Gear.Piece piece) {
		boolean helps = false;
		for (var entry : book.entrySet()) {
			if (entry.getKey().value().canEnchant(piece.stack)) {
				if (!piece.wishes.containsKey(entry.getKey())) {
					return false;
				}
				helps = true;
			}
		}
		return helps;
	}

	/** What comes of putting these levels of the same thing together one after the other. */
	private static int reach(int has, List<Integer> more, int most) {
		for (int level : more.stream().sorted().toList()) {
			has = Math.min(most, has == level ? has + 1 : Math.max(has, level));
		}
		return has;
	}

	static Cover cover(Gear.Piece piece, List<ItemStack> books, Oracle oracle) {
		List<ItemStack> free = new ArrayList<>(books.stream().filter(book -> suits(Gear.levels(book), piece)).toList());
		List<ItemStack> chosen = new ArrayList<>();
		List<ItemStack> held = new ArrayList<>();
		List<ItemStack[]> pairs = new ArrayList<>();
		Map<Holder<Enchantment>, Integer> open = new LinkedHashMap<>();
		List<Need> needs = new ArrayList<>();
		Map<Holder<Enchantment>, Integer> missing = piece.missing();
		for (var wish : missing.entrySet()) {
			Holder<Enchantment> enchantment = wish.getKey();
			int full = wish.getValue();
			int has = reach(piece.has(enchantment), chosen.stream().map(book -> Gear.level(book, enchantment)).filter(level -> level > 0).toList(), full);
			if (has >= full) {
				continue;
			}
			int enough = has > 0 && has == full - 1 ? full - 1 : full;
			ItemStack one = best(free, enchantment, enough, missing);
			if (one != null) {
				chosen.add(one);
				free.remove(one);
				continue;
			}
			ItemStack half = enough == full && full > 1 ? best(free, enchantment, full - 1, missing) : null;
			ItemStack other = null;
			if (half != null) {
				free.remove(half);
				other = best(free, enchantment, full - 1, missing);
			}
			if (other != null) {
				chosen.add(half);
				chosen.add(other);
				pairs.add(new ItemStack[] {half, other});
				free.remove(other);
				continue;
			}
			if (half != null) {
				held.add(half);
			}
			open.put(enchantment, full);
			if (Double.isFinite(oracle.price(enchantment, full, half != null ? full - 1 : has))) {
				needs.add(new Need(piece, enchantment, full, half != null ? full - 1 : has));
			}
		}
		return new Cover(chosen, pairs, held, open, needs);
	}

	/** The one that helps with most besides, and of those the one that has been on an anvil least. */
	private static ItemStack best(List<ItemStack> books, Holder<Enchantment> enchantment, int level, Map<Holder<Enchantment>, Integer> missing) {
		return books.stream().filter(book -> Gear.level(book, enchantment) >= level)
				.max(Comparator.<ItemStack>comparingInt(book -> (int) missing.entrySet().stream().filter(wish -> Gear.level(book, wish.getKey()) >= wish.getValue()).count())
						.thenComparingInt(book -> -Gear.repairCost(book))
						.thenComparingInt(book -> -Gear.levels(book).size()))
				.orElse(null);
	}

	// ---- In which order ----

	record Step(ItemStack left, ItemStack right, int cost, Map<Holder<Enchantment>, Integer> makes) {}

	/** leaf: a thing as it is now, or null for what comes of left and right. */
	private record Node(int repair, long points, int cost, ItemStack leaf, Node left, Node right, int mask) {}

	/** What a merge makes, and what it costs besides the price for earlier work. Null when it does nothing. */
	private record Merge(Map<Holder<Enchantment>, Integer> makes, int cost) {}

	/** The same rules as in the game. piece: what lies on the left, or null when that is a book. */
	private static Merge merge(Map<Holder<Enchantment>, Integer> left, Map<Holder<Enchantment>, Integer> right, ItemStack piece) {
		Map<Holder<Enchantment>, Integer> makes = new LinkedHashMap<>(left);
		int cost = 0;
		boolean any = false;
		for (var entry : right.entrySet()) {
			Holder<Enchantment> enchantment = entry.getKey();
			boolean goes = piece == null || enchantment.value().canEnchant(piece);
			for (Holder<Enchantment> there : makes.keySet()) {
				if (!there.equals(enchantment) && !Enchantment.areCompatible(there, enchantment)) {
					if (piece == null) {
						// One of the two would be lost.
						return null;
					}
					goes = false;
					cost++;
				}
			}
			if (!goes) {
				continue;
			}
			any = true;
			int has = makes.getOrDefault(enchantment, 0);
			int level = Math.min(enchantment.value().getMaxLevel(), has == entry.getValue() ? has + 1 : Math.max(has, entry.getValue()));
			makes.put(enchantment, level);
			cost += Math.max(1, enchantment.value().getAnvilCost() / 2) * level;
		}
		return any ? new Merge(makes, cost) : null;
	}

	/** Two books into one, or null when something would be lost that way. */
	static Step join(ItemStack[] pair) {
		Merge merge = merge(Gear.levels(pair[0]), Gear.levels(pair[1]), null);
		int cost = merge == null ? 0 : merge.cost + Gear.repairCost(pair[0]) + Gear.repairCost(pair[1]);
		return merge == null || cost > MOST ? null : new Step(pair[0], pair[1], cost, merge.makes);
	}

	/** Experience it takes to get to a level from nothing, which is what a merge costs when it is paid right then. */
	static long points(int level) {
		return level <= 16 ? (long) level * level + 6L * level : level <= 31 ? Math.round(2.5 * level * level - 40.5 * level + 360) : Math.round(4.5 * level * level - 162.5 * level + 2220);
	}

	/** Everything that can go on the anvil right now on the best way to the finished piece, or an empty list when there is no way. */
	static List<Step> plan(ItemStack piece, List<ItemStack> books) {
		if (books.isEmpty()) {
			return List.of();
		}
		if (books.size() > MOST_BOOKS) {
			// The rest goes on afterwards.
			return plan(piece, books.subList(0, MOST_BOOKS));
		}
		int count = books.size() + 1;
		List<ItemStack> things = new ArrayList<>(List.of(piece));
		things.addAll(books);
		int all = (1 << count) - 1;
		List<Map<Holder<Enchantment>, Integer>> has = new ArrayList<>();
		List<List<Node>> best = new ArrayList<>();
		for (int mask = 0; mask <= all; mask++) {
			has.add(null);
			best.add(new ArrayList<>());
		}
		for (int i = 0; i < count; i++) {
			has.set(1 << i, Gear.levels(things.get(i)));
			best.get(1 << i).add(new Node(Gear.repairCost(things.get(i)), 0, 0, things.get(i), null, null, 1 << i));
		}
		for (int mask = 1; mask <= all; mask++) {
			if (Integer.bitCount(mask) < 2) {
				continue;
			}
			// The piece is the first thing and can only lie on the left.
			boolean withPiece = (mask & 1) != 0;
			for (int left = (mask - 1) & mask; left > 0; left = (left - 1) & mask) {
				int right = mask ^ left;
				if (withPiece && (left & 1) == 0 || best.get(left).isEmpty() || best.get(right).isEmpty()) {
					continue;
				}
				Merge merge = merge(has.get(left), has.get(right), withPiece ? piece : null);
				if (merge == null) {
					continue;
				}
				for (Node a : best.get(left)) {
					for (Node b : best.get(right)) {
						int cost = merge.cost + a.repair + b.repair;
						if (cost <= MOST) {
							has.set(mask, merge.makes);
							add(best.get(mask), new Node(2 * Math.max(a.repair, b.repair) + 1, a.points + b.points + points(cost), cost, null, a, b, mask));
						}
					}
				}
			}
		}
		Node cheapest = best.get(all).stream().min(Comparator.comparingLong(Node::points)).orElse(null);
		List<Step> ready = new ArrayList<>();
		if (cheapest != null) {
			collect(cheapest, has, ready);
		}
		return ready;
	}

	/** Keeps only what is either cheaper or has less work behind it than everything else. */
	private static void add(List<Node> nodes, Node node) {
		if (nodes.stream().anyMatch(n -> n.repair <= node.repair && n.points <= node.points)) {
			return;
		}
		nodes.removeIf(n -> n.repair >= node.repair && n.points >= node.points);
		nodes.add(node);
	}

	private static void collect(Node node, List<Map<Holder<Enchantment>, Integer>> has, List<Step> ready) {
		if (node.leaf != null) {
			return;
		}
		if (node.left.leaf != null && node.right.leaf != null) {
			ready.add(new Step(node.left.leaf, node.right.leaf, node.cost, has.get(node.mask)));
			return;
		}
		collect(node.left, has, ready);
		collect(node.right, has, ready);
	}
}
