package schematicpilot;

import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.Difficulty;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.EnchantmentEffectComponents;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.level.block.Blocks;

/**
 * Gets worn things with Mending repaired. Experience only gets at what is worn or held, so the worst of them goes into the other hand.
 * When something is low and there are monsters nearby that it may go after, it does, picks up what they leave and comes back. The fight
 * itself is the business of Guard. Without such monsters the work goes on.
 *
 * With an order, from the player or from a build that can't go on, it hunts until that is met and waits for monsters in between. Then
 * whatever is in the other hand makes room, and the elytra is worn instead of the chestplate while that is safe. See RepairTask.
 */
final class Mender {
	private enum Step { NONE, HUNT, RETURN }

	/** The PC's watcher knows a hunt by this beginning, and by the number of uses to go that it gets somewhere. */
	static final String STATUS = "Mending tools: ";

	/** What is to be repaired, and how far. */
	static final class Order {
		private static final int HOUR = 72000;
		private static final int NIGHT = 24000;

		final Predicate<ItemStack> wanted;
		/** The part of its uses that is enough. */
		final double enough;
		/** Good enough even before that, or null. */
		final java.util.function.BooleanSupplier met;
		final int limit;
		/** Nothing else that is worn down goes into a hand, because it would get its share of the experience. */
		final boolean alone;
		private BlockPos home;
		private int since = -1;
		/** At the last look: how often it had been hit by somebody it must not hit, and what was missing then. */
		private int pests;
		private int then;
		private int first;

		private Order(Predicate<ItemStack> wanted, double enough, java.util.function.BooleanSupplier met, int limit, boolean alone) {
			this.wanted = wanted;
			this.enough = enough;
			this.met = met;
			this.limit = limit;
			this.alone = alone;
		}

		/** Everything with Mending. */
		static Order all() {
			return new Order(s -> true, Wings.MENDED, null, HOUR, false);
		}

		/** The elytra, until it lasts for so many blocks. */
		static Order wings(Wings wings, double blocks) {
			return new Order(Wings::elytra, Wings.MENDED, () -> wings.lasts(blocks), NIGHT, true);
		}

		/** The tools of one kind, until there is some work in them again. */
		static Order tools(String kind) {
			return new Order(s -> Rules.isTool(s, kind), 0.4, null, NIGHT, true);
		}

		boolean wants(ItemStack stack) {
			return !stack.isEmpty() && Mending.mends(stack) && wanted.test(stack) && Mending.part(stack) < enough;
		}

		/** Uses that are missing. */
		int missing(LocalPlayer player) {
			return things(player).stream().filter(this::wants).mapToInt(s -> (int) Math.ceil(enough * s.getMaxDamage()) - Mending.left(s)).sum();
		}

		/** What is wanted, the worst first. */
		List<ItemStack> due(LocalPlayer player) {
			return things(player).stream().filter(this::wants).sorted(Comparator.comparingDouble(Mending::part)).toList();
		}
	}

	/** Below this part of its uses something counts as low, and above that one the hunt may end. */
	private static final double LOW = 0.25;
	private static final double ENOUGH = 0.7;
	private static final double DONE = 0.95;
	/** A worn pickaxe stays in the other hand until it is good for a while again. */
	private static final double OF_USE = 0.15;
	/** Less than LOW, or it would wait in the bag with nothing left to go hunting for. */
	private static final double WEAR_AGAIN = 0.2;
	/** Armour with less than this left could break in the next fight. */
	private static final double FRAIL = 0.06;
	private static final int LAST_BLOWS = 25;
	/** Not worth a click for less. */
	private static final int WORTH = 20;

	/** So far from where it was called away it goes, and no further. */
	private static final int RANGE = 40;
	private static final int UP_DOWN = 10;
	/** The same with an order. */
	static final int FAR = 64;
	private static final int FAR_UP_DOWN = 16;
	private static final int FAR_NODES = 12000;
	/** Next to nothing, only to get its breath back. */
	private static final int PAUSE = 40;
	private static final int STRAYED = 6;
	private static final int HOME_AGAIN = 600;
	/** With an elytra in place of the chestplate it has to be better off than otherwise. */
	private static final float SAFE = 15;
	private static final float UNSAFE = 12;
	private static final double AROUND = 10;
	private static final int FEW = 2;
	private static final int NOT_AT_ONCE = 100;
	/** Below this a totem belongs in the hand. */
	private static final float NEEDS_TOTEM = 10;
	private static final int HEALS = 18;
	private static final int LONGEST = 3600;
	private static final int EACH = 400;
	private static final int HOME_LIMIT = 800;
	/** A monster falls over first, and only then there is experience. */
	private static final int DROPS = 35;
	private static final int GATHER_LIMIT = 160;
	private static final int COMES_BY_ITSELF = 40;
	private static final double ORBS = 12;
	private static final double DRAWN = 6;
	private static final int SKIP = 1200;
	/** Work in between, after a hunt that was of use and after one that was not. */
	private static final int BREAK = 200;
	private static final int LONG_BREAK = 2400;
	private static final float WELL = 14;
	private static final float HURT = 11;
	private static final int HUNGRY = 6;
	private static final int LONELY = 200;
	private static final int SAY_AGAIN = 12000;
	private static final int MAX_TOSSING = 100;

	private static final int HOTBAR = 36;
	private static final int BAG_SLOTS = 36;
	private static final int OTHER_HAND = 40;
	private static final EquipmentSlot[] ARMOUR = {EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET};
	/** The first place for armour in the inventory screen, for the head. */
	private static final int ARMOUR_AT = 5;

	private final Pilot pilot;
	private final Terrain terrain;
	private final LocalPlayer player;
	private final Bag bag;
	private final Guard guard;
	private final Prey prey;
	private final Walker walker;

	private Step step = Step.NONE;
	/** Where it was called away. */
	private BlockPos anchor;
	private int since;
	private int again;
	private LivingEntity target;
	private int targetSince;
	private int fallen;
	private BlockPos to;
	private int gathering = -1;
	private int uses;
	/** There was some experience. */
	private boolean gained;
	private static final double CLOSE = 8;
	private final Map<Integer, Integer> skipped = new HashMap<>();
	private final Set<Integer> left = new HashSet<>();

	private int clicked = -1000;
	private int tossing;
	private Order order;
	private int homeAgain;
	private int platedAt = -1000;
	private static final Set<EquipmentSlot> doffed = EnumSet.noneOf(EquipmentSlot.class);
	/** On the other side of a portal, or after a job that ended with a full bag, the next one has to know both. In another world they mean nothing. */
	private static Object link;

	private final Set<String> told = new HashSet<>();
	private int lonely;
	private int saidAt = -SAY_AGAIN;
	private boolean announced;

	Mender(Pilot pilot, Guard guard) {
		this.pilot = pilot;
		this.terrain = pilot.terrain;
		this.player = terrain.player;
		this.bag = pilot.bag;
		this.guard = guard;
		this.prey = guard.prey;
		this.walker = new Walker(terrain, bag, pilot.controls, new Hands(terrain, bag, pilot.controls));
		walker.strides = pilot.tricks.on(Tricks.Kind.PACE);
		if (link != player.connection) {
			link = player.connection;
			doffed.clear();
		}
	}

	// ---- Orders

	/** Begins with this, or ends whatever there is with null. What was changed goes back in the next ticks. */
	void order(Order next) {
		order = next;
		again = 0;
		Mending.asked = next != null;
		if (next != null) {
			Mending.look(player, Project.current(pilot.mc).mending());
			next.home = terrain.feet();
			next.since = player.tickCount;
			next.first = Math.max(1, next.missing(player));
			next.pests = guard.pestered;
			next.then = next.first;
			pestered = false;
		} else {
			drop();
		}
	}

	boolean met() {
		return order == null || order.met != null && order.met.getAsBoolean() || worst() == null;
	}

	boolean late() {
		return order != null && player.tickCount - order.since > order.limit;
	}

	private static final int BLOWS = 20;
	private static final int GAIN = 60;
	private boolean pestered;

	/** One with a name, or a zombie villager, keeps hitting it and wears the armour down as fast as it mends. */
	boolean pestered() {
		if (order != null && guard.pestered - order.pests >= BLOWS) {
			int now = order.missing(player);
			pestered |= order.then - now < GAIN;
			order.pests = guard.pestered;
			order.then = now;
		}
		return order != null && pestered;
	}

	String pest() {
		return guard.pest;
	}

	/** How much of the order is done, from 0 to 1. */
	double done() {
		return order == null ? 1 : Math.clamp(1 - (double) order.missing(player) / order.first, 0, 1);
	}

	/** Can heal. Without that nobody goes looking for a fight. */
	static boolean fed(LocalPlayer player, Bag bag) {
		return player.getFoodData().getFoodLevel() >= HEALS || bag.meals(Bag::food) > 0;
	}

	/** Not after a monster, not picking anything up and not on the way back. */
	boolean still() {
		return step == Step.NONE;
	}

	/** What it is doing instead of the task, or null. */
	String status() {
		if (step == Step.NONE && order == null) {
			return null;
		}
		ItemStack worst = worst();
		// Not with the sign for it, or the menu takes it for how far the job is. For a repair of its own that is right.
		return STATUS + (step == Step.RETURN ? order == null ? "going back to work" : "going back to where I began" : step == Step.NONE ? waitsFor() : target == null ? "picking up experience" : "going after a " + target.getType().toShortString().replace('_', ' '))
				+ (worst == null ? "" : ", " + Mending.called(worst) + " at " + Mending.percent(worst) + " percent")
				+ (order == null ? "" : ", " + order.missing(player) + " uses to go" + (Pilot.building() == null ? ", " + (int) (100 * done()) + "% done" : ""));
	}

	private String waitsFor() {
		return player.getHealth() < WELL + 2 ? "healing first" : day() ? "waiting for the night" : "waiting for monsters";
	}

	boolean day() {
		return terrain.level.dimensionType().hasSkyLight() && terrain.level.isBrightOutside();
	}

	/** Returns true while the task has to wait. Nobody is attacking right now. */
	boolean tick(Task task) {
		boolean busy = turn(task);
		guard.hunting = step != Step.NONE || order != null;
		return busy;
	}

	private boolean turn(Task task) {
		if (!Mending.on() || !task.longRunning() || terrain.level.getDifficulty() == Difficulty.PEACEFUL && step != Step.NONE) {
			drop();
			if (!Mending.on() && Outfit.owed(pilot.mc) && player.hurtTime == 0 && player.tickCount - clicked > bag.answer()) {
				// Switched off in the middle of it. What is in the other hand is of no use to anybody there.
				tidy();
			}
			return false;
		}
		int now = player.tickCount;
		remind();
		if (tend(now)) {
			return true;
		}
		return switch (step) {
			case NONE -> begin(task, now);
			case HUNT -> hunt(now);
			case RETURN -> comeBack(now);
		};
	}

	private void drop() {
		if (step != Step.NONE) {
			walker.cancel();
			target = null;
			step = Step.NONE;
		}
	}

	// ---- What is worn

	/** Something that this class puts into the other hand and takes out again. A shield or a totem in there stays. */
	private boolean handled(ItemStack stack) {
		return !stack.isEmpty() && Mending.mends(stack) && (order != null || Mending.tool(stack) || Wings.elytra(stack) || slot(stack) != null);
	}

	/** Where armour is worn, or null for anything else. An elytra is not armour. */
	private static EquipmentSlot slot(ItemStack stack) {
		var worn = stack.get(DataComponents.EQUIPPABLE);
		if (worn == null || Wings.elytra(stack)) {
			return null;
		}
		for (EquipmentSlot slot : ARMOUR) {
			if (worn.slot() == slot) {
				return slot;
			}
		}
		return null;
	}

	/** All that is carried, held and worn. */
	static List<ItemStack> things(LocalPlayer player) {
		List<ItemStack> all = new java.util.ArrayList<>(player.getInventory().getNonEquipmentItems());
		all.add(player.getOffhandItem());
		for (EquipmentSlot slot : ARMOUR) {
			all.add(player.getItemBySlot(slot));
		}
		all.removeIf(ItemStack::isEmpty);
		return all;
	}

	/** The one with the least left of all that it wears and carries, or null. With an order only of what that is about. */
	private ItemStack worst() {
		ItemStack worst = null;
		for (ItemStack stack : things(player)) {
			if (handled(stack) && stack.isDamaged() && (order == null || order.wants(stack)) && (worst == null || Mending.part(stack) < Mending.part(worst))) {
				worst = stack;
			}
		}
		return worst;
	}

	/** All uses of all of them, to see whether a hunt was good for anything. */
	private int uses() {
		int all = 0;
		for (ItemStack stack : things(player)) {
			all += handled(stack) ? Mending.left(stack) : 0;
		}
		return all;
	}

	/** The slot of the bag with the worst thing of this kind, or -1. */
	private int worstSlot(Predicate<ItemStack> wanted) {
		int worst = -1;
		for (int i = 0; i < BAG_SLOTS; i++) {
			ItemStack stack = player.getInventory().getItem(i);
			if (handled(stack) && wanted.test(stack) && (worst < 0 || Mending.part(stack) < Mending.part(player.getInventory().getItem(worst)))) {
				worst = i;
			}
		}
		return worst;
	}

	private void remind() {
		if (player.tickCount % 20 != 0 || order != null) {
			return;
		}
		Set<String> spent = new HashSet<>();
		for (ItemStack stack : player.getInventory().getNonEquipmentItems()) {
			if (Mending.spares(stack) && Mending.tool(stack) && Bag.uses(stack) <= 0) {
				spent.add(Mending.called(stack));
			}
		}
		if (Mending.spares(player.getOffhandItem()) && Mending.part(player.getOffhandItem()) < OF_USE) {
			spent.add(Mending.called(player.getOffhandItem()));
		}
		told.retainAll(spent);
		for (String name : spent) {
			if (told.add(name)) {
				pilot.say("My " + name + " is worn down to its reserve, so I leave it alone until it is mended.");
			}
		}
	}

	// ---- The other hand

	/**
	 * Changes hands between two blows, and does not wait until nobody has attacked for a while. One that it does not hit back may go on for
	 * ever, and until then the player's things would not be back in their places.
	 */
	private boolean calm() {
		return order != null || step == Step.NONE && Outfit.owed(pilot.mc);
	}

	/** Sees to it that experience gets at what needs it. Returns true while it makes room in the bag. */
	private boolean tend(int now) {
		if (player.containerMenu != player.inventoryMenu || !player.inventoryMenu.getCarried().isEmpty() || now - clicked <= bag.answer() || Slots.asking(player, bag.answer())
				|| !player.onGround() || player.isUsingItem() || pilot.wings.busy() || (calm() ? player.hurtTime > 0 : guard.alarmed())) {
			return false;
		}
		ItemStack other = player.getOffhandItem();
		boolean hunting = step != Step.NONE || order != null;
		if (!hunting && doffed.isEmpty() && Outfit.owed(pilot.mc)) {
			if (pilot.watching) {
				// The work is over, and so is this.
				tidy();
				return false;
			}
			if (pilot.wings.kept && plate(now)) {
				return false;
			}
			pilot.wings.kept = false;
			if (handled(other) && Outfit.handBack(pilot.mc, bag::changed)) {
				clicked = now;
				return false;
			}
		}
		if (pilot.watching && doffed.isEmpty()) {
			return false;
		}
		EquipmentSlot frail = frail();
		if (!other.isEmpty() && !handled(other) && !givesWay(other)) {
			if (frail != null && announce("frail " + frail.getName())) {
				pilot.trouble("My " + Mending.called(player.getItemBySlot(frail)) + " will not last much longer, and with something in my other hand I can't put it away. Take it off me or mend it.");
			}
			return false;
		}
		if (order != null && body(now, other)) {
			return false;
		}
		if (slot(other) == EquipmentSlot.CHEST && Wings.elytra(player.getItemBySlot(EquipmentSlot.CHEST)) && !pilot.wings.kept) {
			// A click that came to nothing puts on what is in the other hand, and that was the elytra.
			swap(armourAt(EquipmentSlot.CHEST), -1, now);
			return false;
		}
		EquipmentSlot place = slot(other);
		if (place != null && player.getItemBySlot(place).isEmpty()) {
			// Perhaps from an earlier job.
			doffed.add(place);
		}
		if (place != null && player.getItemBySlot(place).isEmpty() && Mending.part(other) >= WEAR_AGAIN) {
			doffed.remove(place);
			swap(armourAt(place), -1, now);
			return false;
		}
		if (frail != null) {
			if (!other.isEmpty()) {
				return putBack(now);
			}
			takeOff(frail, now);
			return false;
		}
		int wanted = hunting ? hungry(other) : usual(other);
		if (wanted >= 0) {
			swap(Inventory.isHotbarSlot(wanted) ? HOTBAR + wanted : wanted, wanted, now);
			return false;
		}
		if (order != null && order.alone && handled(other) && other.isDamaged() && !order.wants(other)) {
			// The chestplate, for example. It would only take its share.
			if (Outfit.handBack(pilot.mc, bag::changed)) {
				clicked = now;
				return false;
			}
			return putBack(now);
		}
		return !other.isEmpty() && !hunting && handled(other) && !stays(other) && putBack(now);
	}

	/** Food or blocks make room for the time of a hunt, and are put back after it. A totem or a shield only does for an order, and a totem never when it may be needed. */
	private boolean givesWay(ItemStack other) {
		boolean totem = Bag.id(other).equals("totem_of_undying");
		return order != null ? !totem || player.getHealth() >= WELL : step == Step.HUNT && !totem && !Bag.id(other).equals("shield");
	}

	// ---- The elytra on the body

	/** Wears the elytra in place of the chestplate while that is safe, so that a tool can be in the other hand. Returns true when it has changed something. */
	private boolean body(int now, ItemStack other) {
		ItemStack worn = player.getItemBySlot(EquipmentSlot.CHEST);
		if (Wings.elytra(worn)) {
			// Full, or not what it is about: the chestplate goes on again, and can mend as well.
			return pilot.wings.kept && !order.wants(worn) && plate(now);
		}
		if (!Wings.elytra(other) || !order.wants(other) || now - platedAt < NOT_AT_ONCE || !worn.isEmpty() && !safe() || EnchantmentHelper.has(worn, EnchantmentEffectComponents.PREVENT_ARMOR_CHANGE)
				|| !worn.isEmpty() && !Bag.id(worn).endsWith("_chestplate")) {
			return false;
		}
		// The chestplate is in the other hand then, one click away, until a tool needs that.
		swap(armourAt(EquipmentSlot.CHEST), -1, now);
		pilot.wings.kept = true;
		return true;
	}

	private boolean safe() {
		return player.getHealth() >= SAFE && !player.isOnFire() && guard.around(AROUND) <= FEW;
	}

	/** The chestplate on again. Returns whether it has clicked for that. */
	private boolean plate(int now) {
		int slot = Outfit.plate(pilot.mc);
		if (!Wings.elytra(player.getItemBySlot(EquipmentSlot.CHEST)) || slot < 0) {
			return false;
		}
		clicked = now;
		platedAt = now;
		pilot.wings.kept = false;
		Outfit.wear(pilot.mc, slot, EquipmentSlot.CHEST, bag::changed);
		Pilot.debug("chestplate on again, health " + player.getHealth() + ", " + guard.around(AROUND) + " around");
		return true;
	}

	/** Even in the middle of a fight, because that is where armour breaks: takes off what will not stand many more blows. */
	void save() {
		int now = player.tickCount;
		if (!Mending.on() || player.containerMenu != player.inventoryMenu || !player.inventoryMenu.getCarried().isEmpty() || now - clicked <= bag.answer() || pilot.wings.busy()) {
			return;
		}
		if (pilot.wings.kept && (player.getHealth() < UNSAFE || guard.around(AROUND) > FEW) && plate(now)) {
			return;
		}
		if (player.getHealth() < NEEDS_TOTEM && Outfit.was(pilot.mc, EquipmentSlot.OFFHAND).startsWith("minecraft:totem_of_undying") && Outfit.handBack(pilot.mc, bag::changed)) {
			clicked = now;
			return;
		}
		EquipmentSlot frail = frail();
		if (frail == null) {
			return;
		}
		ItemStack other = player.getOffhandItem();
		if (other.isEmpty()) {
			takeOff(frail, now);
		} else if (handled(other)) {
			int free = player.getInventory().getFreeSlot();
			if (free >= 0) {
				swap(Inventory.isHotbarSlot(free) ? HOTBAR + free : free, free, now);
			} else if (announce("full " + frail.getName())) {
				pilot.trouble("My " + Mending.called(player.getItemBySlot(frail)) + " is nearly worn out, and my bag is too full to put it away. Take it off me or make some room.");
			}
		}
	}

	private void takeOff(EquipmentSlot frail, int now) {
		pilot.say("My " + Mending.called(player.getItemBySlot(frail)) + " is nearly worn out. I carry it in my other hand, where it can mend, before it breaks.");
		doffed.add(frail);
		swap(armourAt(frail), -1, now);
	}

	private final Set<String> warned = new HashSet<>();

	private boolean announce(String what) {
		return warned.add(what);
	}

	/** Worn armour that must not take many more blows, or null. */
	private EquipmentSlot frail() {
		for (EquipmentSlot slot : ARMOUR) {
			ItemStack stack = player.getItemBySlot(slot);
			if (Mending.spares(stack) && !Wings.elytra(stack) && !EnchantmentHelper.has(stack, EnchantmentEffectComponents.PREVENT_ARMOR_CHANGE) && Mending.left(stack) <= Math.max(LAST_BLOWS, FRAIL * stack.getMaxDamage())) {
				return slot;
			}
		}
		return null;
	}

	/**
	 * What goes into the other hand for the time of the work: only what is of no use anywhere else. Some tools do something of their own
	 * when the click with the main hand comes to nothing, but a pickaxe does not. Returns the slot, or -1 when nothing is to be changed.
	 */
	private int usual(ItemStack other) {
		if (stays(other) && !Wings.elytra(other)) {
			return -1;
		}
		int slot = worstSlot(s -> slot(s) != null && doffed.contains(slot(s)) || Bag.id(s).endsWith("_pickaxe") && Bag.uses(s) <= 0);
		return slot >= 0 || Wings.elytra(other) ? slot : worstSlot(s -> Wings.elytra(s) && s.getDamageValue() >= WORTH);
	}

	private boolean stays(ItemStack other) {
		return Wings.elytra(other) || slot(other) != null && doffed.contains(slot(other)) || Bag.id(other).endsWith("_pickaxe") && (Mending.part(other) < OF_USE || Bag.uses(other) <= Mending.reserve(other) / 2);
	}

	/** On the hunt anything goes, but for what it fights with. */
	private int hungry(ItemStack other) {
		if (slot(other) != null && doffed.contains(slot(other)) && Mending.part(other) < WEAR_AGAIN) {
			// First that one, to have it on again.
			return -1;
		}
		ItemStack worn = player.getItemBySlot(EquipmentSlot.CHEST);
		if (order != null && !Wings.elytra(other) && !Wings.elytra(worn) && player.tickCount - platedAt >= NOT_AT_ONCE && (worn.isEmpty() || safe())) {
			// By way of the other hand onto the body, and then the hand is free for a tool.
			int wings = worstSlot(s -> Wings.elytra(s) && order.wants(s));
			if (wings >= 0) {
				return wings;
			}
		}
		int weapon = bag.weaponSlot();
		ItemStack sword = weapon < 0 ? ItemStack.EMPTY : player.getInventory().getItem(weapon);
		// A trident would be thrown by a stray click. That one mends in the main hand.
		int slot = worstSlot(s -> s != sword && (order != null ? order.wants(s) && !Bag.id(s).equals("trident") : s.getDamageValue() >= WORTH));
		if (order != null && !other.isEmpty() && !order.wants(other)) {
			return slot;
		}
		if (slot < 0 || other.isEmpty()) {
			return slot;
		}
		double need = Mending.part(player.getInventory().getItem(slot));
		double has = Mending.part(other);
		return has >= DONE && need < DONE || has >= ENOUGH && need < ENOUGH || has >= LOW && need < LOW ? slot : -1;
	}

	/** Back into the bag. Returns true while it throws out common stone and dirt for that, and nothing else. */
	private boolean putBack(int now) {
		for (int i = BAG_SLOTS - 1; i >= 0; i--) {
			if (player.getInventory().getItem(i).isEmpty()) {
				tossing = 0;
				swap(Inventory.isHotbarSlot(i) ? HOTBAR + i : i, i, now);
				return false;
			}
		}
		return ++tossing < MAX_TOSSING && bag.tossJunk(player.getYRot(), s -> true);
	}

	private static int armourAt(EquipmentSlot slot) {
		return ARMOUR_AT + java.util.Arrays.asList(ARMOUR).indexOf(slot);
	}

	/** Exchanges a place of the inventory screen with the other hand. slot: the same place in the bag, or -1. */
	private void swap(int place, int slot, int now) {
		clicked = now;
		Outfit.remember(pilot.mc, pilot.wings.usuallyWorn());
		pilot.mc.gameMode.handleContainerInput(player.inventoryMenu.containerId, place, OTHER_HAND, ContainerInput.SWAP, player);
		if (slot >= 0) {
			bag.changed(slot);
		}
		Pilot.debug("other hand: " + Bag.id(player.getOffhandItem()) + ", " + Mending.percent(player.getOffhandItem()) + " percent left");
	}

	/** The job is over: everything goes back to where it belongs. What can't go back now, Outfit puts back later. */
	void tidy() {
		order = null;
		Mending.asked = false;
		pilot.wings.kept = false;
		if (player != pilot.mc.player || player.isDeadOrDying() || player.containerMenu != player.inventoryMenu) {
			return;
		}
		if (!Outfit.owed(pilot.mc)) {
			doffed.clear();
			return;
		}
		boolean all = Outfit.restore(pilot.mc, bag::changed);
		clicked = player.tickCount;
		for (EquipmentSlot slot : EnumSet.copyOf(doffed)) {
			if (!player.getItemBySlot(slot).isEmpty()) {
				doffed.remove(slot);
				if (Mending.part(player.getItemBySlot(slot)) < WEAR_AGAIN) {
					pilot.trouble("I put your " + Mending.called(player.getItemBySlot(slot)) + " on again. There is only " + Mending.percent(player.getItemBySlot(slot)) + " percent left of it.");
				}
			}
		}
		if (!all && !player.getOffhandItem().isEmpty() && bag.full() && announce("no room")) {
			pilot.say("Your " + Mending.called(player.getOffhandItem()) + " is still in my other hand, because there is no room in the bag. I put it away as soon as there is some.");
		}
	}

	// ---- The hunt

	private int range() {
		return order == null ? RANGE : FAR;
	}

	private int upDown() {
		return order == null ? UP_DOWN : FAR_UP_DOWN;
	}

	/** With an order: goes for the next monster when it is fit for that, and otherwise back to where it began. */
	private boolean carryOut(int now) {
		if (now % 10 != 0 || now < again || met() || late() || pestered() || !player.onGround() || pilot.wings.busy()) {
			return false;
		}
		anchor = order.home;
		LivingEntity first = player.getHealth() < WELL + 2 || !fed(player, bag) || !bag.armed() || player.isInWater() || terrain.level.getDifficulty() == Difficulty.PEACEFUL ? null : next(now);
		if (first != null || !orbs().isEmpty()) {
			set(first, now);
			return true;
		}
		if (Math.sqrt(order.home.distSqr(terrain.feet())) > STRAYED && now >= homeAgain) {
			homeAgain = now + HOME_AGAIN;
			since = now;
			goHome();
			return true;
		}
		return false;
	}

	private void set(LivingEntity first, int now) {
		step = Step.HUNT;
		since = now;
		uses = uses();
		gained = false;
		target = first;
		targetSince = now;
		fallen = now;
		to = null;
		gathering = -1;
		announced = false;
	}

	private void goHome() {
		target = null;
		walker.cancel();
		step = Step.RETURN;
		walk(() -> {
			walker.start(PathSearch.near(anchor), true, Bag::scaffold);
			return Hands.Result.BUSY;
		});
	}

	private boolean begin(Task task, int now) {
		if (order != null) {
			return carryOut(now);
		}
		if (now % 20 != 0 || now < again) {
			return false;
		}
		ItemStack worst = worst();
		if (worst == null || Mending.part(worst) >= LOW) {
			lonely = 0;
			return false;
		}
		if (pilot.watching || task.hurries() || !bag.armed() || !player.onGround() || player.isInWater() || player.getHealth() < WELL || !fed() || terrain.level.getDifficulty() == Difficulty.PEACEFUL) {
			return false;
		}
		anchor = terrain.feet();
		LivingEntity first = next(now);
		if (first == null && orbs().isEmpty()) {
			if ((lonely += 20) == LONELY && now - saidAt >= SAY_AGAIN) {
				saidAt = now;
				boolean day = terrain.level.dimensionType().hasSkyLight() && terrain.level.isBrightOutside();
				pilot.say("My " + Mending.called(worst) + " is down to " + Mending.percent(worst) + " percent, and there is no monster around here that I may fight for experience"
						+ (day ? ". Most of them come at night" : "") + ". I go on working, and mend it when some are about.");
			}
			return false;
		}
		lonely = 0;
		set(first, now);
		return true;
	}

	private boolean fed() {
		return order != null ? fed(player, bag) : player.getFoodData().getFoodLevel() > HUNGRY || bag.meals(Bag::food) > 0;
	}

	private boolean hunt(int now) {
		ItemStack worst = worst();
		if (order != null && (met() || late() || pestered())) {
			// The task has the word on that.
			return orbs().isEmpty() && end(now, null) || gather(now) || end(now, null);
		}
		if (worst == null || order == null && Mending.part(worst) >= ENOUGH) {
			return end(now, "Everything is mended well enough. I go on working.");
		}
		if (player.getHealth() < HURT || !fed()) {
			return end(now, player.getHealth() < HURT ? "I am too badly hurt to fight for more experience, so I leave it for now." : "I am hungry and have nothing to eat, so I leave the monsters alone for now.");
		}
		if (!bag.armed()) {
			return end(now, "I have nothing left to fight with, so I leave the monsters alone for now.");
		}
		if (order == null && now - since > LONGEST) {
			return end(now, "That is enough fighting for now. My " + Mending.called(worst) + " is at " + Mending.percent(worst) + " percent. I go on working.");
		}
		if (player.isInWater() && !player.onGround()) {
			return end(now, null);
		}
		if (gather(now)) {
			gained = true;
			return true;
		}
		if (order == null && !announced && target != null && target.distanceTo(player) < CLOSE && now - saidAt >= SAY_AGAIN / 4) {
			// Only once it is sure to get there.
			announced = true;
			saidAt = now;
			pilot.say("My " + Mending.called(worst) + " is down to " + Mending.percent(worst) + " percent. I fight the monsters around here for experience to mend it.");
		}
		if (target != null && (!target.isAlive() || !near(target.blockPosition()) || !prey.fair(target))) {
			fallen = target.isAlive() ? fallen : now;
			target = null;
			walker.cancel();
		}
		if (target == null) {
			if (now - fallen < DROPS) {
				return true;
			}
			target = next(now);
			targetSince = now;
			if (target == null) {
				return end(now, null);
			}
		}
		bag.wield();
		if (now - targetSince > EACH || !go(target.blockPosition())) {
			skipped.put(target.getId(), now + SKIP);
			target = null;
			walker.cancel();
		}
		return true;
	}

	/** The nearest one that it may go after, or null. */
	private LivingEntity next(int now) {
		skipped.values().removeIf(until -> until < now);
		return terrain.level.getEntitiesOfClass(LivingEntity.class, new net.minecraft.world.phys.AABB(anchor).inflate(range(), upDown(), range()), e -> !skipped.containsKey(e.getId()) && near(e.blockPosition()) && prey.fair(e))
				.stream().min(Comparator.comparingDouble(e -> e.distanceToSqr(player))).orElse(null);
	}

	/** Close enough to where it was called away, and not inside the build. */
	private boolean near(BlockPos pos) {
		return Math.hypot(pos.getX() - anchor.getX(), pos.getZ() - anchor.getZ()) <= range() && Math.abs(pos.getY() - anchor.getY()) <= upDown() && !pilot.site.test(pos);
	}

	private List<ExperienceOrb> orbs() {
		return terrain.level.getEntitiesOfClass(ExperienceOrb.class, player.getBoundingBox().inflate(ORBS, ORBS / 2, ORBS), o -> o.isAlive() && !left.contains(o.getId()));
	}

	/** Lets the experience come, with the worst thing in hand, and fetches what does not. Returns true while there is some. */
	private boolean gather(int now) {
		List<ExperienceOrb> orbs = orbs();
		if (orbs.isEmpty()) {
			gathering = -1;
			return false;
		}
		if (gathering < 0) {
			gathering = now;
			walker.cancel();
			to = null;
		}
		ExperienceOrb orb = orbs.stream().min(Comparator.comparingDouble(o -> o.distanceToSqr(player))).orElseThrow();
		if (now - gathering > GATHER_LIMIT) {
			// Stuck behind a block, for example.
			orbs.forEach(o -> left.add(o.getId()));
			gathering = -1;
			walker.cancel();
			return false;
		}
		int slot = worstSlot(s -> order != null ? order.wants(s) : s.getDamageValue() >= WORTH);
		if (slot < 0 && order != null && order.alone && player.getMainHandItem().isDamaged() && Mending.mends(player.getMainHandItem())) {
			// The sword would only take its share.
			slot = bag.bareSlot();
		}
		if (slot >= 0) {
			bag.hold(slot);
		}
		if ((orb.distanceTo(player) > DRAWN || now - gathering > COMES_BY_ITSELF) && !go(orb.blockPosition())) {
			orbs.stream().filter(o -> o.distanceTo(orb) < 2).forEach(o -> left.add(o.getId()));
			walker.cancel();
		}
		return true;
	}

	/** Returns false when there is no way. */
	private boolean go(BlockPos where) {
		if (!walker.active() || to == null || to.distSqr(where) > 9) {
			to = where.immutable();
			walk(() -> {
				walker.start(PathSearch.near(to), false, null, order == null ? Task.ITEM_NODES : FAR_NODES);
				return Hands.Result.BUSY;
			});
		}
		Hands.Result result = walk(walker::tick);
		if (pilot.tricks.on(Tricks.Kind.PACE)) {
			pilot.controls.pace = Math.max(pilot.controls.pace, Tricks.RUN);
		}
		return result != Hands.Result.FAILED;
	}

	/** Not too far, not over somebody's field, and never down where there is no way up again. */
	private Hands.Result walk(java.util.function.Supplier<Hands.Result> part) {
		Predicate<BlockPos> bounds = terrain.bounds;
		int drop = terrain.maxDrop;
		boolean soft = terrain.soft;
		terrain.bounds = p -> Math.hypot(p.getX() - anchor.getX(), p.getZ() - anchor.getZ()) <= range() + 4 && Math.abs(p.getY() - anchor.getY()) <= upDown() + 4 && !terrain.state(p.below()).is(Blocks.FARMLAND);
		terrain.maxDrop = Terrain.SAFE_DROP;
		terrain.soft = false;
		try {
			return part.get();
		} finally {
			terrain.bounds = bounds;
			terrain.maxDrop = drop;
			terrain.soft = soft;
		}
	}

	private boolean end(int now, String why) {
		boolean good = gained;
		Pilot.debug("the hunt is over after " + (now - since) + " ticks, " + (uses() - uses) + " uses more: " + (why == null ? "no more monsters" : why));
		again = now + (order != null ? PAUSE : good ? BREAK : LONG_BREAK);
		if (why != null && (announced || order != null && now - saidAt >= SAY_AGAIN / 10)) {
			saidAt = order == null ? saidAt : now;
			pilot.say(why);
		}
		since = now;
		goHome();
		return true;
	}

	private boolean comeBack(int now) {
		// Whatever has not worked by then, the task looks for its own way.
		if (now - since > HOME_LIMIT || !walker.active() || walk(walker::tick) != Hands.Result.BUSY) {
			drop();
			return false;
		}
		if (pilot.tricks.on(Tricks.Kind.PACE)) {
			pilot.controls.pace = Math.max(pilot.controls.pace, Tricks.RUN);
		}
		return true;
	}
}
