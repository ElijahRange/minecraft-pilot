package taskpilot;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

import it.unimi.dsi.fastutil.ints.IntList;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Enderman;
import net.minecraft.world.inventory.AnvilMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.EnchantmentMenu;
import net.minecraft.world.inventory.GrindstoneMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.EnchantmentInstance;
import net.minecraft.world.level.block.BarrelBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.EnchantingTableBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.phys.Vec3;

/**
 * Stands at an enderman farm, kills what comes within reach, and spends the experience at the enchanting table, the anvil and the
 * grindstone around it until the player's gear has everything on it that it can have. Then it goes on with the gear in the chest, one set
 * after the other, and packs each finished set into a shulker box of its own. Never leaves its place.
 */
final class EnchantTask extends Task {
	private enum Stage { LOOK, PLAN, FIGHT, TABLE, ANVIL, GRIND, FETCH, STASH, PACK, PICK_UP, ANVIL_ANEW, DRESS }

	static final String HELP = "/pilot enchant - see what your gear still lacks. /pilot enchant start - stand here at your enderman farm, kill what comes within reach and max your gear, then every set of gear in the chest, each into an empty shulker box of its own. Needs a table with 15 bookshelves, an anvil and better also a grindstone and a chest within reach";

	private static final int AROUND = 6;
	private static final int SHELVES = 15;
	private static final int BAG = 36;
	private static final int BEST_COST = 30;
	private static final int OPTIONS = 3;
	/** It has to be able to put down what lies in a table or an anvil. */
	private static final int SPARE = 4;
	private static final int LAPIS = 64;
	/** A bit more than one piece took in the test games. How much it is depends on luck. */
	private static final int LAPIS_A_PIECE = 60;
	private static final int PLAIN = 24;
	private static final int FOOD = 8;
	private static final int PEARLS = 16;
	/** Slots in the chests that no pearls go into. A farm brings hundreds of stacks, and then there would be no room for the finished sets. */
	private static final int KEEP_FREE = 12;
	/** With fewer empty slots in bag and chests together it collects no more books for later sets. */
	private static final int TIGHT = 18;
	/** How far away it still goes for a piece of gear that fell down here, and for how long. */
	private static final double DROPPED = 6;
	private static final int PICK_UP = 300;
	private static final int ASK_AGAIN = 20;
	/** Ticks without a change before it believes what a menu shows, besides the lag. */
	private static final int STEADY = 3;
	private static final int MENU_LIMIT = 100;
	private static final int FAILURES = 5;
	private static final int SETTLE = 4;
	private static final int BREATHER = 100;
	/** Sees whether somebody has put something into the chest meanwhile. */
	private static final int LOOK_AGAIN = 200;
	/** What a hand reaches, for when the longer one is switched off. */
	private static final double SHORT = 2.9;
	private static final float CHARGED = 0.95f;
	private static final float LEAST_HEALTH = 8;
	private static final float HURT = 12;
	private static final double DRIFT = 0.9;
	private static final int DRIFTED = 20;
	private static final int QUIET = 1200;
	private static final int GIVE_UP = 12000;
	/** What it takes to get rid of a draw, in points of experience. */
	private static final double DRAW = 40;
	/** How much of what the table can give a piece it wants at the first try, how fast it gets modest, and how modest. */
	private static final double GREED = 0.7;
	private static final double MODESTY = 0.93;
	private static final double LEAST_SHARE = 0.25;
	/** How much an offer for a later set counts. */
	private static final double LATER = 0.8;
	private static final int MISREADS = 3;
	/** After so many draws by the hints alone it tries to foresee the next one again. */
	private static final int TRUST_AGAIN = 10;
	private static final int MOST_MOVES = 40;
	private static final int MOST_LOOKS = 3;
	/** So often it goes to the chest without getting anything done before it gives up, and so often more for every set. */
	private static final int MOST_ROUNDS = 30;
	/** A chest that doesn't open so often is left out for a while. */
	private static final int SHUT = 3;
	private static final int SHUT_FOR = 6000;
	private static final int ROUNDS_A_SET = 4;

	/** Tests switch it on to see how it does without knowing what comes. */
	static boolean blind;
	/** For the tests: how often something was missing that it thought was in a chest. */
	static int forgets;

	/** What to do at the table. cost: what the button has to show, or negative when unknown. expects: what comes of it, or null. */
	private record Choice(ItemStack stack, int option, int cost, int needs, boolean burns, Map<Holder<Enchantment>, Integer> expects, String why) {}

	private final Minecraft mc = Minecraft.getInstance();
	private final LocalPlayer player;
	private final EndHands arm;
	private final Gear gear;
	private final Oracle oracle;

	private BlockPos table;
	private BlockPos anvil;
	private BlockPos grindstone;
	private final List<BlockPos> chests = new ArrayList<>();
	private int shelves;

	private Vec3 spot;
	private float yaw;
	private float pitch;
	/** Where the player had armor on. It goes back there after every step. */
	private final Set<EquipmentSlot> wore = EnumSet.noneOf(EquipmentSlot.class);

	private Stage stage = Stage.LOOK;
	private int now;
	private int entered;
	private int failures;
	private int breather;

	private List<Gear.Piece> pieces = List.of();
	private List<Gear.Piece> blanks = List.of();
	private List<Forge.Need> needs = List.of();
	/** From the sets after this one. What the table offers for them gets taken too, or it would be burnt while this set waits for something rare. */
	private final Set<Gear.Piece> later = new java.util.HashSet<>();
	/** What the player wears and carries. That gets done first and stays with them. */
	private final List<ItemStack> own = new ArrayList<>();
	/** The set out of the chest that it works on now, or nothing during the player's own. */
	private final List<ItemStack> batch = new ArrayList<>();
	/** What lacks nothing but books that only the player can bring. */
	private final List<ItemStack> waiting = new ArrayList<>();
	/** What something was and what it is about to become, until it is seen what came of it. */
	private final List<ItemStack[]> changes = new ArrayList<>();
	private boolean begun;
	private boolean ownSettled;
	private int packed;
	private int loose;
	private int waitingSets;
	private int ahead;
	/** Something here waits for such books. */
	private boolean absent;
	private final SetBox boxer;
	/** With a part of the set in it. */
	private ItemStack begunBox;
	private int packTries;
	private boolean cantPack;

	/** From a job that was stopped in the middle of a set, for the next one. */
	private record Rest(java.lang.ref.WeakReference<LocalPlayer> player, List<ItemStack> batch, List<ItemStack> strays, List<ItemStack[]> changes, Set<EquipmentSlot> wore, ItemStack begunBox) {}

	private static Rest rest;
	/** Things for later sets that were in the bag when the last job was stopped. */
	private final List<ItemStack> left = new ArrayList<>();

	private final Map<BlockPos, List<ItemStack>> inChests = new HashMap<>();
	/** How often one didn't open, and since when it is left out. */
	private final Map<BlockPos, Integer> shut = new HashMap<>();
	private final Map<BlockPos, Integer> leftOut = new HashMap<>();
	/** Empty slots in each of them. */
	private final Map<BlockPos, Integer> room = new HashMap<>();
	/** Books from this table, which may go into the grindstone again. All others belong to the player. */
	private final List<ItemStack> made = new ArrayList<>();
	private List<ItemStack> junk = List.of();
	/** Books from this table that only a later set has a use for. */
	private List<ItemStack> spare = List.of();
	private final Set<Integer> unreachable = new java.util.HashSet<>();
	private ItemEntity fallen;
	private int missingSince = -1;
	/** What can't be done, and why. */
	private final Set<String> notes = new LinkedHashSet<>();
	private final Set<String> kept = new LinkedHashSet<>();
	private final Set<String> hopeless = new LinkedHashSet<>();

	private int look;
	private int moves;
	/** How often it has gone to the chest for supplies without getting any. */
	private int looks;
	private int lookedAt = Integer.MIN_VALUE / 2;
	private boolean announced;
	private int target;
	private int lastFoe;
	private boolean told;
	private int hits;

	private Choice choice;
	private final List<ItemStack> probed = new ArrayList<>();
	private boolean clicked;
	private int waited;
	private int steady;
	private int shown;
	private int misreads;
	private boolean warned;
	private int draws;
	private int lastPiece;
	private int enchanted;

	private Forge.Step step;
	private ItemStack grinds = ItemStack.EMPTY;
	private List<ItemStack> fetches = new ArrayList<>();
	/** The chest that is open for that. */
	private BlockPos source;
	/** Slots that stay free meanwhile. */
	private int leaves;
	private int fruitless;
	private List<ItemStack> puts = new ArrayList<>();
	/** What it has got for the very next thing to do. That doesn't go back, however full the bag is. */
	private List<ItemStack> wanted = List.of();
	private int rounds;
	private Stage after = Stage.PLAN;
	private boolean chestsFull;
	private int ownPearls;
	private int drifted;
	private int lost;
	private boolean returning;
	private String ending;

	EnchantTask(Pilot pilot) {
		super(pilot);
		player = terrain.player;
		arm = new EndHands(pilot);
		var registry = terrain.level.registryAccess().lookupOrThrow(Registries.ENCHANTMENT);
		gear = new Gear(registry);
		oracle = new Oracle(registry);
		boxer = new SetBox(pilot, arm);
		arm.heldBack = stack -> has(batch, stack) && !has(own, stack);
		spot = player.position();
		yaw = player.getYRot();
		pitch = player.getXRot();
		ownPearls = bag.count(EnchantTask::pearl);
		for (Gear.Kind kind : Gear.Kind.values()) {
			if (kind.slot != null && !player.getItemBySlot(kind.slot).isEmpty()) {
				wore.add(kind.slot);
			}
		}
	}

	private static boolean pearl(ItemStack stack) {
		return stack.is(Items.ENDER_PEARL);
	}

	private static boolean lapis(ItemStack stack) {
		return stack.is(Items.LAPIS_LAZULI);
	}

	private static boolean plain(ItemStack stack) {
		return stack.is(Items.BOOK);
	}

	private static boolean written(ItemStack stack) {
		return stack.is(Items.ENCHANTED_BOOK);
	}

	private static boolean spareAnvil(ItemStack stack) {
		return stack.is(ItemTags.ANVIL);
	}

	// ---- What stands around ----

	private boolean inReach(BlockPos pos) {
		// Before the start the longer reach isn't switched on yet, so it is a little less than what it has later.
		return terrain.aimFrom(player.getEyePosition(), pos, null, Math.max(player.blockInteractionRange(), Tricks.HAND) - 0.05, 0) != null;
	}

	private void survey() {
		table = null;
		anvil = null;
		grindstone = null;
		chests.clear();
		BlockPos feet = player.blockPosition();
		for (BlockPos near : BlockPos.betweenClosed(feet.offset(-AROUND, -AROUND, -AROUND), feet.offset(AROUND, AROUND, AROUND))) {
			BlockState state = terrain.state(near);
			boolean chest = state.getBlock() instanceof ChestBlock || state.getBlock() instanceof BarrelBlock;
			if (!chest && !state.is(Blocks.ENCHANTING_TABLE) && !state.is(BlockTags.ANVIL) && !state.is(Blocks.GRINDSTONE) || !inReach(near)) {
				continue;
			}
			BlockPos pos = near.immutable();
			if (chest) {
				if (!covered(pos, state) && !otherHalf(pos, state)) {
					chests.add(pos);
				}
			} else if (state.is(Blocks.ENCHANTING_TABLE)) {
				table = table == null || shelves(pos) > shelves(table) ? pos : table;
			} else if (state.is(BlockTags.ANVIL)) {
				anvil = pos;
			} else {
				grindstone = pos;
			}
		}
		shelves = table == null ? 0 : shelves(table);
		gear.grinds = grindstone != null;
	}

	private int shelves(BlockPos table) {
		return (int) EnchantingTableBlock.BOOKSHELF_OFFSETS.stream().filter(offset -> EnchantingTableBlock.isValidBookShelf(terrain.level, table, offset)).count();
	}

	private boolean covered(BlockPos pos, BlockState state) {
		return state.getBlock() instanceof ChestBlock && (ChestBlock.isChestBlockedAt(terrain.level, pos)
				|| state.getValue(ChestBlock.TYPE) != ChestType.SINGLE && ChestBlock.isChestBlockedAt(terrain.level, pos.relative(ChestBlock.getConnectedDirection(state))));
	}

	private boolean otherHalf(BlockPos pos, BlockState state) {
		return state.getBlock() instanceof ChestBlock && state.getValue(ChestBlock.TYPE) != ChestType.SINGLE && chests.contains(pos.relative(ChestBlock.getConnectedDirection(state)));
	}

	@Override
	String check() {
		survey();
		if (table == null) {
			return "I can't reach an enchanting table from here. Stand where you hit the endermen, with the table close beside or behind you.";
		}
		if (shelves < SHELVES) {
			return "Only " + shelves + " of the 15 bookshelves count for the enchanting table at " + table.toShortString() + ". They belong two blocks away from it, with nothing but air in between.";
		}
		if (anvil == null) {
			return bag.count(EnchantTask::spareAnvil) > 0 ? "Put your anvil down within reach first." : "I can't reach an anvil from here. Without one no piece can get everything.";
		}
		return null;
	}

	@Override
	String warning() {
		List<String> lacks = new ArrayList<>();
		if (grindstone == null) {
			lacks.add("I can't reach a grindstone, so what turns out badly stays that way, and I need many more books.");
		}
		if (chests.isEmpty()) {
			lacks.add("I can't reach a chest, so I only have what is in your bag.");
		}
		return lacks.isEmpty() ? null : String.join(" ", lacks);
	}

	/** For a look before the start. */
	static List<String> preview(Pilot pilot) {
		EnchantTask task = new EnchantTask(pilot);
		List<String> lines = new ArrayList<>();
		String problem = task.check();
		lines.add(problem != null ? problem : "Table with 15 bookshelves, anvil" + (task.grindstone == null ? "" : ", grindstone") + (task.chests.isEmpty() ? "" : " and " + task.chests.size() + (task.chests.size() == 1 ? " chest" : " chests")) + " within reach.");
		if (problem == null && task.warning() != null) {
			lines.add(task.warning());
		}
		List<Gear.Piece> mine = task.gear.choose(task.things());
		lines.add(mine.isEmpty() ? "You carry no diamond or netherite gear yourself." : "What you wear and carry comes first and stays with you:");
		mine.forEach(piece -> lines.add(task.lacks(piece)));
		if (!task.chests.isEmpty()) {
			lines.add("Then it takes the diamond and netherite gear out of the chest, set by set, and packs each finished set into an empty shulker box. Put those into the chest too, one for each set."
					+ (task.boxer.place() == null ? " There is no place for a box right beside you, though: it needs a free block with a floor and no hopper under it." : ""));
		}
		lines.add(Gear.extrasText() + ". /pilot enchant extras on or off changes that. /pilot enchant start begins.");
		return lines;
	}

	private String lacks(Gear.Piece piece) {
		Holder<Enchantment> conflict = piece.conflict();
		if (conflict != null) {
			return piece.title() + ": " + Gear.name(conflict, piece.has(conflict)) + " shuts out something better, so I'll take everything off it at the grindstone and start over";
		}
		return piece.title() + (piece.done() ? ": finished" : ": lacks " + Gear.names(piece.missing())) + (piece.stuck == null ? "" : ". " + keeps(piece));
	}

	private static String keeps(Gear.Piece piece) {
		return Gear.name(piece.stuck, piece.has(piece.stuck)) + " stays on the " + piece.title() + " and shuts out something better, because it can't be taken off alone";
	}

	// ---- The job ----

	@Override
	boolean longRunning() {
		return true;
	}

	/** Nobody else may walk off from here, or dig a shelter into the farm. */
	@Override
	boolean selfReliant() {
		return true;
	}

	@Override
	float healthLimit() {
		return LEAST_HEALTH;
	}

	@Override
	Map<String, Object> resumes() {
		if (stage != Stage.FIGHT || returning) {
			return null;
		}
		Map<String, Object> left = new HashMap<>();
		left.put("job", "enchant");
		left.put("yaw", yaw);
		left.put("pitch", pitch);
		left.put("spot", spot);
		left.put("made", new ArrayList<>(made));
		left.put("wore", new java.util.HashSet<>(wore));
		left.put("pearls", ownPearls);
		left.put("own", new ArrayList<>(own));
		left.put("batch", new ArrayList<>(batch));
		left.put("waiting", new ArrayList<>(waiting));
		left.put("settled", ownSettled);
		left.put("counts", new int[] {packed, loose, waitingSets});
		return left;
	}

	@Override
	@SuppressWarnings("unchecked")
	void takeOver(Map<String, Object> left) {
		yaw = (Float) left.get("yaw");
		pitch = (Float) left.get("pitch");
		spot = (Vec3) left.get("spot");
		made.addAll((List<ItemStack>) left.get("made"));
		wore.addAll((Set<EquipmentSlot>) left.get("wore"));
		ownPearls = (Integer) left.get("pearls");
		own.addAll((List<ItemStack>) left.get("own"));
		batch.addAll((List<ItemStack>) left.get("batch"));
		waiting.addAll((List<ItemStack>) left.get("waiting"));
		ownSettled = (Boolean) left.get("settled");
		int[] counts = (int[]) left.get("counts");
		packed = counts[0];
		loose = counts[1];
		waitingSets = counts[2];
		begun = true;
		announced = true;
	}

	@Override
	void stopped() {
		rest = new Rest(new java.lang.ref.WeakReference<>(player), List.copyOf(batch), strays(), List.copyOf(changes), EnumSet.copyOf(wore), begunBox);
		if (SetBox.standing != null) {
			pilot.say("My shulker box is still standing at " + SetBox.standing.toShortString() + ". I take it along when you start me again here.");
		}
		List<String> off = wore.stream().filter(slot -> player.getItemBySlot(slot).isEmpty()).map(EquipmentSlot::getName).toList();
		if (!off.isEmpty() && !player.isDeadOrDying()) {
			pilot.say("Your armor for " + String.join(", ", off) + " is in your bag right now, not on you.");
		}
	}

	@Override
	String status() {
		int done = (int) pieces.stream().filter(Gear.Piece::done).count();
		String what = switch (stage) {
			case LOOK -> "looking into the chest";
			case PLAN, DRESS -> "sorting things";
			case FIGHT -> breather > now ? "waiting a moment" : "killing endermen for level " + target;
			case TABLE -> "at the enchanting table";
			case ANVIL -> "at the anvil";
			case ANVIL_ANEW -> "putting down a new anvil";
			case GRIND -> "at the grindstone";
			case FETCH -> "getting things out of the chest";
			case STASH -> "putting things into the chest";
			case PACK -> "packing the set into its shulker box";
			case PICK_UP -> "picking up something that fell down";
		};
		int number = packed + loose + waitingSets + 1;
		return "Enchanting " + (batch.isEmpty() ? "your own gear" : "set " + number + " of " + (number + ahead)) + " (level " + player.experienceLevel + ", " + done + " of " + pieces.size() + " pieces done): " + what;
	}

	private void enter(Stage next) {
		if (stage != next) {
			Pilot.debug("enchant: " + stage + " -> " + next + " at level " + player.experienceLevel);
		}
		stage = next;
		entered = now;
		waited = 0;
		steady = 0;
		clicked = false;
		look = 0;
		moves = 0;
		source = null;
		if (next == Stage.FETCH || next == Stage.STASH) {
			rounds++;
		}
		if (next == Stage.FIGHT) {
			lastFoe = now;
			told = false;
		}
	}

	@Override
	void tick() {
		now++;
		arm.begin();
		if (stage != Stage.LOOK && stage != Stage.TABLE && stage != Stage.ANVIL && stage != Stage.GRIND && stage != Stage.FETCH && stage != Stage.STASH && stage != Stage.PACK && player.containerMenu != player.inventoryMenu) {
			pilot.boxes.close();
			return;
		}
		switch (stage) {
			case LOOK -> look();
			case PLAN -> plan();
			case FIGHT -> fight();
			case TABLE -> table();
			case ANVIL -> anvil();
			case GRIND -> grind();
			case FETCH -> fetch();
			case STASH -> stash();
			case PACK -> pack();
			case PICK_UP -> pickUp();
			case ANVIL_ANEW -> anvilAnew();
			case DRESS -> {
				if (settled()) {
					resolve();
					if (!dress() && !(lost < FAILURES && (returns() || drifted > 0))) {
						finish(ending);
					}
				}
			}
		}
	}

	private void progress() {
		rounds = 0;
		wanted = List.of();
	}

	private boolean settled() {
		return bag.settled() && now - entered >= SETTLE;
	}

	private void end(String text) {
		boolean again = ending != null;
		ending = text;
		List<ItemStack> unfinished = new ArrayList<>();
		if (!again && begun && !chests.isEmpty() && !chestsFull) {
			unfinished.addAll(here());
			unfinished.addAll(strays());
		}
		if (unfinished.isEmpty()) {
			enter(Stage.DRESS);
		} else {
			// In the chest it is found again, whoever starts the next time.
			put(unfinished, Stage.DRESS);
		}
	}

	// ---- Things ----

	private List<Gear.Found> things() {
		List<Gear.Found> all = new ArrayList<>();
		for (Gear.Kind kind : Gear.Kind.values()) {
			if (kind.slot != null && Gear.gear(player.getItemBySlot(kind.slot))) {
				all.add(new Gear.Found(player.getItemBySlot(kind.slot).copy(), -1 - kind.slot.getIndex(), true));
			}
		}
		for (int i = 0; i < BAG; i++) {
			ItemStack stack = player.getInventory().getItem(i);
			if (Gear.gear(stack)) {
				all.add(new Gear.Found(stack.copy(), i, false));
			}
		}
		return all;
	}

	/** The same with what lies in the chests. */
	private List<Gear.Found> everything() {
		List<Gear.Found> all = things();
		int place = BAG;
		for (BlockPos chest : chests) {
			for (ItemStack stack : inChests.getOrDefault(chest, List.of())) {
				place++;
				if (Gear.gear(stack)) {
					all.add(new Gear.Found(stack.copy(), place, false));
				}
			}
		}
		return all;
	}

	/** Finds these things again and takes them out of the pool. */
	private static List<Gear.Found> claim(List<ItemStack> wanted, List<Gear.Found> pool) {
		List<Gear.Found> found = new ArrayList<>();
		for (ItemStack stack : wanted) {
			pool.stream().filter(there -> Gear.same(there.stack(), stack)).findFirst().ifPresent(there -> {
				found.add(there);
				pool.remove(there);
			});
		}
		return found;
	}

	private void changes(ItemStack before, ItemStack after) {
		if (Gear.gear(before)) {
			changes.add(new ItemStack[] {before.copy(), after.copy()});
		}
	}

	/** Looks which of the changes have really happened. The server may have refused one, or the job was stopped halfway through. */
	private void resolve() {
		if (changes.isEmpty()) {
			return;
		}
		List<ItemStack> there = new ArrayList<>(everything().stream().map(Gear.Found::stack).toList());
		onGround().forEach(item -> there.add(item.getItem()));
		for (ItemStack[] change : changes) {
			if (!has(there, change[1])) {
				continue;
			}
			for (List<ItemStack> group : List.of(batch, own, waiting, this.left)) {
				int at = java.util.stream.IntStream.range(0, group.size()).filter(i -> Gear.same(group.get(i), change[0])).findFirst().orElse(-1);
				if (at >= 0) {
					group.set(at, change[1]);
					break;
				}
			}
		}
		changes.clear();
	}

	private List<ItemStack> books() {
		List<ItemStack> books = new ArrayList<>(inBag(EnchantTask::written));
		inChests.values().forEach(list -> books.addAll(list.stream().filter(EnchantTask::written).toList()));
		return books;
	}

	/** Which of these the player doesn't have with them. */
	private List<ItemStack> elsewhere(List<ItemStack> stacks) {
		List<ItemStack> here = inBag(stack -> true);
		things().stream().filter(Gear.Found::worn).forEach(found -> here.add(found.stack()));
		List<ItemStack> missing = new ArrayList<>();
		for (ItemStack stack : stacks) {
			ItemStack same = here.stream().filter(h -> Gear.same(h, stack)).findFirst().orElse(null);
			if (same == null) {
				missing.add(stack.copy());
			} else {
				here.remove(same);
			}
		}
		return missing;
	}

	/** What of the set is in the bag. The player's own things may look just the same, and those don't count. */
	private List<ItemStack> here() {
		List<Gear.Found> pool = things();
		claim(own, pool);
		return claim(batch, pool).stream().filter(found -> !found.worn()).map(Gear.Found::stack).toList();
	}

	/** Gear in the bag that belongs to a later set. */
	private List<ItemStack> strays() {
		List<Gear.Found> pool = things();
		claim(own, pool);
		claim(batch, pool);
		claim(waiting, pool);
		return pool.stream().filter(found -> !found.worn()).map(Gear.Found::stack).toList();
	}

	/** Gets something out of the chests that it can't go on without. Returns false when there is nothing to get. */
	private boolean bring(List<ItemStack> stacks) {
		List<ItemStack> missing = elsewhere(stacks);
		if (missing.isEmpty()) {
			return false;
		}
		wanted = stacks.stream().map(ItemStack::copy).toList();
		if (bag.freeSlots() >= 2) {
			fetch(missing, 1);
		} else if (!clear()) {
			end("Your bag is too full to work with. " + summary());
		}
		return true;
	}

	/** Gets things out of the chests as long as so many slots stay free. */
	private void fetch(List<ItemStack> stacks, int leaves) {
		fetches = new ArrayList<>(stacks);
		this.leaves = leaves;
		enter(Stage.FETCH);
	}

	private void put(List<ItemStack> stacks, Stage then) {
		puts = new ArrayList<>(stacks);
		after = then;
		enter(Stage.STASH);
	}

	/** Copies, because the game empties the stack itself when it moves something. */
	private List<ItemStack> inBag(Predicate<ItemStack> wanted) {
		List<ItemStack> all = new ArrayList<>();
		for (int i = 0; i < BAG; i++) {
			ItemStack stack = player.getInventory().getItem(i);
			if (!stack.isEmpty() && wanted.test(stack)) {
				all.add(stack.copy());
			}
		}
		return all;
	}

	private int stored(Predicate<ItemStack> wanted) {
		return inChests.values().stream().flatMap(List::stream).filter(wanted).mapToInt(ItemStack::getCount).sum();
	}

	private EquipmentSlot wornAt(ItemStack stack) {
		for (Gear.Kind kind : Gear.Kind.values()) {
			if (kind.slot != null && Gear.same(player.getItemBySlot(kind.slot), stack)) {
				return kind.slot;
			}
		}
		return null;
	}

	/** Moves something within the player's own things, without a window. */
	private void shift(int slot) {
		mc.gameMode.handleContainerInput(player.inventoryMenu.containerId, slot, 0, ContainerInput.QUICK_MOVE, player);
		bag.touched();
	}

	/** Takes a piece off that has to go into a window. Returns true while it is busy with that. */
	private boolean undress(ItemStack stack) {
		EquipmentSlot slot = wornAt(stack);
		if (slot == null || !inBag(s -> Gear.same(s, stack)).isEmpty()) {
			return !bag.settled();
		}
		if (player.containerMenu != player.inventoryMenu) {
			pilot.boxes.close();
			bag.touched();
			return true;
		}
		if (bag.settled()) {
			// The slots for armor come after the crafting grid, the head first.
			shift(8 - slot.getIndex());
		}
		return true;
	}

	/** Puts everything on again that was on at the start. Returns true while it is busy with that. */
	private boolean dress() {
		if (player.containerMenu != player.inventoryMenu) {
			return false;
		}
		for (EquipmentSlot slot : wore) {
			if (!player.getItemBySlot(slot).isEmpty()) {
				continue;
			}
			for (int i = 0; i < BAG; i++) {
				ItemStack stack = player.getInventory().getItem(i);
				if (Gear.gear(stack) && has(own, stack) && java.util.Arrays.stream(Gear.Kind.values()).anyMatch(kind -> kind.slot == slot && stack.is(kind.tag))) {
					if (bag.settled()) {
						shift(i < 9 ? BAG + i : i);
					}
					return true;
				}
			}
		}
		return !bag.settled();
	}

	// ---- What comes next ----

	/** Sorts out whose is what. Returns true when it has to do something first. */
	private boolean begin() {
		begun = true;
		if (rest != null && rest.player.get() == player) {
			batch.addAll(rest.batch);
			left.addAll(rest.strays);
			changes.addAll(rest.changes);
			wore.addAll(rest.wore);
			begunBox = rest.begunBox == null || inBag(stack -> Gear.same(stack, rest.begunBox)).isEmpty() ? null : rest.begunBox;
			resolve();
		}
		rest = null;
		List<Gear.Found> mine = things();
		claim(batch, mine);
		claim(left, mine);
		left.clear();
		gear.choose(mine).forEach(piece -> own.add(piece.stack));
		if (boxer.recover()) {
			enter(Stage.PACK);
			return true;
		}
		return false;
	}

	private int emptyBoxes() {
		return cantPack ? 0 : bag.count(Packer::empty) + stored(Packer::empty);
	}

	/** The next set out of what is left: one of every kind, and two pickaxes if there are enough for all sets. */
	private List<Gear.Piece> form(List<Gear.Found> stock) {
		long most = 1;
		long picks = 0;
		for (Gear.Kind kind : Gear.Kind.values()) {
			long count = stock.stream().filter(found -> found.stack().is(kind.tag)).count();
			if (kind == Gear.Kind.PICKAXE) {
				picks = count;
			} else if (kind != Gear.Kind.SILK) {
				most = Math.max(most, count);
			}
		}
		return gear.choose(stock, picks >= 2 * most);
	}

	private List<List<Gear.Piece>> sets(List<Gear.Found> stock) {
		// Finished things only need to be packed, and without a box there is nothing left to do for them.
		boolean box = emptyBoxes() > 0;
		List<Gear.Found> left = new ArrayList<>(stock.stream().filter(found -> box || !gear.choose(List.of(found)).getFirst().done()).toList());
		List<List<Gear.Piece>> sets = new ArrayList<>();
		for (List<Gear.Piece> next = form(left); !next.isEmpty(); next = form(left)) {
			sets.add(next);
			Set<Integer> places = new java.util.HashSet<>(next.stream().map(piece -> piece.place).toList());
			left.removeIf(found -> places.contains(found.place()));
		}
		return sets;
	}

	private void plan() {
		if (!settled()) {
			return;
		}
		if (!begun && begin()) {
			return;
		}
		if (!terrain.state(anvil).is(BlockTags.ANVIL)) {
			BlockPos before = anvil;
			survey();
			if (table == null) {
				end("The enchanting table is gone.");
				return;
			}
			if (anvil == null) {
				anvil = before;
				enter(Stage.ANVIL_ANEW);
				return;
			}
		}
		resolve();
		if (rounds > MOST_ROUNDS + ROUNDS_A_SET * (ahead + waitingSets)) {
			end("I keep moving things to and fro without getting anything done, so I stop here. " + summary());
			return;
		}
		fallen = fallen();
		if (fallen != null && bag.freeSlots() > 0) {
			enter(Stage.PICK_UP);
			return;
		}
		List<Gear.Found> stock = everything();
		List<Gear.Found> mine = claim(own, stock);
		List<Gear.Found> set = claim(batch, stock);
		if (gone(mine, own, "of your own gear") || gone(set, batch, "of this set")) {
			return;
		}
		claim(waiting, stock);
		List<List<Gear.Piece>> sets = sets(stock);
		if (ahead != sets.size()) {
			Pilot.debug("enchant: " + sets.size() + " sets after this one, pieces " + sets.stream().map(List::size).toList());
		}
		ahead = sets.size();
		pieces = gear.choose(batch.isEmpty() ? mine : set);
		if (!announced) {
			announce(gear.choose(mine), gear.choose(set), sets);
		}
		if (begunBox != null && set.isEmpty()) {
			boxed();
		} else if (!batch.isEmpty() && set.isEmpty()) {
			// Somebody has taken it.
			batch.clear();
		} else if (!batch.isEmpty() || !ownSettled) {
			if (!work(sets.stream().flatMap(List::stream).toList())) {
				settle();
			}
		} else {
			next(sets);
		}
	}

	/** A piece that lies on the ground. With a full bag the game throws out what is still in a window when it closes. */
	private ItemEntity fallen() {
		return onGround().stream().filter(e -> !unreachable.contains(e.getId()) && (has(batch, e.getItem()) || has(own, e.getItem()))).min(Comparator.comparingDouble(e -> e.distanceToSqr(player))).orElse(null);
	}

	private List<ItemEntity> onGround() {
		return terrain.level.getEntitiesOfClass(ItemEntity.class, player.getBoundingBox().inflate(DROPPED), e -> e.isAlive() && Gear.gear(e.getItem()));
	}

	private void pickUp() {
		if (!fallen.isAlive() || bag.freeSlots() == 0) {
			walker.cancel();
			bag.touched();
			enter(Stage.PLAN);
		} else if (now - entered > PICK_UP) {
			unreachable.add(fallen.getId());
			walker.cancel();
			pilot.say("A " + Bag.id(fallen.getItem()).replace('_', ' ') + " fell down at " + fallen.blockPosition().toShortString() + ", and I can't get at it.");
			enter(Stage.PLAN);
		} else if (walker.active()) {
			walker.tick();
		} else if ((now - entered) % SetBox.COMES == SetBox.COMES - 1) {
			BlockPos near = SetBox.beside(terrain, fallen);
			if (near != null) {
				walker.start(PathSearch.at(near), false, null);
			}
		}
	}

	/** Waits a moment for what isn't there, and says so when it stays away. Returns true while it waits. */
	private boolean gone(List<Gear.Found> there, List<ItemStack> group, String whose) {
		List<ItemStack> missing = new ArrayList<>(group);
		there.forEach(found -> takeOne(missing, found.stack()));
		if (missing.isEmpty()) {
			missingSince = group == batch ? -1 : missingSince;
			return false;
		}
		if (missingSince < 0) {
			missingSince = now;
			bag.resync();
		}
		if (now - missingSince < BREATHER) {
			return true;
		}
		missingSince = -1;
		missing.forEach(stack -> {
			Pilot.debug("enchant: gone: " + Bag.id(stack) + " with " + Gear.names(Gear.levels(stack)));
			takeOne(group, stack);
		});
		pilot.say("Something " + whose + " is gone: " + String.join(", ", missing.stream().map(stack -> Bag.id(stack).replace('_', ' ')).toList()) + ".");
		return true;
	}

	/** Nothing more can be done for these pieces now. */
	private void settle() {
		kept.addAll(notes);
		notes.clear();
		if (batch.isEmpty()) {
			ownSettled = true;
			return;
		}
		List<ItemStack> here = here();
		if (absent) {
			waiting.addAll(batch);
			waitingSets++;
			batch.clear();
			put(here, Stage.PLAN);
			return;
		}
		ItemStack box = begunBox != null ? begunBox : inBag(Packer::empty).stream().findFirst().orElse(inChests.values().stream().flatMap(List::stream).filter(Packer::empty).findFirst().orElse(null));
		if (box == null || cantPack) {
			loose++;
			pilot.say("A set is finished: " + pieces.size() + " pieces. There is no shulker box for it, so it goes back into the chest as it is.");
			batch.clear();
			put(here, Stage.PLAN);
			return;
		}
		// The box first. Without it all the pieces in the bag are of no use.
		if (bring(List.of(box.copyWithCount(1)))) {
			return;
		}
		List<ItemStack> missing = new ArrayList<>(pieces.stream().map(piece -> piece.stack).toList());
		here.forEach(stack -> missing.stream().filter(m -> Gear.same(m, stack)).findFirst().ifPresent(missing::remove));
		if (!missing.isEmpty() && bag.freeSlots() > 1) {
			fetch(missing, 1);
			return;
		}
		if (here.isEmpty()) {
			end("Your bag is too full to pack the finished set. " + summary());
			return;
		}
		// If not all of them fit into the bag at once, the box gets the rest the next time.
		boxer.start(inBag(stack -> Gear.same(stack, box)).getFirst(), here);
		enter(Stage.PACK);
	}

	private void pack() {
		// With a full bag the box would stay on the ground.
		if (bag.freeSlots() == 0 && player.containerMenu == player.inventoryMenu && toss()) {
			return;
		}
		Hands.Result result = boxer.tick();
		if (result == Hands.Result.BUSY) {
			return;
		}
		if (result == Hands.Result.DONE) {
			// The next set may look exactly the same, and must not go into this box as well.
			List<ItemStack> inside = new ArrayList<>(EndPack.contents(boxer.box()));
			(begunBox == null ? List.<ItemStack>of() : EndPack.contents(begunBox)).forEach(stack -> takeOne(inside, stack));
			inside.forEach(stack -> takeOne(batch, stack));
			begunBox = boxer.box().copy();
			progress();
			packTries = 0;
		} else if (++packTries >= MISREADS) {
			cantPack = true;
			pilot.say((boxer.place() == null ? "I can't put a shulker box down beside me. It needs a free block right next to you, with a floor and no hopper under it." : "Packing a set into its shulker box doesn't work.")
					+ " The finished sets go back into the chest as they are.");
		}
		enter(Stage.PLAN);
	}

	private static void takeOne(List<ItemStack> from, ItemStack stack) {
		from.stream().filter(s -> Gear.same(s, stack)).findFirst().ifPresent(from::remove);
	}

	private void boxed() {
		packed++;
		pilot.say("Set " + (packed + loose + waitingSets) + " is finished and in its shulker box: " + EndPack.contents(begunBox).size() + " pieces.");
		List<ItemStack> box = List.of(begunBox);
		begunBox = null;
		batch.clear();
		put(box, Stage.PLAN);
	}

	private void next(List<List<Gear.Piece>> sets) {
		if (!sets.isEmpty()) {
			sets.getFirst().forEach(piece -> batch.add(piece.stack.copy()));
			ahead = sets.size() - 1;
			lastPiece = draws;
			List<ItemStack> missing = new ArrayList<>(batch);
			here().forEach(stack -> missing.stream().filter(m -> Gear.same(m, stack)).findFirst().ifPresent(missing::remove));
			if (!missing.isEmpty() && bag.freeSlots() > SPARE + 1) {
				fetch(missing, SPARE + 1);
			}
			return;
		}
		if (!chests.isEmpty() && now - lookedAt > LOOK_AGAIN) {
			// Somebody may have brought books or more gear meanwhile.
			enter(Stage.LOOK);
			return;
		}
		if (helps()) {
			waiting.clear();
			waitingSets = 0;
			ownSettled = false;
			kept.clear();
			return;
		}
		end(own.isEmpty() && packed + loose + waitingSets == 0 ? "I found no diamond or netherite gear on you, in your bag or in the chest." : summary());
	}

	/** Whether there are books now for what waits. */
	private boolean helps() {
		List<Gear.Found> all = everything();
		List<Gear.Found> found = new ArrayList<>(claim(own, all));
		found.addAll(claim(waiting, all));
		List<ItemStack> free = books();
		return found.stream().map(f -> gear.choose(List.of(f)).getFirst()).anyMatch(piece -> !piece.done() && !piece.bound() && !hopeless.contains(key(piece)) && !Forge.cover(piece, free, oracle).chosen().isEmpty());
	}

	/** Gets on with these pieces. Returns false when nothing is left to do for them. */
	private boolean work(List<Gear.Piece> after) {
		List<ItemStack> free = books();
		absent = false;
		List<Gear.Piece> blanks = new ArrayList<>();
		List<Forge.Need> needs = new ArrayList<>();
		List<Forge.Step> steps = new ArrayList<>();
		notes.clear();
		for (Gear.Piece piece : pieces) {
			boolean wipes = piece.wipes();
			if (wipes && (piece.conflict() != null || !piece.done() && piece.poor())) {
				Pilot.debug("enchant: wiping " + piece.title() + " with " + Gear.names(Gear.levels(piece.stack)));
				grind(piece.stack);
				return true;
			}
			if (piece.stuck != null) {
				notes.add(keeps(piece));
			}
			if (piece.done()) {
				continue;
			}
			if (piece.bound()) {
				notes.add(piece.title() + " can't be taken off because of its curse");
				continue;
			}
			Forge.Cover cover = Forge.cover(piece, free, oracle);
			// The very same ones. There may be two alike, and only one of them is spoken for.
			free.removeAll(cover.chosen());
			free.removeAll(cover.held());
			needs.addAll(cover.needs());
			boolean ready = cover.needs().isEmpty() && !cover.chosen().isEmpty() && !hopeless.contains(key(piece));
			// Pairs go together first. For a blank piece that waits, because the table may still give it the same for nothing.
			List<Forge.Step> own = ready || !piece.blank() ? cover.pairs().stream().map(Forge::join).filter(java.util.Objects::nonNull).toList() : List.of();
			if (own.isEmpty() && ready) {
				own = Forge.plan(piece.stack, cover.chosen());
			}
			steps.addAll(own);
			if (piece.blank() && own.isEmpty()) {
				blanks.add(piece);
				continue;
			}
			if (ready && own.isEmpty()) {
				if (wipes) {
					Pilot.debug("enchant: " + piece.title() + " has been on the anvil too often, starting over");
					grind(piece.stack);
					return true;
				}
				hopeless.add(key(piece));
			}
			if (hopeless.contains(key(piece))) {
				notes.add(piece.title() + " has been on an anvil too often for " + Gear.names(piece.missing()));
			} else if (cover.needs().isEmpty() && !cover.open().isEmpty()) {
				absent = true;
			}
		}
		this.blanks = blanks;
		this.needs = needs;
		if (steps.isEmpty() && blanks.isEmpty() && needs.isEmpty()) {
			return false;
		}
		boolean open = !blanks.isEmpty() || needs.stream().anyMatch(need -> !need.piece().blank());
		later.clear();
		boolean tight = bag.freeSlots() + room.values().stream().mapToInt(Integer::intValue).sum() < TIGHT;
		List<ItemStack> kept = new ArrayList<>();
		for (Gear.Piece piece : after) {
			if (piece.done() || piece.wipes() && (piece.conflict() != null || piece.poor())) {
				continue;
			}
			Forge.Cover cover = Forge.cover(piece, free, oracle);
			free.removeAll(cover.chosen());
			free.removeAll(cover.held());
			kept.addAll(cover.chosen());
			kept.addAll(cover.held());
			later.add(piece);
			if (!tight) {
				needs.addAll(cover.needs());
			}
			if (piece.blank() && !cover.needs().isEmpty()) {
				blanks.add(piece);
			}
		}
		List<ItemStack> carried = inBag(EnchantTask::written);
		junk = free.stream().filter(book -> has(made, book) && has(carried, book)).toList();
		spare = kept.stream().filter(book -> has(made, book) && has(carried, book)).toList();
		if (makeRoom()) {
			return true;
		}
		int level = player.experienceLevel;
		Forge.Step best = steps.stream().filter(s -> s.cost() <= level).max(Comparator.comparingInt(Forge.Step::cost)).orElse(null);
		if (best != null) {
			begin(best, steps);
			return true;
		}
		int next = steps.stream().mapToInt(Forge.Step::cost).min().orElse(Integer.MAX_VALUE);
		if (open) {
			if (bag.count(EnchantTask::plain) == 0 && !junk.isEmpty() && grindstone != null) {
				grind(junk.getFirst());
				return true;
			}
			String lacks = bag.count(EnchantTask::lapis) < OPTIONS ? "lapis lazuli" : bag.count(EnchantTask::plain) == 0 ? "books" : null;
			if (lacks != null) {
				boolean there = stored(lacks.equals("books") ? EnchantTask::plain : EnchantTask::lapis) > 0;
				if (!chests.isEmpty() && (there || now - lookedAt > LOOK_AGAIN) && looks < MOST_LOOKS) {
					looks++;
					enter(Stage.LOOK);
				} else if (next < Integer.MAX_VALUE) {
					target = next;
					enter(Stage.FIGHT);
				} else {
					end((there ? "Your bag is too full to take the " + lacks + " out of the chest. " : "I'm out of " + lacks + ". ") + summary());
				}
				return true;
			}
			looks = 0;
			choice = oracle.fitting() > 0 ? choose() : null;
			if (choice == null || choice.needs <= level) {
				if (choice == null || plain(choice.stack) || !bring(List.of(choice.stack))) {
					enter(Stage.TABLE);
				}
				return true;
			}
			next = Math.min(next, choice.needs);
		}
		if (next < Integer.MAX_VALUE) {
			target = next;
			enter(Stage.FIGHT);
			return true;
		}
		return false;
	}

	private static boolean has(List<ItemStack> stacks, ItemStack stack) {
		return stacks.stream().anyMatch(s -> s == stack || Gear.same(s, stack));
	}

	/** Changes with everything that happens to it, so another state gets another chance. */
	private static String key(Gear.Piece piece) {
		return piece.kind + " " + Gear.names(Gear.levels(piece.stack)) + " " + Gear.repairCost(piece.stack);
	}

	private static String titles(List<Gear.Piece> pieces) {
		return String.join(", ", pieces.stream().map(Gear.Piece::title).toList());
	}

	private static String some(int count, String one) {
		return count + " " + one + (count == 1 ? "" : "s");
	}

	private void announce(List<Gear.Piece> mine, List<Gear.Piece> set, List<List<Gear.Piece>> sets) {
		announced = true;
		List<List<Gear.Piece>> all = new ArrayList<>(sets);
		if (!set.isEmpty()) {
			all.addFirst(set);
		}
		List<Gear.Piece> open = mine.stream().filter(piece -> !piece.done()).toList();
		if (!open.isEmpty()) {
			pilot.say("Going to max " + some(open.size(), "piece") + " of your own: " + titles(open) + ".");
		} else if (!mine.isEmpty()) {
			pilot.say("All of your own gear is finished already.");
		}
		if (!all.isEmpty()) {
			int boxes = emptyBoxes();
			pilot.say((open.isEmpty() ? "There is gear for " : "Then there is gear for ") + some(all.size(), "set") + " in the chest, " + String.join(", ", all.stream().map(pieces -> some(pieces.size(), "piece")).toList()) + "."
					+ (boxes >= all.size() ? " Each goes into a shulker box of its own." : " There " + (boxes == 0 ? "is no empty shulker box" : boxes == 1 ? "is only 1 empty shulker box" : "are only " + boxes + " empty shulker boxes") + ", so put more into the chest, or the others stay loose."));
			for (int i = 0; i < all.size(); i++) {
				Set<Gear.Kind> there = EnumSet.noneOf(Gear.Kind.class);
				all.get(i).forEach(piece -> there.add(piece.kind));
				List<String> none = java.util.Arrays.stream(Gear.Kind.values()).filter(kind -> !there.contains(kind)).map(kind -> kind.title).toList();
				if (!none.isEmpty()) {
					pilot.say("Set " + (i + 1) + " has no " + String.join(", ", none) + ".");
				}
			}
			if (boxes > 0 && boxer.place() == null) {
				pilot.say("There is no place for a shulker box right beside me: it needs a free block with a floor and no hopper under it. Without one the sets stay loose.");
			}
		}
		Map<String, Integer> lacks = new LinkedHashMap<>();
		List<ItemStack> free = books();
		int work = open(mine, free, lacks) + all.stream().mapToInt(pieces -> open(pieces, free, lacks)).sum();
		int lacking = work * LAPIS_A_PIECE - bag.count(EnchantTask::lapis) - stored(EnchantTask::lapis);
		if (lacking > 0) {
			pilot.say("For all of that I need about " + some((work * LAPIS_A_PIECE + 63) / 64, "stack") + " of lapis lazuli. Put about " + (lacking + 63) / 64 + " more into the chest, or I stop when it is used up.");
		}
		if (!lacks.isEmpty()) {
			pilot.say("No table gives these, so put the books into the chest: " + list(lacks) + ". I do everything else first and look again at the end.");
		}
	}

	/** Adds the books that only the player can bring, and takes those that are there out of the free ones. Returns how many pieces still need the table. */
	private int open(List<Gear.Piece> pieces, List<ItemStack> free, Map<String, Integer> lacks) {
		int work = 0;
		for (Gear.Piece piece : pieces) {
			if (piece.bound()) {
				continue;
			}
			Forge.Cover cover = Forge.cover(piece, free, oracle);
			free.removeAll(cover.chosen());
			cover.open().forEach((enchantment, level) -> {
				if (oracle.wait(enchantment, Math.max(1, level - 1)) == 0 && oracle.wait(enchantment, level) == 0) {
					lacks.merge(Gear.name(enchantment, level), 1, Integer::sum);
				}
			});
			work += cover.needs().isEmpty() ? 0 : 1;
		}
		return work;
	}

	private static String list(Map<String, Integer> books) {
		return String.join(", ", books.entrySet().stream().map(e -> e.getValue() + " x " + e.getKey()).toList());
	}

	private String summary() {
		resolve();
		List<Gear.Found> all = everything();
		List<Gear.Piece> mine = gear.choose(claim(own, all));
		List<Gear.Piece> set = gear.choose(claim(batch, all));
		Map<String, Integer> lacks = new LinkedHashMap<>();
		List<ItemStack> free = books();
		open(mine, free, lacks);
		open(set, free, lacks);
		claim(waiting, all).forEach(found -> open(gear.choose(List.of(found)), free, lacks));
		int done = (int) mine.stream().filter(Gear.Piece::done).count();
		List<String> text = new ArrayList<>();
		if (lacks.isEmpty() && batch.isEmpty() && ownSettled && sets(all).isEmpty()) {
			text.add("Done.");
		}
		if (!mine.isEmpty()) {
			text.add((done == mine.size() ? "All " : done + " of ") + mine.size() + " of your own pieces are maxed.");
		}
		if (packed > 0) {
			text.add(some(packed, "set") + (packed == 1 ? " is in a shulker box" : " are in shulker boxes of their own") + (chests.isEmpty() || chestsFull ? "." : " in the chest."));
		}
		if (loose > 0) {
			text.add(some(loose, "finished set") + (loose == 1 ? " is" : " are") + " loose in the chest.");
		}
		if (waitingSets > 0) {
			text.add(some(waitingSets, "set") + (waitingSets == 1 ? " waits" : " wait") + " in the chest for books.");
		}
		if (!batch.isEmpty()) {
			text.add("Another one is half done.");
		}
		if (!lacks.isEmpty()) {
			text.add("Still missing, and only you can bring the books: " + list(lacks) + ". Put them into the chest and start again.");
		}
		Set<String> why = new LinkedHashSet<>(kept);
		why.addAll(notes);
		why.forEach(note -> text.add(note + "."));
		return String.join(" ", text);
	}

	/** Returns true when something has to happen first. */
	private boolean makeRoom() {
		if (bag.freeSlots() > 0 && !wanted.isEmpty() && elsewhere(wanted).isEmpty()) {
			return false;
		}
		// They come in all the time, also while it works at the anvil.
		if (bag.freeSlots() < 2 * SPARE && pearlsAway()) {
			return true;
		}
		if (bag.freeSlots() >= SPARE) {
			return false;
		}
		if (clear()) {
			return true;
		}
		if (bag.freeSlots() < 2) {
			end("Your bag is full. I need at least " + SPARE + " free slots to work with. " + summary());
			return true;
		}
		return false;
	}

	/** Throws out the pearls that are too many. Returns false when there are none. */
	private boolean toss() {
		List<Integer> spare = new ArrayList<>();
		int kept = 0;
		for (int i = 0; i < BAG; i++) {
			ItemStack stack = player.getInventory().getItem(i);
			if (pearl(stack)) {
				if (kept >= Math.max(PEARLS, ownPearls)) {
					spare.add(i);
				}
				kept += stack.getCount();
			}
		}
		return bag.throwOut(spare, yaw);
	}

	/** Gets rid of the pearls that are too many. Returns false when there are none. */
	private boolean pearlsAway() {
		int keep = Math.max(PEARLS, ownPearls);
		if (bag.count(EnchantTask::pearl) - keep < PEARLS) {
			return false;
		}
		int fit = chests.isEmpty() || chestsFull ? 0 : room.values().stream().mapToInt(Integer::intValue).sum() - KEEP_FREE;
		if (fit <= 0) {
			return toss();
		}
		List<ItemStack> away = new ArrayList<>();
		int kept = 0;
		for (ItemStack stack : inBag(EnchantTask::pearl)) {
			if (kept >= keep && away.size() < fit) {
				away.add(stack);
			}
			kept += stack.getCount();
		}
		if (away.isEmpty()) {
			return false;
		}
		put(away, Stage.PLAN);
		return true;
	}

	/** Puts away or throws out what is in the way. Returns false when there is nothing like that. */
	private boolean clear() {
		if (!junk.isEmpty() && grindstone != null) {
			grind(junk.getFirst());
			return true;
		}
		if (pearlsAway()) {
			return true;
		}
		if (!chests.isEmpty() && !chestsFull) {
			List<ItemStack> away = new ArrayList<>(here().stream().filter(stack -> pieces.stream().anyMatch(piece -> piece.done() && Gear.same(piece.stack, stack))).toList());
			away.addAll(strays());
			away.removeIf(stack -> has(wanted, stack));
			if (away.isEmpty()) {
				away.addAll(inBag(EnchantTask::written));
				away.removeIf(stack -> has(wanted, stack));
			}
			if (!away.isEmpty()) {
				put(away, Stage.PLAN);
				return true;
			}
		}
		// Nowhere to put them. The table gives others when it is the turn of that set.
		junk = spare.stream().filter(book -> !has(wanted, book)).limit(SPARE).toList();
		if (!junk.isEmpty() && grindstone != null) {
			Pilot.debug("enchant: no room for " + Gear.names(Gear.levels(junk.getFirst())));
			grind(junk.getFirst());
			return true;
		}
		return false;
	}

	// ---- Fighting ----

	private void fight() {
		if (dress() || returns()) {
			return;
		}
		if (now < breather) {
			strike();
			return;
		}
		if (player.experienceLevel >= target) {
			enter(Stage.PLAN);
			return;
		}
		strike();
	}

	private void strike() {
		if (arm.eat(player.getHealth() < HURT)) {
			// Looks up, so the food is eaten and not used on a block.
			if (!Controls.turn(player, yaw, -60) && !player.isUsingItem()) {
				pilot.controls.use = false;
			}
			return;
		}
		Controls.turn(player, yaw, pitch);
		double reach = pilot.tricks.on(Tricks.Kind.AURA) ? EndHands.HIT_REACH : SHORT;
		List<Enderman> near = terrain.level.getEntitiesOfClass(Enderman.class, player.getBoundingBox().inflate(reach + 1), e -> e.isAlive() && arm.distance(e) <= reach);
		if (near.isEmpty()) {
			quiet();
			return;
		}
		lastFoe = now;
		told = false;
		// A sword also hits what stands beside the target. That may be the endermite that brings them all here.
		List<Enderman> alone = near.stream().filter(e -> !company(e)).toList();
		boolean ready;
		if (alone.isEmpty()) {
			if (!arm.hasAxe()) {
				return;
			}
			ready = arm.takeAxe();
		} else {
			ready = arm.armed() ? arm.takeWeapon() : !player.getMainHandItem().isDamageableItem() || !bag.putAway();
		}
		if (ready && arm.charge() >= CHARGED && !player.isUsingItem()) {
			List<Enderman> foes = alone.isEmpty() ? near : alone;
			// Where most of them stand together, one sweep gets them all.
			arm.hit(foes.stream().max(Comparator.comparingLong(e -> near.stream().filter(o -> o.getBoundingBox().intersects(e.getBoundingBox().inflate(1, 0.25, 1))).count())).orElseThrow());
			hits++;
		}
	}

	private boolean company(Enderman target) {
		return !terrain.level.getEntitiesOfClass(LivingEntity.class, target.getBoundingBox().inflate(1.6, 0.6, 1.6), e -> e != player && !(e instanceof Enderman) && e.isAlive() && e.distanceToSqr(player) < 16).isEmpty();
	}

	private void quiet() {
		if (now - lastFoe > QUIET && !told) {
			told = true;
			pilot.say("No enderman has come within reach for a minute. Is the farm on, and do I stand where they come down?");
		}
		if (now - lastFoe > GIVE_UP) {
			end("No enderman came within reach for ten minutes.");
		}
	}

	/** Back to the place where it was started, when something has pushed it away. */
	private boolean returns() {
		double away = player.position().subtract(spot).horizontalDistance();
		drifted = away > DRIFT || Math.abs(player.getY() - spot.y) > 1 ? drifted + 1 : 0;
		if (!returning && drifted < DRIFTED) {
			return false;
		}
		if (!returning) {
			returning = true;
			walker.start(PathSearch.at(BlockPos.containing(spot.x, spot.y + 0.2, spot.z)), false, null);
		}
		Hands.Result result = walker.tick();
		if (result != Hands.Result.BUSY) {
			returning = false;
			drifted = 0;
			lost = result == Hands.Result.FAILED ? lost + 1 : 0;
			if (lost >= FAILURES && ending == null) {
				end("Something moved me away from my place, and I can't get back to it.");
			}
		}
		return true;
	}

	// ---- Windows ----

	/** Returns true once the right window is open and may be clicked in. */
	private boolean opened(BlockPos pos, Class<?> menu, String name) {
		if (player.containerMenu == player.inventoryMenu && !bag.settled()) {
			return false;
		}
		switch (pilot.boxes.open(pos)) {
			case BUSY -> { }
			case FAILED -> {
				if (chests.contains(pos) && shut.merge(pos, 1, Integer::sum) >= SHUT) {
					leaveOut(pos);
				}
				if (ending != null) {
					enter(Stage.DRESS);
				} else if (++failures >= FAILURES) {
					end("I can't open the " + name + " at " + pos.toShortString() + ".");
				} else {
					breather = now + BREATHER;
					target = 0;
					enter(Stage.FIGHT);
				}
			}
			case DONE -> {
				if (menu != null && !menu.isInstance(player.containerMenu)) {
					close(Stage.PLAN);
					return false;
				}
				failures = 0;
				shut.remove(pos);
				return pilot.boxes.ready();
			}
		}
		return false;
	}

	private void leaveOut(BlockPos chest) {
		if (leftOut.put(chest, now) == null) {
			pilot.say("The chest at " + chest.toShortString() + " doesn't open, so I go on without it for now.");
		}
		chests.remove(chest);
		inChests.remove(chest);
		room.remove(chest);
		failures = 0;
	}

	private void close(Stage next) {
		pilot.boxes.close();
		bag.touched();
		enter(next);
	}

	private void move(Slot slot) {
		pilot.boxes.click(slot, 0, ContainerInput.QUICK_MOVE);
		pilot.boxes.pause(pilot.boxes.lag() + 2);
		waited = 0;
		steady = 0;
	}

	/** What lies in a window falls to the ground when it closes and the bag is full. Returns false while it throws out pearls for that. */
	private boolean roomy() {
		List<Slot> slots = pilot.boxes.bagSlots();
		if (slots.stream().filter(slot -> !slot.hasItem()).count() >= 2) {
			return true;
		}
		int keep = Math.max(PEARLS, ownPearls);
		Slot pearls = Boxes.find(slots, EnchantTask::pearl);
		if (pearls == null || slots.stream().filter(slot -> pearl(slot.getItem())).mapToInt(slot -> slot.getItem().getCount()).sum() - keep < pearls.getItem().getCount()) {
			return true;
		}
		pilot.boxes.click(pearls, 1, ContainerInput.THROW);
		return false;
	}

	private Slot inBagSlots(ItemStack stack) {
		return Boxes.find(pilot.boxes.bagSlots(), s -> Gear.same(s, stack));
	}

	/** Whether a window has shown the same for long enough. */
	private boolean steady(int sight) {
		steady = sight == shown ? steady + 1 : 0;
		shown = sight;
		return steady >= STEADY;
	}

	// ---- The chest ----

	private void look() {
		if (look == 0 && moves == 0) {
			leftOut.forEach((chest, since) -> {
				if (now - since > SHUT_FOR && !chests.contains(chest)) {
					chests.add(chest);
				}
			});
			List.copyOf(chests).stream().filter(chest -> covered(chest, terrain.state(chest))).forEach(this::leaveOut);
		}
		if (look >= chests.size()) {
			lookedAt = now;
			chestsFull = false;
			enter(Stage.PLAN);
			return;
		}
		BlockPos chest = chests.get(look);
		if (!opened(chest, null, "chest")) {
			return;
		}
		Slot useful = null;
		for (Slot slot : pilot.boxes.boxSlots()) {
			if (slot.hasItem() && takes(slot.getItem())) {
				useful = slot;
				break;
			}
		}
		if (useful != null && ++moves <= MOST_MOVES) {
			move(useful);
			return;
		}
		remember(chest);
		pilot.boxes.close();
		bag.touched();
		moves = 0;
		look++;
	}

	private void remember(BlockPos chest) {
		room.put(chest, (int) pilot.boxes.boxSlots().stream().filter(slot -> !slot.hasItem()).count());
		inChests.put(chest, pilot.boxes.boxSlots().stream().filter(Slot::hasItem).map(slot -> slot.getItem().copy()).toList());
	}

	/** What it always wants to have in the bag. Books with something in them stay in the chest until their turn comes. */
	private boolean takes(ItemStack stack) {
		// Without lapis and books nothing goes on at all, so those get the last slots.
		boolean needed = lapis(stack) || plain(stack) || spareAnvil(stack);
		if (bag.freeSlots() <= (needed ? 1 : SPARE) && !bag.stacks(stack)) {
			return false;
		}
		if (lapis(stack)) {
			return bag.count(EnchantTask::lapis) < LAPIS;
		}
		if (plain(stack)) {
			return bag.count(EnchantTask::plain) < PLAIN;
		}
		if (spareAnvil(stack)) {
			return bag.count(EnchantTask::spareAnvil) == 0;
		}
		if (Bag.food(stack)) {
			return bag.count(Bag::food) < FOOD;
		}
		return false;
	}

	private void fetch() {
		BlockPos chest = bag.freeSlots() <= leaves && player.containerMenu == player.inventoryMenu ? null
				: chests.stream().filter(c -> inChests.getOrDefault(c, List.of()).stream().anyMatch(stack -> has(fetches, stack))).findFirst().orElse(null);
		if (chest == null) {
			if (source != null && pilot.boxes.isOpen()) {
				// Or it would go on counting on what it has just taken out.
				remember(source);
			}
			source = null;
			fruitless = moves > 0 ? 0 : fruitless + 1;
			close(Stage.PLAN);
			if (fruitless >= FAILURES) {
				end("I can't get what I need out of the chest. " + summary());
			}
			return;
		}
		if (source != null && !source.equals(chest) && pilot.boxes.isOpen()) {
			remember(source);
			source = null;
			pilot.boxes.close();
			bag.touched();
			return;
		}
		if (!opened(chest, null, "chest")) {
			return;
		}
		if (!chest.equals(source)) {
			for (ItemStack stack : fetches) {
				if (has(inChests.get(chest), stack) && Boxes.find(pilot.boxes.boxSlots(), s -> Gear.same(s, stack)) == null) {
					Pilot.debug("enchant: " + Bag.id(stack) + " is not in the chest at " + chest.toShortString());
					forgets++;
				}
			}
		}
		source = chest;
		Slot slot = bag.freeSlots() <= leaves ? null : Boxes.find(pilot.boxes.boxSlots(), stack -> has(fetches, stack));
		if (slot != null) {
			ItemStack stack = slot.getItem().copy();
			fetches.remove(fetches.stream().filter(f -> f == stack || Gear.same(f, stack)).findFirst().orElseThrow());
			moves++;
			chestsFull = false;
			move(slot);
			return;
		}
		remember(chest);
		// Or what is in the next one would be taken for the contents of this one.
		source = null;
		pilot.boxes.close();
		bag.touched();
	}

	private void stash() {
		if (puts.isEmpty() || look >= chests.size()) {
			chestsFull |= !puts.isEmpty();
			if (look < chests.size() && pilot.boxes.isOpen()) {
				remember(chests.get(look));
			}
			close(after);
			return;
		}
		BlockPos chest = chests.get(look);
		if (!opened(chest, null, "chest")) {
			return;
		}
		ItemStack next = puts.getFirst();
		// Of several alike the newest. The player's own one may be worn from the work here.
		Slot slot = pilot.boxes.bagSlots().stream().filter(s -> s.hasItem() && Gear.same(s.getItem(), next)).min(Comparator.comparingInt(s -> s.getItem().getDamageValue())).orElse(null);
		if (slot == null) {
			puts.removeFirst();
		} else if (pilot.boxes.roomFor(slot.getItem())) {
			puts.removeFirst();
			move(slot);
		} else {
			remember(chest);
			pilot.boxes.close();
			bag.touched();
			look++;
		}
	}

	// ---- The enchanting table ----

	/** The best use for the next draw, or the cheapest way to get rid of it. */
	private Choice choose() {
		ItemStack book = new ItemStack(Items.BOOK);
		IntList seeds = oracle.seeds();
		int count = Math.min(seeds.size(), Oracle.FEW);
		Choice best = null;
		double most = 0;
		double modest = Math.max(LEAST_SHARE, GREED * Math.pow(MODESTY, draws - lastPiece));
		List<ItemStack> stacks = new ArrayList<>(List.of(book));
		blanks.forEach(piece -> stacks.add(piece.stack));
		List<List<Oracle.Offer>> ofBook = new ArrayList<>();
		for (int candidate = 0; candidate < stacks.size(); candidate++) {
			ItemStack stack = stacks.get(candidate);
			Gear.Piece piece = candidate == 0 ? null : blanks.get(candidate - 1);
			List<List<Oracle.Offer>> all = new ArrayList<>();
			for (int i = 0; i < count; i++) {
				all.add(oracle.offers(seeds.getInt(i), stack, shelves));
			}
			if (piece == null) {
				ofBook = all;
			}
			double potential = piece == null ? 0 : potential(piece);
			double share = later.contains(piece) ? GREED : modest;
			for (int option = 0; option < OPTIONS; option++) {
				double sum = 0;
				int cost = 0;
				boolean bad = false;
				for (List<Oracle.Offer> offers : all) {
					Oracle.Offer offer = offers.get(option);
					double value = offer.gives().isEmpty() ? -1 : piece == null ? value(levels(offer.gives())) : value(piece, levels(offer.gives()));
					bad |= value < 0;
					sum += Math.max(0, value);
					cost = Math.max(cost, offer.cost());
				}
				double value = sum / count * (later.contains(piece) ? LATER : 1);
				double net = value - extra(option, cost);
				if (bad || net <= 0 || piece != null && sum / count < share * potential) {
					continue;
				}
				if (best == null || net > most) {
					most = net;
					best = new Choice(stack, option, count == 1 ? cost : -1, Math.max(cost, option + 1), false, count == 1 ? levels(all.getFirst().get(option).gives()) : null,
							String.format(java.util.Locale.ROOT, "worth %.1f%s", value, piece == null ? "" : String.format(java.util.Locale.ROOT, " of %.1f, wants %.0f %%", potential, 100 * share)));
				}
			}
		}
		if (best != null) {
			return best;
		}
		int cost = ofBook.stream().mapToInt(offers -> offers.getFirst().cost()).max().orElse(1);
		return new Choice(book, 0, count == 1 ? cost : -1, Math.max(1, cost), true, null, "nothing of use");
	}

	/** How many draws one could get rid of for what this button costs more than the cheapest. */
	private static double extra(int option, int cost) {
		int level = Math.max(cost, option + 1);
		return Math.max(0, (Forge.points(level) - Forge.points(level - option - 1)) / DRAW - 1);
	}

	/** Without knowing what comes, all there is to go by are the hints for the thing in the table. */
	private Choice guess(EnchantmentMenu menu, ItemStack stack) {
		Gear.Piece piece = blanks.stream().filter(p -> Gear.same(p.stack, stack)).findFirst().orElse(null);
		for (int option = OPTIONS - 1; option >= 0; option--) {
			EnchantmentInstance hint = oracle.hint(menu, option);
			if (hint == null) {
				continue;
			}
			Map<Holder<Enchantment>, Integer> gives = Map.of(hint.enchantment(), hint.level());
			if ((piece == null ? value(gives) : value(piece, gives)) > extra(option, menu.costs[option])) {
				return new Choice(stack.copy(), option, menu.costs[option], Math.max(menu.costs[option], option + 1), false, null, "the hint is " + Gear.names(gives));
			}
		}
		// A piece gets another draw later. The cheapest button on a book is the way there.
		return new Choice(new ItemStack(Items.BOOK), 0, -1, 1, true, null, "no hint of use");
	}

	private static Map<Holder<Enchantment>, Integer> levels(List<EnchantmentInstance> gives) {
		Map<Holder<Enchantment>, Integer> levels = new LinkedHashMap<>();
		gives.forEach(gift -> levels.merge(gift.enchantment(), gift.level(), Math::max));
		return levels;
	}

	/** How many draws a book with this saves, for the piece that gets most out of it. */
	private double value(Map<Holder<Enchantment>, Integer> book) {
		double most = 0;
		for (Gear.Piece piece : needs.stream().map(Forge.Need::piece).distinct().toList()) {
			if (!Forge.suits(book, piece)) {
				continue;
			}
			double sum = 0;
			Set<Holder<Enchantment>> counted = new java.util.HashSet<>();
			for (Forge.Need need : needs) {
				int level = book.getOrDefault(need.enchantment(), 0);
				if (need.piece() == piece && level > 0 && counted.add(need.enchantment())) {
					// The table may still put it on a blank piece directly.
					sum += (oracle.price(need.enchantment(), need.full(), need.has()) - oracle.price(need.enchantment(), need.full(), need.with(level))) * (piece.blank() ? 0.5 : 1) * (later.contains(piece) ? LATER : 1);
				}
			}
			most = Math.max(most, sum);
		}
		return most;
	}

	/** The same for something put on a blank piece, or less than nothing when it would spoil it. */
	private double value(Gear.Piece piece, Map<Holder<Enchantment>, Integer> gives) {
		double sum = 0;
		for (var gift : gives.entrySet()) {
			Integer full = piece.wishes.get(gift.getKey());
			if (full == null) {
				return -1;
			}
			double all = oracle.price(gift.getKey(), full, 0);
			if (Double.isFinite(all) && gift.getValue() >= full - 1) {
				sum += all - oracle.price(gift.getKey(), full, gift.getValue());
			}
		}
		return sum;
	}

	private double potential(Gear.Piece piece) {
		return piece.wishes.entrySet().stream().filter(wish -> wish.getKey().value().isPrimaryItem(piece.stack)).mapToDouble(wish -> {
			// The highest level that the table has.
			int most = oracle.wait(wish.getKey(), wish.getValue()) > 0 ? wish.getValue() : wish.getValue() - 1;
			double all = oracle.price(wish.getKey(), wish.getValue(), 0);
			return Double.isFinite(all) ? all - oracle.price(wish.getKey(), wish.getValue(), most) : 0;
		}).sum();
	}

	private void table() {
		if (choice != null && wornAt(choice.stack) != null && inBag(s -> Gear.same(s, choice.stack)).isEmpty() && !clicked && !inTable(choice.stack)) {
			undress(choice.stack);
			return;
		}
		if (!opened(table, EnchantmentMenu.class, "enchanting table") || !roomy()) {
			return;
		}
		EnchantmentMenu menu = (EnchantmentMenu) player.containerMenu;
		Slot in = menu.getSlot(0);
		if (clicked) {
			if (in.hasItem() && !Gear.enchantments(in.getItem()).isEmpty()) {
				got(in);
			} else if (++waited > MENU_LIMIT + 2 * pilot.boxes.lag()) {
				Pilot.debug("enchant: the table did nothing");
				newDraw();
				close(Stage.PLAN);
				if (++failures >= FAILURES) {
					end("The enchanting table does nothing when I press the button.");
				}
			}
			return;
		}
		if (choice == null) {
			read(menu, in);
			return;
		}
		if (player.experienceLevel < choice.needs) {
			// Seeing the offer costs nothing. It stays the same until something gets enchanted.
			target = choice.needs;
			close(Stage.FIGHT);
			return;
		}
		if (in.hasItem() && !Gear.same(in.getItem(), choice.stack)) {
			move(in);
			return;
		}
		if (!in.hasItem()) {
			Slot from = inBagSlots(choice.stack);
			if (from == null) {
				close(Stage.PLAN);
			} else {
				move(from);
			}
			return;
		}
		if (menu.getGoldCount() <= choice.option) {
			Slot from = Boxes.find(pilot.boxes.bagSlots(), EnchantTask::lapis);
			if (from == null) {
				close(Stage.PLAN);
			} else {
				move(from);
			}
			return;
		}
		int cost = menu.costs[choice.option];
		if (cost <= 0 || !steady(java.util.Arrays.hashCode(menu.costs))) {
			if (++waited > MENU_LIMIT + 2 * pilot.boxes.lag()) {
				newDraw();
				close(Stage.PLAN);
			}
			return;
		}
		if (choice.cost >= 0 && cost != choice.cost) {
			Pilot.debug("enchant: the table wants " + cost + " instead of " + choice.cost);
			newDraw();
			misread();
			return;
		}
		if (cost > player.experienceLevel) {
			target = cost;
			close(Stage.FIGHT);
			return;
		}
		Pilot.debug("enchant: button " + choice.option + " for " + cost + " at level " + player.experienceLevel + " on " + Bag.id(in.getItem()) + ", " + choice.why
				+ (choice.expects == null ? "" : ", expects " + Gear.names(choice.expects)));
		mc.gameMode.handleInventoryButtonClick(menu.containerId, choice.option);
		clicked = true;
		waited = 0;
	}

	private boolean inTable(ItemStack stack) {
		return player.containerMenu instanceof EnchantmentMenu menu && Gear.same(menu.getSlot(0).getItem(), stack);
	}

	/** Finds out what the next draw has in it by showing the table one thing after the other. */
	private void read(EnchantmentMenu menu, Slot in) {
		if (!in.hasItem()) {
			ItemStack next = probe();
			Slot from = next == null ? null : inBagSlots(next);
			if (from == null) {
				if (oracle.fitting() > 0) {
					choice = choose();
				} else {
					close(Stage.PLAN);
				}
				return;
			}
			move(from);
			return;
		}
		if (Gear.enchantments(in.getItem()).isEmpty() && menu.costs[OPTIONS - 1] > 0 && steady(java.util.Arrays.hashCode(menu.costs) * 31 + java.util.Arrays.hashCode(menu.enchantClue))) {
			if (menu.costs[OPTIONS - 1] < BEST_COST) {
				shelves = shelves(table);
				if (shelves < SHELVES) {
					close(Stage.PLAN);
					end("Only " + shelves + " of the 15 bookshelves count for the enchanting table now.");
					return;
				}
			}
			if (blind || misreads >= MISREADS) {
				choice = guess(menu, in.getItem());
				return;
			}
			probed.add(in.getItem().copy());
			if (!oracle.read(menu, in.getItem(), shelves)) {
				newDraw();
				misread();
				move(in);
				return;
			}
			if (oracle.fitting() > 1 && probe() != null) {
				move(in);
				return;
			}
			choice = choose();
			return;
		}
		if (++waited > MENU_LIMIT + 2 * pilot.boxes.lag()) {
			move(in);
			if (++failures >= FAILURES) {
				close(Stage.PLAN);
				end("The enchanting table offers nothing for " + Bag.id(in.getItem()) + ".");
			}
		}
	}

	/** Something in the bag that it hasn't shown the table yet for this draw. */
	private ItemStack probe() {
		if ((blind || misreads >= MISREADS) && !blanks.isEmpty()) {
			ItemStack piece = blanks.stream().map(p -> p.stack).filter(s -> inBagSlots(s) != null).findFirst().orElse(null);
			if (piece != null) {
				return piece;
			}
		}
		List<ItemStack> all = new ArrayList<>(inBag(EnchantTask::plain));
		all.addAll(inBag(s -> blanks.stream().anyMatch(p -> Gear.same(p.stack, s))));
		return all.stream().filter(s -> !has(probed, s)).findFirst().map(ItemStack::copy).orElse(null);
	}

	private void misread() {
		if (++misreads == MISREADS && !warned) {
			warned = true;
			pilot.say("On this server I can't tell beforehand what the table gives, so I go by its hints. That takes more levels, lapis and books.");
		}
	}

	private void newDraw() {
		oracle.forget();
		probed.clear();
		choice = null;
		steady = 0;
		waited = 0;
		clicked = false;
	}

	private void got(Slot in) {
		ItemStack is = in.getItem().copy();
		boolean burnt = choice.burns;
		boolean right = choice.expects == null || choice.expects.equals(Gear.levels(is));
		Pilot.debug("enchant: got " + Bag.id(is) + " with " + Gear.names(Gear.levels(is)) + (right ? "" : ", not as foreseen"));
		if (!right) {
			misread();
		} else if (choice.expects != null) {
			misreads = 0;
		}
		draws++;
		if (misreads >= MISREADS && draws % TRUST_AGAIN == 0) {
			misreads = MISREADS - 1;
		}
		enchanted++;
		progress();
		if (written(is)) {
			made.add(is);
		} else {
			ItemStack before = choice.stack;
			changes(before, is);
			if (blanks.stream().anyMatch(piece -> !later.contains(piece) && Gear.same(piece.stack, before))) {
				lastPiece = draws;
			}
		}
		newDraw();
		move(in);
		if (!burnt || bag.count(EnchantTask::plain) == 0 || bag.freeSlots() <= SPARE) {
			close(Stage.PLAN);
		}
	}

	// ---- The anvil ----

	private void begin(Forge.Step next, List<Forge.Step> all) {
		if (bag.freeSlots() > 2 * SPARE && !elsewhere(List.of(next.left(), next.right())).isEmpty()) {
			// What the other steps need comes along.
			fetch(elsewhere(all.stream().flatMap(step -> java.util.stream.Stream.of(step.left(), step.right())).toList()), SPARE);
			return;
		}
		if (bring(List.of(next.left(), next.right()))) {
			return;
		}
		step = next;
		enter(Stage.ANVIL);
	}

	private void anvil() {
		if (!terrain.state(anvil).is(BlockTags.ANVIL)) {
			// It broke with this one.
			close(Stage.PLAN);
			return;
		}
		boolean lies = player.containerMenu instanceof AnvilMenu open && (Gear.same(open.getSlot(0).getItem(), step.left()) || clicked);
		if (!lies && wornAt(step.left()) != null && inBag(s -> Gear.same(s, step.left())).isEmpty()) {
			undress(step.left());
			return;
		}
		if (!opened(anvil, AnvilMenu.class, "anvil") || !roomy()) {
			return;
		}
		AnvilMenu menu = (AnvilMenu) player.containerMenu;
		Slot left = menu.getSlot(0);
		Slot right = menu.getSlot(1);
		Slot result = menu.getSlot(menu.getResultSlot());
		if (clicked) {
			if (!left.hasItem() && !right.hasItem() && !pilot.boxes.bagSlots().stream().filter(s -> s.hasItem() && Gear.levels(s.getItem()).equals(step.makes())).toList().isEmpty()) {
				Pilot.debug("enchant: made " + Gear.names(step.makes()) + " for " + step.cost());
				progress();
				close(Stage.PLAN);
			} else if (++waited > MENU_LIMIT + 2 * pilot.boxes.lag()) {
				close(Stage.PLAN);
			} else if (waited > ASK_AGAIN + 2 * pilot.boxes.lag() && left.hasItem() && right.hasItem() && result.hasItem()) {
				// There was no room for it in the bag at that moment.
				clicked = false;
			}
			return;
		}
		if (left.hasItem() && !Gear.same(left.getItem(), step.left())) {
			move(left);
			return;
		}
		if (right.hasItem() && (!left.hasItem() || !Gear.same(right.getItem(), step.right()))) {
			move(right);
			return;
		}
		if (!left.hasItem() || !right.hasItem()) {
			Slot from = inBagSlots(left.hasItem() ? step.right() : step.left());
			if (from == null) {
				close(Stage.PLAN);
			} else {
				move(from);
			}
			return;
		}
		int cost = menu.getCost();
		boolean fits = result.hasItem() && Gear.levels(result.getItem()).equals(step.makes()) && cost == step.cost()
				&& java.util.Objects.equals(result.getItem().get(net.minecraft.core.component.DataComponents.CUSTOM_NAME), left.getItem().get(net.minecraft.core.component.DataComponents.CUSTOM_NAME));
		if (!fits || !steady(cost)) {
			if (++waited > MENU_LIMIT + 2 * pilot.boxes.lag()) {
				Pilot.debug("enchant: the anvil makes " + (result.hasItem() ? Gear.names(Gear.levels(result.getItem())) : "nothing") + " for " + cost + ", not " + Gear.names(step.makes()) + " for " + step.cost());
				if (++failures >= FAILURES) {
					close(Stage.PLAN);
					end("The anvil doesn't do what I expect of it.");
				} else {
					close(Stage.PLAN);
				}
			}
			return;
		}
		if (cost > player.experienceLevel) {
			target = cost;
			close(Stage.FIGHT);
			return;
		}
		if (written(result.getItem())) {
			made.add(result.getItem().copy());
		}
		changes(left.getItem(), result.getItem());
		move(result);
		clicked = true;
	}

	/** The old one is used up. A new one goes to the same place. */
	private void anvilAnew() {
		if (terrain.state(anvil).is(BlockTags.ANVIL)) {
			enter(Stage.PLAN);
			return;
		}
		if (bag.count(EnchantTask::spareAnvil) == 0) {
			if (stored(EnchantTask::spareAnvil) > 0 || !chests.isEmpty() && now - lookedAt > LOOK_AGAIN) {
				enter(Stage.LOOK);
			} else {
				end("The anvil is used up and I have no other one. " + summary());
			}
			return;
		}
		if (now - entered > MENU_LIMIT * 4) {
			end("I couldn't put a new anvil down at " + anvil.toShortString() + ".");
			return;
		}
		arm.put(anvil, EnchantTask::spareAnvil, Direction.UP);
	}

	// ---- The grindstone ----

	private void grind(ItemStack stack) {
		if (bring(List.of(stack))) {
			return;
		}
		grinds = stack.copy();
		enter(Stage.GRIND);
	}

	private void grind() {
		boolean lies = player.containerMenu instanceof GrindstoneMenu;
		if (!lies && wornAt(grinds) != null && inBag(s -> Gear.same(s, grinds)).isEmpty()) {
			undress(grinds);
			return;
		}
		if (!opened(grindstone, GrindstoneMenu.class, "grindstone") || !roomy()) {
			return;
		}
		GrindstoneMenu menu = (GrindstoneMenu) player.containerMenu;
		Slot first = menu.getSlot(0);
		Slot second = menu.getSlot(1);
		Slot result = menu.getSlot(2);
		if (clicked) {
			if (!first.hasItem() && !second.hasItem()) {
				clicked = false;
				progress();
				made.removeIf(s -> Gear.same(s, grinds));
				ItemStack next = written(grinds) ? junk.stream().filter(s -> !Gear.same(s, grinds) && inBagSlots(s) != null).findFirst().orElse(null) : null;
				if (next == null) {
					close(Stage.PLAN);
				} else {
					grinds = next.copy();
				}
			} else if (++waited > MENU_LIMIT + 2 * pilot.boxes.lag()) {
				close(Stage.PLAN);
			}
			return;
		}
		if (second.hasItem() || first.hasItem() && !Gear.same(first.getItem(), grinds)) {
			move(second.hasItem() ? second : first);
			return;
		}
		if (!first.hasItem()) {
			Slot from = inBagSlots(grinds);
			if (from == null) {
				close(Stage.PLAN);
			} else {
				move(from);
			}
			return;
		}
		if (!result.hasItem() || !steady(1)) {
			if (++waited > MENU_LIMIT + 2 * pilot.boxes.lag()) {
				if (++failures >= FAILURES) {
					close(Stage.PLAN);
					end("The grindstone does nothing with " + Bag.id(grinds) + ".");
				} else {
					close(Stage.PLAN);
				}
			}
			return;
		}
		changes(first.getItem(), result.getItem());
		move(result);
		clicked = true;
	}

	/** For the tests. */
	Map<Gear.Kind, String> finished() {
		Map<Gear.Kind, String> all = new EnumMap<>(Gear.Kind.class);
		pieces.forEach(piece -> all.put(piece.kind, Gear.names(Gear.levels(piece.stack))));
		return all;
	}

	int enchanted() {
		return enchanted;
	}

	int hits() {
		return hits;
	}
}
