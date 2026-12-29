package schematicpilot;

import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;

/** In the Nether for what the build takes from there: from one place to the next, into the shulker boxes, and back to the portal it came through. */
final class ErrandTask extends Task {
	/** What to bring, and how to go on back home. */
	static final class Errand {
		final Map<Item, Integer> goals;
		final Function<Pilot, Task> resume;
		/** The building site at home, for the way to the portal. */
		final Predicate<BlockPos> site;
		/** The portal over here, once it has come through it. */
		private BlockPos gate;
		/** Of each it carried this much at first. */
		private Map<Item, Integer> had;
		private final Set<Item> passed = new HashSet<>();
		private boolean over;

		Errand(Map<Item, Integer> goals, Predicate<BlockPos> site, Function<Pilot, Task> resume) {
			this.goals = new LinkedHashMap<>(goals);
			this.site = site;
			this.resume = resume;
		}
	}

	/** The one that was stopped by hand over there. Another start goes on with it. */
	private static Errand paused;

	static Errand paused(net.minecraft.client.Minecraft mc) {
		return mc.level != null && mc.level.dimension() == net.minecraft.world.level.Level.NETHER ? paused : null;
	}

	private static final int MAX_ERRANDS = 20;
	/** What an errand has brought nothing of. It doesn't go there for that again until it is started by hand. */
	private static final Set<Item> vain = new HashSet<>();
	private static int errands;

	private static final int HANDFUL = 16;
	private static final int STACKS_FREE = 2;
	private static final int WORTH_PACKING = 4;
	private static final int FAMISHED = 8;
	private static final int MAX_TOSSING = 40;
	private static final int MAX_BOX_TROUBLE = 3;
	private static final int OUT_LIMIT = 100;

	private final Errand errand;
	private final Abroad abroad;
	private Task sub;
	private Item going;
	private int before;
	private int stepping;
	private int tossed;
	private int boxTrouble;
	private final Map<BlockPos, Integer> strays = new HashMap<>();
	private boolean home;

	ErrandTask(Pilot pilot, Errand errand) {
		super(pilot);
		this.errand = errand;
		this.abroad = Abroad.of(pilot, Project.current(pilot.mc), terrain.feet());
		terrain.abroad = true;
		paused = errand;
		bag.travels(this::goal);
		if (errand.gate == null) {
			errand.gate = terrain.feet();
		}
		if (errand.had == null) {
			errand.had = new HashMap<>();
			errand.goals.keySet().forEach(item -> errand.had.put(item, carried(item)));
			errands++;
		}
	}

	/** The player has started the build by hand, so everything gets another try. */
	static void reset() {
		paused = null;
		vain.clear();
		errands = 0;
	}

	static boolean useless(Item item) {
		return errands >= MAX_ERRANDS || vain.contains(item);
	}

	private int carried(Item item) {
		return bag.counts().getOrDefault(item, 0) + bag.packed().getOrDefault(item, 0);
	}

	private int left(Item item) {
		return errand.goals.get(item) + errand.had.getOrDefault(item, 0) - carried(item);
	}

	private boolean goal(ItemStack stack) {
		return !stack.isEmpty() && errand.goals.containsKey(stack.getItem()) && !stack.isDamageableItem();
	}

	@Override
	String status() {
		int all = errand.goals.keySet().stream().mapToInt(i -> Math.max(0, left(i))).sum();
		return "Stocking up: " + (errand.over || home ? "Going back to the portal" : "In the Nether, " + all + " pieces to go") + (sub == null ? "" : ": " + sub.status());
	}

	@Override
	boolean longRunning() {
		return true;
	}

	@Override
	boolean usesScreen() {
		return sub != null && sub.usesScreen();
	}

	@Override
	boolean hurries() {
		return sub instanceof BoxTask;
	}

	@Override
	Recovery.Trip trip() {
		return new Recovery.Trip(p -> new ErrandTask(p, errand), p -> false);
	}

	@Override
	Function<Pilot, Task> followedBy() {
		return !errand.over ? null : p -> new PortalTask(p, errand.gate, q -> false, errand.resume, trip());
	}

	@Override
	void stopped() {
		if (sub != null) {
			sub.stopped();
		}
	}

	@Override
	void tick() {
		if (sub != null) {
			sub.tick();
			if (sub.result() != null) {
				ended(sub.result());
			}
			return;
		}
		BlockPos exit = PortalTask.exit(terrain);
		if (exit != null && ++stepping < OUT_LIMIT) {
			// Standing in it, it would be back where it came from in a moment.
			PortalTask.steer(pilot, Vec3.atBottomCenterOf(exit));
			return;
		}
		if (abroad != null && !abroad.looked()) {
			return;
		}
		if (strayBox()) {
			return;
		}
		if (home || abroad == null || !abroad.ready() || starving()) {
			leave();
			return;
		}
		Item next = nearest();
		if (next == null) {
			leave();
			return;
		}
		int count = Math.min(left(next), bag.room(next) - STACKS_FREE * next.getDefaultMaxStackSize());
		if (count < Math.min(left(next), HANDFUL)) {
			if (tossed++ < MAX_TOSSING && (bag.toss(terrain.player.getYRot(), s -> !goal(s)))) {
				return;
			}
			if (!pack()) {
				Pilot.debug("no more room for " + Rules.name(next));
				leave();
			}
			return;
		}
		tossed = 0;
		going = next;
		before = carried(next);
		begin(new FarTask(pilot, abroad, Rules.name(next), count));
	}

	private void begin(Task task) {
		String problem = task.check();
		if (problem != null) {
			ended(problem);
			return;
		}
		sub = task;
	}

	private void ended(String result) {
		Pilot.debug("errand: " + result);
		walker.cancel();
		bag.bare = s -> false;
		bag.silky = s -> false;
		bag.sheared = s -> false;
		terrain.extraBreakable = p -> false;
		terrain.wetBreakable = p -> false;
		terrain.wade = false;
		if (sub != null) {
			sub.stopped();
		}
		if (sub instanceof BoxTask) {
			boxTrouble = result.startsWith("Done") ? 0 : boxTrouble + 1;
		}
		sub = null;
		if (going != null) {
			if (carried(going) <= before || !result.startsWith("Done") && !result.contains("nventory is full")) {
				errand.passed.add(going);
			}
			going = null;
		} else if (home) {
			over();
		}
	}

	private Item nearest() {
		Item best = null;
		double way = Double.MAX_VALUE;
		for (Item item : errand.goals.keySet()) {
			if (errand.passed.contains(item) || left(item) <= 0) {
				continue;
			}
			Abroad.Spot spot = abroad.best(Rules.name(item), left(item), terrain.feet());
			if (spot == null) {
				errand.passed.add(item);
				return nearest();
			}
			double far = spot.place().distance(terrain.feet());
			if (far < way) {
				way = far;
				best = item;
			}
		}
		return best;
	}

	private boolean starving() {
		return terrain.player.getFoodData().getFoodLevel() <= FAMISHED && bag.count(Bag::food) == 0;
	}

	private boolean pack() {
		if (boxTrouble >= MAX_BOX_TROUBLE || terrain.player.getInventory().getNonEquipmentItems().stream().filter(this::goal).count() < WORTH_PACKING) {
			return false;
		}
		ItemStack box = terrain.player.getInventory().getNonEquipmentItems().stream().filter(s -> BoxTask.box(s) && !s.has(DataComponents.CUSTOM_NAME) && !errand.goals.containsKey(s.getItem())
				&& Bag.contents(s).count() < BoxTask.SLOTS && Bag.contents(s).allMatch(this::goal)).max(Comparator.comparingLong(s -> Bag.contents(s).count())).orElse(null);
		if (box == null) {
			return false;
		}
		begin(BoxTask.store(pilot, box, this::goal));
		return true;
	}

	/** One of its boxes that still stands or lies somewhere. */
	private boolean strayBox() {
		BlockPos box = terrain.placed.stream().filter(p -> terrain.loaded(p) && BoxTask.box(terrain.state(p)) && strays.getOrDefault(p, 0) < 2).findFirst()
				.or(() -> BoxTask.lying(terrain).filter(p -> strays.getOrDefault(p, 0) < 2)).orElse(null);
		if (box == null) {
			return false;
		}
		strays.merge(box, 1, Integer::sum);
		begin(BoxTask.fetch(pilot, box));
		return true;
	}

	private void leave() {
		home = true;
		if (Math.sqrt(errand.gate.distSqr(terrain.feet())) <= 6) {
			over();
			return;
		}
		begin(new WalkTask(pilot, errand.gate, 4));
	}

	private void over() {
		errand.over = true;
		paused = null;
		errand.goals.keySet().stream().filter(i -> carried(i) <= errand.had.getOrDefault(i, 0)).forEach(vain::add);
		finish("Back from the Nether with " + errand.goals.keySet().stream().map(i -> Math.max(0, carried(i) - errand.had.getOrDefault(i, 0)) + " of " + errand.goals.get(i) + " " + Rules.name(i))
				.collect(Collectors.joining(", ")) + ".");
	}
}