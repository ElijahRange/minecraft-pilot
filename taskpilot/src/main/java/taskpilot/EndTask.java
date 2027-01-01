package taskpilot;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;
import java.util.stream.Stream;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.util.Mth;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Enderman;
import net.minecraft.world.entity.monster.Shulker;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.ShulkerBullet;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.ShulkerBoxMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.EnderChestBlockEntity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/** Goes from end city to end city, kills the shulkers, takes the shells and what else is worth it, and comes back. */
final class EndTask extends Task {
	static final int RADIUS = 1600;
	private static final float LEAVE_BELOW = 6;
	private static final float LEAVE_HIGH_BELOW = 3;
	private static final float HURT = 11;
	private static final float HEALED = 17;
	private static final int CABIN_LIMIT = 1600;
	private static final int CABIN_BLOCKS = 9;
	/** Kept for the way back and for hiding. */
	private static final int RESERVE = 24;
	/** What a block is worth on the way to a city: digging it out takes longer than walking round a hole. */
	private static final double DEAR = 2 * EndWay.PLACE;
	/** A way it knows takes at least so many parts of the map, or it is not worth looking for. */
	private static final int KNOWN = 3;
	/** Towers are climbed on stairs of its own. */
	private static final int CLIMB = 90;
	private static final int STRETCH = 40;
	private static final int SEES = 40;
	private static final int QUIET = 40;
	private static final int FIGHT_LIMIT = 1500;
	private static final int SPOILS_SOON = 3000;
	/** An iron pickaxe without anything on it takes about 110 ticks for an ender chest. */
	private static final int DIG_VAULT = 400;
	private static final int FILL_GAPS = 150;
	/** What falls further than that is as good as gone. */
	private static final int DEEP = 4;
	private static final int ROLLS = 12;
	private static final int KEEP_FREE = 3;
	/** Loot leaves room for the blocks of the next bridge. */
	private static final int LOOT_FREE = 8;
	/** So much in the bag is worth a stop at the ender chest: four shells or one elytra. */
	private static final double STORE_AT = 10;
	/** Far enough to find land from the middle of a bridge. */
	private static final int PIT_RADIUS = 48;
	private static final double SHULKER_SIGHT = 17;
	private static final int BAG_SLOTS = 36;
	/** What it does with the ender chest: puts it down, puts things in, takes it along, or fills shulker boxes beside it. */
	private static final int PUT = 0;
	private static final int OPEN = 1;
	private static final int ALONG = 2;
	private static final int PACK = 3;
	/** From this far on it flies. */
	private static final int FLY_FROM = 64;
	/** Within this distance of the place it came from, it is there again. */
	private static final double SAME_PLACE = 48;
	/** So long it waits over a place for the land there to load. */
	private static final int SEARCH_HOVER = 300;
	/** So many uses of other elytra it wants to have before it packs one away. */
	private static final int WINGS_LEFT = 100;
	/** So often in one city it empties the ender chest again to pack what is in there. */
	private static final int REPACKS = 3;
	/** So near it goes for a box that was still out when it was stopped. */
	private static final double FETCH_BOX = 48;
	private static final double FETCH_CHEST = 8;
	private static final int CHEST_TRIES = 4;
	/** Without a seed: after this many blocks it plans again with the land it has seen since. */
	private static final int PLAN_AGAIN = 64;
	private static final int GIVE_UP_AFTER = 40;
	/** Ticks off the ground during which nothing is planned. Longer than that and it hangs on something. */
	private static final int ALOFT = 40;
	/** Time to get a roof overhead before it leaves. The server ignores further hits that long. */
	private static final int GRACE = 10;
	/** With a bit more health left it can wait longer: in good armour a bullet takes less than one. */
	private static final int LONG_GRACE = 40;
	private static final int BLOCKS_PER_CITY = 150;
	/** With an elytra it takes far fewer: it flies up instead of building stairs. */
	private static final int BLOCKS_FLYING = 50;
	/** Without Mending the elytra has to last: so many blocks of flight it keeps for every city that is left. */
	/** Blocks through the air it keeps for getting to the next city, whatever else it could fly for. */
	private static final int NEXT_FLIGHT = 1000;
	/** It hunts for so many blocks more than it needs, so that it does not have to again right away. */
	private static final int HUNT_MORE = 1000;
	/** An elytra with less damage than this is as good as new. */
	private static final int WHOLE = 30;
	private static final int HUNT_SIGHT = 60;
	/** Ticks without a single enderman to go for, and without the elytra getting any better, before it gives up. */
	private static final int HUNT_IDLE = 1200;
	private static final int HUNT_POOR = 4000;
	private static final int ORBS = 60;
	/** Looks at one for so long at most. By then it should be angry. */
	private static final int STARE = 60;
	/** So long an angry one has to come, or one that it walks to may take. */
	private static final int COMING = 300;
	private static final int WALKING = 800;
	/** Healthy enough to take on endermen in the open, one or two at a time. */
	private static final float HUNT_FROM = 15;
	private static final float HUNT_SAFE = 12;
	/** So many cities, when nobody has said how many. */
	private static final int ENDLESS = 1000000;
	/** So many cities ahead it thinks when it reckons what it will need. */
	private static final int AHEAD = 5;
	/** After flying, it bridges no more than this to a city. */
	private static final int BRIDGE = 150;
	/** So far from a city it still goes there on foot when it has come down in the wrong place. */
	private static final int AFOOT = 200;
	/** Closer than this to where it was last, it goes on with the trip. */
	private static final int SAME_TRIP = 200;
	/** How far it walks in the time it takes to get off the ground and down again, and what a block through the air is compared to that. */
	private static final double LIFT = 9;
	private static final double THROUGH_AIR = 0.5;
	private static final int HOP_IN = 100;
	/** With so much left in the pickaxes it can always dig what it needs. */
	private static final int PLENTY = 150;
	private static final String USED_UP = "My pickaxes are nearly used up and I have hardly any blocks left";
	/** So close to something, a few of the blocks for the way back may go: down for more and up again takes far more. */
	private static final double CLOSE_BY = 10;
	private static final int LAST_BIT = 8;
	private static final int FARTHEST_GAP = 60;
	/** Something to pick up that near is no trouble, even with everything used up. */
	private static final double STEPS_AWAY = 16;
	private static final int CUT_OFF = 200;
	private static final double ENDERMAN_CLOSE = 5;
	private static final int HOLD = 150;
	private static final int DIGS = 4;
	private static final int HOME_DIGS = 6;
	/** On the way back it digs at most once within this distance. */
	private static final int DIG_APART = 24;
	private static final double ANGRY_NEAR = 14;
	private static final double BULLET_REACH = 4.2;

	private enum Stage { MAP, GATHER, GO, FLY, CITY, STORE, HOME, HUNT }

	private enum Kind { ITEM, SHULKER, LOOK, ELYTRA, CHEST, VAULT }

	private record Chore(Kind kind, Entity thing, BlockPos spot) {
		Object key() {
			// Having stored things in an ender chest does not mean that it cannot be dug up.
			return kind == Kind.VAULT ? kind + " " + spot.toShortString() : thing == null ? spot : (Object) thing.getId();
		}

		Vec3 place() {
			return thing == null ? Vec3.atCenterOf(spot) : thing.position();
		}
	}

	private final LocalPlayer player;
	private final Level level;
	private final EndMemory memory;
	private final EndHands arm;
	private final EndWalk walk;
	final EndClicks once;
	private final EndPack pack;
	private final EndFly wing;
	private final Integer cities;

	private Stage stage = Stage.MAP;
	private int now;
	private List<Shulker> shulkers = List.of();
	private List<Enderman> endermen = List.of();
	private List<ShulkerBullet> bullets = List.of();

	private float health;
	private boolean rescuing;
	private int aloft;
	/** The limit after a start with little health, until there is more. Negative when not needed. */
	private float weak = -1;
	private int lowSince = -1;
	/** Angry endermen that could not get to it for a long time. */
	private final Set<Integer> cutOff = new HashSet<>();
	private int lastClose;
	/** Ticks it has held back a hit because of somebody beside the target. */
	private final Map<Integer, Integer> held = new HashMap<>();
	private String entered;
	private EndMap.City visited;
	private int digs;
	private int homeDigs;
	private BlockPos homeDug;
	private int homeNeeds;
	private int landNeeds;
	private int needsAt = -1;
	private int missed;
	private int hits;
	private int lastHit;
	private BlockPos cabin;
	private int cabinSince;
	private final List<BlockPos> unpack = new ArrayList<>();
	private int unpackUntil;
	private final Map<Integer, Integer> fought = new HashMap<>();
	private final Map<Integer, Shulker> wounded = new HashMap<>();
	private final Map<Integer, Integer> struck = new HashMap<>();

	/** Null when the seed is known. */
	private final EndSearch search;
	private BlockPos planned;
	private String told;
	private int looked;
	private final Set<BlockPos> listed = new HashSet<>();

	/** The city it flies to or has landed near, until it is there. Null on the way home. */
	private EndMap.City bound;
	/** Cities it could not land at. Another time it tries again. */
	private final Set<String> left = new HashSet<>();
	/** It could not fly home. */
	private boolean walksHome;
	private CompletableFuture<EndMap.City> nearest;
	private boolean flightTold;
	private CompletableFuture<Boolean> agrees;
	private boolean sure;
	private CompletableFuture<EndMap.Leg> asked;
	private EndMap.Leg leg;
	private List<BlockPos> line = List.of();
	private int passed;
	private int aim;
	private int fails;

	private int gatherTo;
	private boolean gathered;
	private BlockPos pit;
	private boolean inPit;
	private int gatherFails;
	private boolean wentDown;
	/** On its way back to the last land where it can dig. */
	private boolean retreating;
	/** What it goes on with once it has the blocks. */
	private Stage after = Stage.MAP;
	/** Places to dig that it could not get to. */
	private final List<BlockPos> badPits = new ArrayList<>();
	private boolean grounded;

	private Chore chore;
	private boolean arrived;
	private boolean closeBy;
	private int waited;
	private Vec3 aimedAt;
	private final Map<Object, Integer> failed = new HashMap<>();
	private final Map<BlockPos, Integer> unseen = new HashMap<>();
	private final List<BlockPos> chests = new ArrayList<>();
	private BlockPos elytra;
	private int quiet;
	private boolean found;
	private int settle;
	private int clicks;

	private BlockPos chestAt;
	/** PUT, OPEN, ALONG or PACK. */
	private int storing;
	/** Everything goes into shulker boxes first. */
	private boolean packing;
	/** First it takes out of the ender chest what it has put in there loose. */
	private boolean taking;
	/** Without an ender chest: the boxes stay in the bag. */
	private boolean chestless;
	/** The slots of the ender chest that were empty before it put anything in. */
	private Set<Integer> blank = Set.of();
	private int repacks;
	/** Whether it has looked for the box that was out when it was stopped the last time. */
	private boolean recovered;
	private boolean chestTried;
	/** Something has gone into a shulker box since the start. */
	private boolean boxedSome;
	/** It only went for the ender chest, nothing was put away. */
	private boolean fetched;
	private int dressed;
	/** When and where it set out for the next city, or negative. */
	private int began = -1;
	private BlockPos beganAt;
	private int storeTicks;
	private int chestFails;
	/** Whether it has put down the chest itself, and may take it along again. */
	private boolean ours;
	private Stage back;
	private int storeAgain;
	private int stored;
	/** Whether anything went into the ender chest since the start. */
	private boolean carriedAway;
	/** What is worth something and still in the bag, because the ender chest had no room for it. */
	private double unstored;
	private boolean fullTold;
	/** Cities since the last time it put things away. */
	private int carried;
	/** Ender chests that stand in the city. With Silk Touch it takes them all along. */
	private final Set<BlockPos> vaults = new HashSet<>();
	private int dugUp;
	private int dugUpBefore;
	private int rolled;
	private boolean silkTold;

	private int kills;
	private int killsBefore;
	/** What the ticks, the blocks and the pickaxes went into since the last city, for the log. */
	private final Map<String, int[]> ledger = new java.util.TreeMap<>();
	private String doing = "start";
	private int placedBefore;
	private int minedBefore;
	private int shellsBefore;
	private int cleared;
	private int elytras;
	/** No more cities. */
	private boolean over;
	/** Told to go back to where the trip began. By itself it never does. */
	private boolean homeward;
	/** Has looked for a quiet place to stop at. */
	private boolean quieted;
	/** How far the elytra shall last after the hunt, in blocks. */
	private double huntFor;
	/** It has tried, and there was nothing to be had. */
	private boolean huntless;
	private boolean huntDown;
	private int huntIdle;
	private int huntBest;
	private int huntBestAt;
	private Enderman prey;
	/** The one it has last set out for on foot. */
	private Enderman walks;
	private int preySince;
	private int orbsSince;
	private final Set<Integer> badPrey = new HashSet<>();
	private int hunted;
	/** Flying from one place in the city to another. */
	private boolean hopping;
	private int hops;
	private boolean light;
	private int lightAt = -1;
	private boolean resumed;
	private String why = "";

	/** cities: how many to clear, or null to go on with the last trip or without an end. 0: back to where the trip began. */
	EndTask(Pilot pilot, Integer cities) {
		super(pilot);
		this.player = terrain.player;
		this.level = terrain.level;
		this.memory = EndMemory.of(net.minecraft.client.Minecraft.getInstance());
		this.arm = new EndHands(pilot);
		this.walk = new EndWalk(pilot, arm);
		this.once = new EndClicks(arm);
		this.pack = new EndPack(this, pilot, arm, walk, memory);
		this.wing = new EndFly(pilot, arm, walk);
		this.cities = cities;
		this.health = player.getHealth();
		this.search = memory.seed == null ? new EndSearch(level, memory) : null;
	}

	@Override
	String check() {
		if (level.dimension() != Level.END) {
			return "Start this in the End, on one of the outer islands.";
		}
		if (Math.hypot(player.getX(), player.getZ()) < EndMap.OUTER - 100) {
			return "This only works on the outer islands. Go through one of the small gateways first.";
		}
		if (!player.onGround()) {
			return "Land first.";
		}
		homeward = cities != null && cities == 0;
		boolean near = memory.home != null && memory.trail.stream().anyMatch(p -> p.closerThan(player.blockPosition(), 24));
		// Stopped in the air, it can have come down anywhere. Far from there the player has been away and brings other things.
		boolean known = near || (memory.home != null && memory.flown
				&& (homeward ? canFly(memory.home) : memory.at != null && flat(memory.at, player.blockPosition()) < SAME_TRIP));
		if (known && !near) {
			memory.trail.clear();
			memory.ground.clear();
		}
		if (homeward && !known) {
			return "I know no way back from here.";
		}
		known &= homeward || cities != null || memory.citiesLeft > 0;
		if (!homeward && !arm.armed()) {
			return "I need a sword or an axe that isn't nearly broken.";
		}
		if (!homeward && !canHeal()) {
			return "I need something to eat first.";
		}
		if (health <= LEAVE_BELOW) {
			weak = Math.max(0, health - 1);
		}
		// Its own bridges look like land the seed knows nothing about.
		sure = near;
		resumed = known;
		if (!known) {
			memory.arrived();
			memory.home = walk.anchor();
			memory.citiesLeft = cities == null ? ENDLESS : cities;
			bring();
		} else if (cities != null) {
			memory.citiesLeft = cities;
		}
		over = homeward;
		memory.save();
		return null;
	}

	/** Remembers what the player has with them that is not loot, however much it looks like it. */
	private void bring() {
		memory.own.clear();
		for (int i = 0; i < BAG_SLOTS; i++) {
			bring(player.getInventory().getItem(i));
		}
		for (EquipmentSlot slot : EquipmentSlot.values()) {
			if (slot.isArmor()) {
				bring(player.getItemBySlot(slot));
			}
		}
		bring(player.getOffhandItem());
	}

	private void bring(ItemStack stack) {
		if (stack.isDamageableItem() || (Packer.box(stack) && !Packer.empty(stack))) {
			memory.own.merge(EndPack.kind(stack), stack.getCount(), Integer::sum);
		}
	}

	@Override
	String warning() {
		List<String> missing = new ArrayList<>();
		if (!arm.masked()) {
			missing.add("a carved pumpkin on the head, then no enderman gets angry because you look at it");
		}
		if (!canDig()) {
			missing.add("a pickaxe, without it I can only use the " + arm.blocks() + " blocks you carry");
		} else if (bag.pickaxeUses() + arm.blocks() < (light() ? BLOCKS_FLYING : BLOCKS_PER_CITY) * Math.min(memory.citiesLeft, AHEAD)) {
			missing.add("more pickaxes, yours last for about " + bag.pickaxeUses() + " blocks");
		}
		if (!arm.hasFood()) {
			missing.add("food");
		}
		if (!arm.silkTouch()) {
			missing.add("a Silk Touch pickaxe, then I take along every ender chest that stands in a city" + (enderChests() == 0 ? " and put away in them what I find as I go"
					: ", get yours back and can put things away after every few shells. Without it every ender chest works only once"));
		} else if (enderChests() == 0) {
			missing.add("an ender chest, then I put away what I find as I go. So I do that only once I have found one in a city");
		}
		if (memory.fly && wings() == 0) {
			missing.add("an elytra, then I fly from city to city instead of building bridges, no rockets needed. If I find one in a ship, I use that");
		}
		if (pack.boxes() == 0 && memory.boxed.isEmpty()) {
			missing.add("an empty shulker box or two, then everything I find goes in there and takes up one slot");
		}
		if (!pilot.tricks.on(Tricks.Kind.FALL)) {
			missing.add("the fall cheat (/pilot cheat fall on)");
		}
		String trip = homeward ? "Going back to " + memory.home.toShortString() + "."
				: (memory.citiesLeft > ENDLESS / 2 ? "Going from city to city until you stop me" : "Going for " + memory.citiesLeft + (memory.citiesLeft == 1 ? " city" : " cities"))
				+ ", always further out. I don't come back by myself, for that there is /pilot end home.";
		if (wings() > 0) {
			trip += memory.fly ? " I fly, the elytra lasts for about " + (int) wings() + " blocks" + (wing.mends() ? " and gets mended by what the shulkers leave behind." : ".") : " On foot, because flying is off (/pilot end fly on).";
		}
		if (search != null) {
			trip += " I don't know the seed, so I look for the cities myself. That takes longer than with /pilot end seed <number>.";
		}
		if (memory.box != null && !nearby(memory.box)) {
			trip += " A shulker box with loot from last time may still be at " + memory.box.toShortString() + ", too far from here for me to fetch it.";
		}
		return missing.isEmpty() ? trip : trip + " Safer with: " + String.join("; ", missing) + ".";
	}

	@Override
	boolean longRunning() {
		return true;
	}

	@Override
	boolean selfReliant() {
		return true;
	}

	@Override
	float healthLimit() {
		if (rescuing || aloft()) {
			return 0;
		}
		float limit = cabin != null && whole() ? 1 : floating() && high() ? LEAVE_HIGH_BELOW : LEAVE_BELOW;
		if (player.getHealth() > LEAVE_BELOW) {
			lowSince = -1;
			weak = -1;
			return limit;
		}
		if (weak >= 0) {
			return Math.min(limit, weak);
		}
		if (!floating() || arm.blocks() == 0 || closed(roof(walk.anchor()))) {
			return limit;
		}
		// It goes on floating after coming back, so first there has to be something overhead.
		if (lowSince < 0) {
			lowSince = now;
		}
		int waiting = now - lowSince;
		return waiting < GRACE ? Math.min(limit, 1) : waiting < LONG_GRACE ? Math.min(limit, LEAVE_HIGH_BELOW) : limit;
	}

	/** Whoever leaves up there falls when they come back, and then nothing catches them. */
	private boolean high() {
		BlockPos feet = player.blockPosition();
		for (int down = 1; down <= 4; down++) {
			if (walk.floor(feet.below(down))) {
				return false;
			}
		}
		return true;
	}

	@Override
	void stopped() {
		if (aloft()) {
			pilot.say("You are in the air" + (player.isFallFlying() ? " with the elytra open" : "") + ". Take over!");
		}
		walk.stop();
		wing.tidy();
		memory.save();
		if (memory.box != null && nearby(memory.box)) {
			pilot.say("My shulker box with loot is still at " + memory.box.toShortString() + ". When I start again, I get it first.");
		}
		if (stage == Stage.STORE && ours && standing()) {
			pilot.say("Your ender chest is still standing at " + chestAt.toShortString() + "." + (arm.silkTouch() ? " When I start again near it, I take it along." : ""));
		}
	}

	private boolean nearby(BlockPos pos) {
		return pos.closerThan(player.blockPosition(), FETCH_BOX);
	}

	@Override
	String status() {
		String doing = switch (stage) {
			case MAP -> "looking at the map";
			case GATHER -> "digging blocks, " + arm.blocks() + " of " + gatherTo;
			case GO -> EndSearch.guess(leg.city()) ? "looking for a city" : "on the way to a city, " + (int) leg.city().distance(player.blockPosition()) + " blocks";
			case FLY -> bound == null ? homeward ? "flying back, " + (int) flat(memory.home, player.blockPosition()) + " blocks" : "looking for a quiet place"
					: EndSearch.guess(bound) ? "looking for a city from the air" : "flying to a city, " + (int) bound.distance(player.blockPosition()) + " blocks";
			case CITY -> "in a city" + (chore == null ? "" : ", " + switch (chore.kind()) {
				case ITEM -> "picking up";
				case SHULKER -> "after a shulker";
				case LOOK -> "looking for shulkers";
				case ELYTRA -> "going to the ship";
				case CHEST -> "going to a chest";
				case VAULT -> "digging up an ender chest";
			});
			case STORE -> pack.busy() ? "packing things into a shulker box" : "putting things into the ender chest";
			case HOME -> "on the way back";
			case HUNT -> "hunting endermen to mend the elytra, " + hunted + " so far";
		};
		String danger = cabin != null ? ", hiding" : player.hasEffect(MobEffects.LEVITATION) ? ", floating" : "";
		danger += EndFly.uses(player) > 0 ? ", elytra " + EndFly.uses(player) + " uses" : "";
		return "End: " + doing + danger + ", " + kills + " shulkers, " + shells() + " shells, " + arm.blocks() + " blocks";
	}

	private int shells() {
		return stored + bag.count(EndTask::shell);
	}

	static boolean shell(ItemStack stack) {
		return Bag.id(stack).equals("shulker_shell");
	}

	// ---- Every tick ----

	@Override
	void tick() {
		now++;
		if (now % 20 == 0 && (player.onGround() || aloft())) {
			memory.at = player.blockPosition();
			if (aloft() && now % 200 == 0) {
				memory.save();
			}
		}
		book();
		arm.begin();
		once.tick(player.containerMenu.containerId);
		look();
		if (search != null) {
			search.scan(player.blockPosition());
		}
		if (aloft()) {
			doing = stage == Stage.FLY ? "fly" : "hop";
			swat();
			if (stage == Stage.FLY) {
				fly();
			} else {
				hop();
			}
			return;
		}
		arm.gaze(endermen);
		if (!hopping && stage != Stage.FLY) {
			wing.tend();
		}
		if (pilot.boxes.isOpen()) {
			doing = "chest";
			boolean store = stage == Stage.STORE;
			boolean box = player.containerMenu instanceof ShulkerBoxMenu;
			boolean right = !store ? !enderOpen() && !box : box ? pack.filling() : enderOpen() && storing == OPEN;
			if (!right || (store && (floating() || threatened(ANGRY_NEAR)))) {
				// With lag it can open when the next job has begun. Nothing of the player's may ever be taken out of the ender chest.
				if (right && !box && !taking && clicks > 0) {
					noteLoose();
				}
				pilot.boxes.close();
			} else if (box) {
				pack.fill();
			} else if (store && taking) {
				unload();
			} else if (store) {
				stash();
			} else {
				empty();
			}
			return;
		}
		if (player.onGround() && cabin == null && walk.floor(player.blockPosition().below()) && memory.walked(player.blockPosition())) {
			stepped();
		}
		rescuing = rescue();
		if (rescuing) {
			doing = "rescue";
			return;
		}
		aloft = player.onGround() ? 0 : aloft + 1;
		if (!player.onGround() && !floating() && (aloft < ALOFT || player.getDeltaMovement().y < -0.3)) {
			// Nothing is judged or planned in mid-air. A new way would lead into the next column, which may have no floor.
			doing = "fall";
			if (walk.falling()) {
				walk.tick();
			} else {
				walk.stand();
			}
			return;
		}
		doing = "danger";
		if (danger()) {
			doing = cabin != null ? "hide" : floating() ? "float" : !unpack.isEmpty() ? "unpack" : player.isUsingItem() ? "eat" : "fight";
			return;
		}
		if (hopping) {
			doing = "hop";
			hop();
			return;
		}
		doing = stage.name().toLowerCase();
		switch (stage) {
			case MAP -> map();
			case GATHER -> gather();
			case GO -> go();
			case FLY -> fly();
			case CITY -> city();
			case STORE -> store();
			case HOME -> home();
			case HUNT -> hunt();
		}
		if (stage == Stage.CITY) {
			doing = chore == null ? "think" : chore.kind().name().toLowerCase() + (arrived ? ", there" : walk.searching() ? ", search" : ", way");
		}
	}

	private void book() {
		int[] sums = ledger.computeIfAbsent(doing, k -> new int[3]);
		sums[0]++;
		sums[1] += arm.placed - placedBefore;
		sums[2] += arm.mined - minedBefore;
		placedBefore = arm.placed;
		minedBefore = arm.mined;
	}

	private void balance(String what) {
		StringBuilder line = new StringBuilder();
		int[] all = new int[3];
		for (Map.Entry<String, int[]> entry : ledger.entrySet()) {
			int[] sums = entry.getValue();
			line.append(line.isEmpty() ? "" : "; ").append(entry.getKey()).append(' ').append(sums[0]).append('/').append(sums[1]).append('/').append(sums[2]);
			for (int i = 0; i < 3; i++) {
				all[i] += sums[i];
			}
		}
		Pilot.debug("end ledger " + what + ": " + all[0] + " ticks, " + all[1] + " blocks placed, " + all[2] + " dug, " + hops + " flights so far. ticks/placed/dug: " + line);
		ledger.clear();
	}

	@Override
	boolean aloft() {
		return (stage == Stage.FLY || hopping) && wing.aloft();
	}

	private void look() {
		AABB box = player.getBoundingBox();
		endermen = level.getEntitiesOfClass(Enderman.class, box.inflate(64), LivingEntity::isAlive);
		shulkers = level.getEntitiesOfClass(Shulker.class, box.inflate(100), LivingEntity::isAlive);
		bullets = level.getEntitiesOfClass(ShulkerBullet.class, box.inflate(6), Entity::isAlive);
		walk.solid = shulkers.stream().map(Entity::getBoundingBox).toList();
		wounded.values().removeIf(s -> {
			if (s.isDeadOrDying()) {
				kills++;
				Pilot.debug("end kill after " + fought.getOrDefault(s.getId(), 0) + " ticks of fighting");
				return true;
			}
			return s.isRemoved();
		});
		if (player.getHealth() < health - 0.5f) {
			hits = now - lastHit > 200 ? 1 : hits + 1;
			lastHit = now;
		}
		health = player.getHealth();
	}

	private boolean floating() {
		return player.hasEffect(MobEffects.LEVITATION);
	}

	/** Falling into the void although that should not happen. */
	private boolean rescue() {
		double speed = player.getDeltaMovement().y;
		if (player.onGround() || floating() || speed > -0.15 || walk.leaping()) {
			return false;
		}
		BlockPos at = player.blockPosition();
		for (int down = 0; down < EndWalk.FAR_DOWN && at.getY() - down > 0; down++) {
			if (walk.floor(at.below(down))) {
				return false;
			}
		}
		// The server lets a player sink slowly, and that leaves time for a block to appear within reach.
		player.setDeltaMovement(0, Math.max(speed, -0.1), 0);
		arm.place(at.below(2));
		return true;
	}

	// ---- Danger ----

	private boolean canHeal() {
		return arm.hasFood() || player.getFoodData().getFoodLevel() >= Pilot.HEALS_FROM;
	}

	private boolean threatened(double distance) {
		return endermen.stream().anyMatch(e -> e.isCreepy() && e.distanceTo(player) < distance
				&& (!cutOff.contains(e.getId()) || e.distanceTo(player) < ENDERMAN_CLOSE));
	}

	/** On the hunt it fights them in the open. A cabin for each would cost ten blocks and the pickaxe to dig them up again. */
	private boolean brave() {
		return stage == Stage.HUNT && health >= HUNT_SAFE && arm.armed() && endermen.stream().filter(e -> e.isCreepy() && e.distanceTo(player) < ANGRY_NEAR).count() < 4;
	}

	/** Returns true while there is something more urgent than the job. */
	private boolean danger() {
		boolean floating = floating();
		boolean angry = threatened(ANGRY_NEAR);
		if (!over && !canHeal() && health < HURT) {
			turnBack("I have nothing left to eat");
		}
		if (cabin == null && arm.blocks() >= CABIN_BLOCKS && ((angry && !brave()) || (health < HURT && canHeal()) || (floating && hits >= 2 && now - lastHit < 100))) {
			cabin = walk.anchor();
			cabinSince = now;
			lastClose = now;
			unpack.clear();
			walk.cancel();
			Pilot.debug("end hides at " + cabin.toShortString() + ": " + (angry ? "enderman" : health < HURT ? "hurt" : "floating"));
		}
		if (cabin != null) {
			hide(floating);
			return true;
		}
		if (floating) {
			walk.stand();
			BlockPos roof = roof(walk.anchor());
			EndHands.Put put = closed(roof) ? EndHands.Put.BLOCKED : arm.place(roof);
			if (put != EndHands.Put.SENT && put != EndHands.Put.SWITCHING && !fight()) {
				arm.eat(false);
			}
			return true;
		}
		if (!unpack.isEmpty()) {
			if (now < unpackUntil && !fight()) {
				walk.stand();
				unpack.removeIf(cell -> terrain.state(cell).isAir());
				unpack.stream().filter(cell -> !arm.dug(cell)).findFirst().ifPresent(arm::dig);
				return true;
			}
			if (now >= unpackUntil) {
				unpack.clear();
			}
		}
		if (fight()) {
			walk.stand();
			return true;
		}
		if (bullets.isEmpty() && arm.eat(health < HURT)) {
			walk.stand();
			return true;
		}
		return false;
	}

	/** The first cell above the head that can be closed. */
	private BlockPos roof(BlockPos feet) {
		// Where the head is when the server gets to it: it puts no block into a player.
		double rise = floating() ? Math.max(0.02, player.getDeltaMovement().y) * (arm.answer() + 2) : 0.02;
		int top = Math.max(feet.getY() + 2, Mth.ceil(player.getBoundingBox().maxY + Math.min(rise, 0.9)));
		for (int y = feet.getY() + 2; y < top; y++) {
			if (closed(feet.atY(y))) {
				return feet.atY(y);
			}
		}
		return feet.atY(top);
	}

	private boolean closed(BlockPos cell) {
		return !terrain.state(cell).canBeReplaced();
	}

	private List<BlockPos> walls() {
		BlockPos roof = roof(cabin);
		List<BlockPos> cells = new ArrayList<>();
		cells.add(roof);
		for (int y = roof.getY() - 1; y >= cabin.getY(); y--) {
			for (Direction side : Direction.Plane.HORIZONTAL) {
				cells.add(cabin.atY(y).relative(side));
			}
		}
		cells.add(cabin.below());
		return cells;
	}

	/** An end rod or a slab in the wall keeps nobody from hitting through it. */
	private boolean whole() {
		return walls().stream().allMatch(cell -> cell.equals(cabin.below()) ? closed(cell) : full(cell));
	}

	private boolean full(BlockPos cell) {
		return terrain.state(cell).isCollisionShapeFullBlock(level, cell);
	}

	/** Digs away what is in the wall but doesn't close it. The next round puts a block there. */
	private boolean clearGap() {
		for (BlockPos cell : walls()) {
			if (!cell.equals(cabin.below()) && closed(cell) && !full(cell) && (EndWay.kind(level, cell, terrain.state(cell)) & EndWay.DIG) != 0) {
				arm.dig(cell);
				return true;
			}
		}
		return false;
	}

	/** Closes itself in, fights through the walls and heals. */
	private void hide(boolean floating) {
		walk.stand();
		boolean working = false;
		boolean open = false;
		for (BlockPos cell : walls()) {
			if (closed(cell)) {
				continue;
			}
			open = true;
			EndHands.Put put = arm.place(cell);
			if (put == EndHands.Put.SENT || put == EndHands.Put.SWITCHING) {
				if (!cell.equals(cabin.below()) && !unpack.contains(cell)) {
					unpack.add(cell);
				}
				working = true;
				break;
			}
		}
		boolean angry = threatened(ANGRY_NEAR);
		if (threatened(ENDERMAN_CLOSE)) {
			lastClose = now;
		}
		if (!working && !fight() && !clearGap()) {
			arm.eat(health < HURT);
		}
		boolean healed = health >= HEALED || !canHeal();
		boolean late = now - cabinSince > CABIN_LIMIT;
		if (late || (angry && healed && now - lastClose > CUT_OFF)) {
			// They stay angry for ever, and would keep it in here just as long.
			endermen.stream().filter(e -> e.isCreepy() && e.distanceTo(player) < ANGRY_NEAR).forEach(e -> cutOff.add(e.getId()));
			angry = threatened(ANGRY_NEAR);
		}
		if ((!floating && !angry && healed && !player.isUsingItem() && now - cabinSince > 20) || late || (open && arm.blocks() == 0)) {
			Pilot.debug("end comes out with " + health + " health after " + (now - cabinSince) + " ticks");
			cabin = null;
			hits = 0;
			unpackUntil = now + 200;
			if (!canHeal() && health < HURT && !over) {
				turnBack("I have nothing left to eat");
			}
		}
	}

	/** Hits a bullet that has come close, which is the end of it. */
	private boolean swat() {
		for (ShulkerBullet bullet : bullets) {
			if (arm.distance(bullet) < BULLET_REACH && now - struck.getOrDefault(bullet.getId(), -100) > arm.answer()) {
				struck.put(bullet.getId(), now);
				arm.hit(bullet);
				return true;
			}
		}
		return false;
	}

	/** Hits what is in reach. Returns true when that takes standing still. */
	private boolean fight() {
		if (swat()) {
			return false;
		}
		boolean armed = arm.armed();
		LivingEntity foe = null;
		double nearest = EndHands.HIT_REACH;
		for (Enderman enderman : endermen) {
			if (enderman.isCreepy() && arm.distance(enderman) < nearest) {
				foe = enderman;
				nearest = arm.distance(enderman);
			}
		}
		if (foe == null && armed) {
			for (Shulker shulker : shulkers) {
				if (arm.distance(shulker) < nearest && fought.getOrDefault(shulker.getId(), 0) < FIGHT_LIMIT
						&& (arm.hasAxe() || !beside(shulker, Player.class))) {
					foe = shulker;
					nearest = arm.distance(shulker);
				}
			}
		}
		if (foe == null) {
			return false;
		}
		boolean gentle = armed && foe instanceof Shulker && (beside(foe, Player.class) || beside(foe, Enderman.class));
		if (gentle && !arm.hasAxe() && held.merge(foe.getId(), 1, Integer::sum) < HOLD) {
			return true;
		}
		fought.merge(foe.getId(), 1, Integer::sum);
		// Without a weapon it still gets an enderman down from behind a wall, only slowly.
		boolean ready = !armed || (gentle && arm.hasAxe() ? arm.takeAxe() : arm.takeWeapon());
		if (ready && arm.charge() > 0.93f) {
			arm.hit(foe);
			if (foe instanceof Shulker shulker) {
				wounded.put(shulker.getId(), shulker);
			}
		}
		return true;
	}

	/** Whether a hit with a sword would also hurt somebody beside the target who has done nothing. */
	private boolean beside(LivingEntity foe, Class<? extends LivingEntity> kind) {
		return !level.getEntitiesOfClass(kind, foe.getBoundingBox().inflate(1, 0.25, 1), e -> e != player && e != foe && e.isAlive()
				&& e.distanceToSqr(player) < 9 && !(e instanceof Enderman enderman && enderman.isCreepy())).isEmpty();
	}

	/** At a new place of the way home. */
	private void stepped() {
		List<BlockPos> trail = memory.trail;
		BlockPos feet = trail.getLast();
		if (land.there(feet)) {
			memory.ground.add(feet);
		}
		if (trail.size() > 1 && climb(feet, trail.get(trail.size() - 2)) > 0) {
			// It dropped down here, and has to know at once what the way back up takes.
			needsAt = -1;
		}
	}

	/** Blocks it takes to get up from one place to the next, where it only fell down before. */
	private static int climb(BlockPos from, BlockPos to) {
		int rise = to.getY() - from.getY();
		return rise > 1 && rise > flat(from, to) ? rise : 0;
	}

	private static int climbs(List<BlockPos> way) {
		int blocks = 0;
		for (int i = 1; i < way.size(); i++) {
			blocks += climb(way.get(i - 1), way.get(i));
		}
		return blocks;
	}

	private void count() {
		if (needsAt >= 0 && now - needsAt <= 400) {
			return;
		}
		needsAt = now;
		homeNeeds = homeward && !memory.flown ? climbs(wayHome()) : 0;
		if (memory.flown) {
			landNeeds = 0;
			return;
		}
		List<BlockPos> back = route(player.blockPosition(), memory.ground::contains, Integer.MAX_VALUE);
		landNeeds = back == null ? homeNeeds : climbs(back);
	}

	/** On the way back: blocks for the ledges it only fell down on the way here. Without them there is no way back up. */
	private int homeNeeds() {
		count();
		return homeNeeds;
	}

	/** Blocks it keeps for getting back to land. A good pickaxe gets more, but only there. */
	private int reserve() {
		count();
		return light() ? RESERVE / 2 : bag.pickaxeUses() >= PLENTY ? landNeeds + RESERVE / 2 : homeNeeds + RESERVE;
	}

	int spare() {
		return Math.max(0, arm.blocks() - reserve());
	}

	/** Up again takes blocks, except where it can dig its way up. */
	private EndWay.Falls falls() {
		return new EndWay.Falls(EndWay.UP_AGAIN, bag.pickaxeUses() >= PLENTY ? land::there : feet -> false);
	}

	/** Whether what it has and can still dig is hardly enough for getting out of a tight place. */
	private boolean stranding() {
		int uses = bag.pickaxeUses();
		if (light()) {
			// It flies on. All it needs is something to hide behind and to land on.
			return uses + arm.blocks() < CABIN_BLOCKS + LAST_BIT;
		}
		return uses < PLENTY && uses + arm.blocks() < homeNeeds() + 2 * RESERVE;
	}

	private boolean canDig() {
		return bag.pickaxeUses() > 0;
	}

	/** Reasons not to go on to another shulker or city. */
	private boolean spent() {
		if (!arm.armed()) {
			turnBack("My weapon is used up");
		} else if (!canHeal()) {
			turnBack("I have nothing left to eat");
		} else if (stranding()) {
			turnBack(USED_UP);
		}
		return over;
	}

	// ---- Planning ----

	/** That was the last city. It stays out there: the player finds a gateway home, or tells it to go back. */
	private void turnBack(String reason) {
		if (!over && stage == Stage.CITY && found && chore == null && pick() == null) {
			tally();
		}
		if (!over) {
			pilot.say(reason + ", so this is as far as I go.");
			why = " " + reason + ".";
		}
		over = true;
		chore = null;
		if (stage == Stage.STORE) {
			// First it takes the chest along.
			return;
		}
		walk.cancel();
		wing.cancel();
		stage = Stage.MAP;
	}

	// ---- Through the air ----

	/** How many blocks the elytra it has last for. */
	private double wings() {
		return EndFly.range(player);
	}

	/** Whether the elytra lasts for the way there. */
	private boolean canFly(BlockPos to) {
		return memory.fly && wing.lasts(flat(to, player.blockPosition()));
	}

	/** What flying takes inside a city, or null when it has to stay on its feet. */
	private EndWay.Wings hopper() {
		if (!memory.fly || floating() || memory.home == null) {
			return null;
		}
		return wing.lasts(homeward ? flat(memory.home, player.blockPosition()) : NEXT_FLIGHT) ? new EndWay.Wings(EndFly.HOP_UP, EndFly.HOP_DOWN, false) : null;
	}

	private boolean light() {
		if (lightAt != now) {
			lightAt = now;
			light = hopper() != null;
		}
		return light;
	}

	/** Walks on, and takes off where the way goes through the air. */
	private Hands.Result onward() {
		Hands.Result result = walk.tick();
		List<BlockPos> route = result == Hands.Result.BUSY ? walk.flight() : null;
		if (route != null) {
			hopping = true;
			hops++;
			if (!memory.flown) {
				// Between here and where it began there may be no way on foot any more.
				memory.flown = true;
				needsAt = -1;
				memory.save();
			}
			wing.hop(route, this::foes);
		}
		return result;
	}

	private void hop() {
		if (!walk.active() && !wing.aloft()) {
			hopping = false;
			wing.cancel();
			return;
		}
		Hands.Result result = wing.tick(endermen);
		if (wing.adrift() && !floating()) {
			List<BlockPos> route = walk.onwards();
			if (route != null) {
				wing.onwards(route);
			}
		}
		if (result != Hands.Result.BUSY) {
			hopping = false;
			walk.landed(result == Hands.Result.DONE);
		}
	}

	/** Where shulkers are that are still alive, or should be. */
	private List<Vec3> foes() {
		List<Vec3> foes = new ArrayList<>(shulkers.stream().filter(LivingEntity::isAlive).map(Entity::position).toList());
		if (bound != null && !EndSearch.guess(bound)) {
			bound.shulkers().forEach(spot -> foes.add(Vec3.atCenterOf(spot)));
		}
		return foes;
	}

	/** to: a city, or null for the way home. Returns false when it first has to dig blocks to be on the safe side. */
	private boolean takeOff(EndMap.City to) {
		setOut();
		if (arm.blocks() < RESERVE && canDig() && !gathered) {
			startGather(BLOCKS_FLYING);
			return false;
		}
		gathered = false;
		bound = to;
		stage = Stage.FLY;
		boolean guess = to != null && EndSearch.guess(to);
		BlockPos centre = to == null ? memory.home : to.base();
		wing.go(centre, !guess, to != null, this::foes);
		int far = (int) flat(centre, player.blockPosition());
		if (to == null) {
			pilot.say("Flying back to " + centre.toShortString() + ", " + far + " blocks.");
		} else if (guess && !flightTold) {
			flightTold = true;
			pilot.say("Looking for cities from the air.");
		} else if (!guess) {
			pilot.say("Next city at " + centre.toShortString() + ": " + far + " blocks away, I'm flying there.");
		}
		return true;
	}

	private void fly() {
		if (aloft() && !memory.flown) {
			memory.flown = true;
			memory.save();
		}
		if (search != null && bound != null && aloft() && !wing.lost() && now % 20 == 0) {
			seek();
		}
		Hands.Result result = wing.tick(endermen);
		if (result != Hands.Result.BUSY) {
			landed(result == Hands.Result.DONE);
		}
	}

	/** Without a seed, from the air: on to the next place when there is no city at this one, and down when there is one. */
	private void seek() {
		List<EndMap.City> goals = search.goals(player.blockPosition());
		if (!EndSearch.guess(bound)) {
			// More of it has loaded since.
			EndMap.City city = search.look(bound.base());
			bound = city;
			return;
		}
		if (!goals.isEmpty() && !EndSearch.guess(goals.getFirst())) {
			bound = goals.getFirst();
			pilot.say("Found a city at " + bound.base().toShortString() + ".");
			wing.aim(bound.base(), true, true);
			return;
		}
		if (search.open(bound) && wing.hovering() < SEARCH_HOVER) {
			return;
		}
		search.finished(bound);
		looked++;
		goals = search.goals(player.blockPosition());
		if (goals.isEmpty() || looked > GIVE_UP_AFTER || !canFly(goals.getFirst().base())) {
			if (!goals.isEmpty() && looked <= GIVE_UP_AFTER && wing.mendable() > WHOLE && !huntless) {
				// Down, and after a hunt it goes on looking.
				bound = null;
				wing.aim(player.blockPosition(), true, false);
				return;
			}
			String reason = goals.isEmpty() || looked > GIVE_UP_AFTER ? "I have looked at " + looked + " places and found no other city" : worn();
			pilot.say(reason + ", so this is as far as I go.");
			why = " " + reason + ".";
			over = true;
			bound = null;
			wing.aim(player.blockPosition(), true, false);
			return;
		}
		bound = goals.getFirst();
		Pilot.debug("end looks for a city at " + bound.key() + " from the air");
		wing.aim(bound.base(), false, false);
	}

	private void landed(boolean there) {
		BlockPos feet = walk.anchor();
		// Here there may be some.
		huntless = false;
		boolean same = !memory.trail.isEmpty() && memory.trail.getLast().closerThan(feet, SAME_PLACE);
		Pilot.debug("end landed at " + feet.toShortString() + (there ? "" : ", not where it wanted to") + (same ? ", where it came from" : ""));
		if (!same) {
			// Between here and what it knows there is no way on foot.
			memory.trail.clear();
			memory.ground.clear();
		}
		if (bound == null) {
			walksHome |= !there;
			memory.flown &= !homeward || flat(feet, memory.home) > SAME_PLACE;
		} else if (!there && wings() <= 0) {
			bound = null;
		} else if (!there && bound.distance(feet) > AFOOT) {
			leaveOut(bound);
		}
		needsAt = -1;
		memory.save();
		stage = Stage.MAP;
	}

	private void leaveOut(EndMap.City city) {
		left.add(city.key());
		if (search != null) {
			search.finished(city);
		}
		bound = null;
		if (!EndSearch.guess(city)) {
			pilot.say("I can't get to the city at " + city.base().toShortString() + ". I'll leave it out.");
		}
	}

	/** Cities it does not go to any more. */
	private Set<String> done() {
		Set<String> done = new HashSet<>(memory.done);
		done.addAll(left);
		return done;
	}

	private String worn() {
		return "The elytra is nearly used up, " + EndFly.uses(player) + " uses left, and that is not enough for the next city" + (huntless ? ". I found no endermen to mend it with" : "");
	}

	/** Flies on to the next city if it can. Returns true once it has taken care of that. */
	private boolean soar() {
		if (!memory.fly || bound != null || EndFly.elytras(player).isEmpty()) {
			return false;
		}
		if (wings() <= 0) {
			return hunts(NEXT_FLIGHT);
		}
		EndMap.City city;
		if (search != null) {
			if (!search.settled()) {
				return true;
			}
			List<EndMap.City> goals = search.goals(player.blockPosition());
			city = goals.isEmpty() ? null : goals.getFirst();
		} else {
			if (nearest == null) {
				BlockPos from = player.blockPosition();
				Set<String> done = done();
				double reach = wing.reach();
				nearest = EndMap.ask(memory.seed, m -> m.onward(from, done, reach));
			}
			if (!nearest.isDone()) {
				return true;
			}
			city = nearest.join();
			nearest = null;
		}
		if (city == null) {
			return false;
		}
		if (city.distance(player.blockPosition()) < FLY_FROM) {
			bound = EndSearch.guess(city) ? null : city;
			return false;
		}
		double far = city.distance(player.blockPosition());
		if (far + NEXT_FLIGHT > wing.reach() && hunts(far)) {
			return true;
		}
		if (!canFly(city.base())) {
			if (memory.flown) {
				// Bridges to the next one would take hundreds of blocks and a pickaxe or two.
				turnBack(worn());
				return true;
			}
			return false;
		}
		takeOff(city);
		return true;
	}

	// ---- Mending ----

	/** Sets out to hunt endermen until the elytra lasts for a flight that far and for a city. Returns false when that is no use. */
	private boolean hunts(double far) {
		if (huntless || wing.mendable() <= WHOLE || !arm.armed() || !canHeal()) {
			return false;
		}
		huntFor = far + EndFly.EXTRA + NEXT_FLIGHT + HUNT_MORE;
		huntDown = false;
		huntIdle = 0;
		huntBest = EndFly.uses(player);
		huntBestAt = now;
		orbsSince = now;
		prey = null;
		badPrey.clear();
		stage = Stage.HUNT;
		pilot.say("The elytra has " + huntBest + " uses left. I'm hunting endermen until it is mended.");
		return true;
	}

	private void huntOver(String how) {
		Pilot.debug("end hunt over: " + how + ", " + hunted + " endermen so far, elytra " + EndFly.uses(player) + " uses");
		walk.cancel();
		wing.letGo();
		prey = null;
		nearest = null;
		stage = Stage.MAP;
	}

	private void hunt() {
		int uses = EndFly.uses(player);
		if (uses > huntBest) {
			huntBest = uses;
			huntBestAt = now;
		}
		if (EndFly.range(player) >= huntFor || wing.mendable() <= WHOLE) {
			pilot.say("The elytra is good for " + uses + " uses again. On we go.");
			huntOver("mended");
			return;
		}
		if (huntIdle > HUNT_IDLE || now - huntBestAt > HUNT_POOR || !arm.armed() || !canHeal()) {
			huntless = true;
			huntOver("no use");
			return;
		}
		if (walk.active()) {
			Hands.Result result = walk.tick();
			if (result == Hands.Result.FAILED && prey != null) {
				badPrey.add(prey.getId());
				prey = null;
			}
			if (prey != null && (!prey.isAlive() || arm.distance(prey) < EndHands.HIT_REACH || prey.isCreepy() || stares(prey))) {
				walk.cancel();
			}
			return;
		}
		walk.stand();
		if (!wing.hold()) {
			huntIdle++;
			return;
		}
		if (!huntDown) {
			// Not up in a tower and not on a bridge: they push, and come only to where there is room.
			huntDown = true;
			if (!ground.there(walk.anchor())) {
				walk.go(ground, arm.blocks(), EndWay.WORTH, EndWay.Falls.FREE, null);
				return;
			}
		}
		if (prey != null && !prey.isAlive()) {
			if (prey.isDeadOrDying()) {
				hunted++;
				Pilot.debug("end hunt: enderman " + hunted + " after " + (now - preySince) + " ticks, elytra " + uses + " uses");
			}
			prey = null;
			return;
		}
		if (level.getEntitiesOfClass(ExperienceOrb.class, player.getBoundingBox().inflate(8), Entity::isAlive).isEmpty()) {
			orbsSince = now;
		} else if (now - orbsSince < ORBS) {
			// They come by themselves, unless one is stuck behind a block.
			return;
		} else if (now - orbsSince == ORBS) {
			Pilot.debug("end hunt: an orb does not come, going on without it");
		}
		if (prey == null || badPrey.contains(prey.getId())) {
			prey = health < HUNT_FROM ? null : endermen.stream().filter(e -> !badPrey.contains(e.getId()) && e.distanceTo(player) < HUNT_SIGHT)
					.min(Comparator.comparingDouble(e -> e.distanceTo(player) - (e.isCreepy() ? 3 * HUNT_SIGHT : stares(e) ? HUNT_SIGHT : 0))).orElse(null);
			preySince = now;
			if (prey == null) {
				if (++huntIdle % 400 == 0) {
					Pilot.debug("end hunt: nothing to go for, " + endermen.size() + " endermen in sight, " + badPrey.size() + " out of reach");
					badPrey.clear();
				}
				return;
			}
		}
		if (prey.isCreepy()) {
			huntIdle = 0;
		}
		if (now - preySince > (prey.isCreepy() ? COMING : stares(prey) ? STARE : WALKING)) {
			badPrey.add(prey.getId());
			prey = null;
		} else if (arm.distance(prey) < EndHands.HIT_REACH) {
			if (arm.takeWeapon() && arm.charge() > 0.93f) {
				arm.hit(prey);
			}
		} else if (prey.isCreepy()) {
			// On its way. Looked at, it would stand still.
			arm.gaze(endermen);
		} else if (stares(prey)) {
			arm.stare(prey);
		} else {
			preySince = walks == prey ? preySince : now;
			walks = prey;
			walk.go(EndWay.reach(prey.getBoundingBox(), 3), 0, EndWay.WORTH, EndWay.Falls.FREE, null);
		}
	}

	/** Whether a look is enough to make it come. */
	private boolean stares(Enderman enderman) {
		return !arm.masked() && player.hasLineOfSight(enderman);
	}

	/** Thick ground out of range of the shulkers that are left. */
	private final EndWay.Goal ground = new EndWay.Goal() {
		@Override
		public boolean there(BlockPos feet) {
			return land.there(feet) && shulkers.stream().allMatch(s -> !s.isAlive() || s.distanceToSqr(Vec3.atBottomCenterOf(feet)) > EndFly.SHOT * EndFly.SHOT);
		}

		@Override
		public double left(int x, int y, int z) {
			return 0;
		}
	};

	/** The way home on foot after it has flown, because the elytra is gone. */
	private void trek() {
		if (asked == null) {
			BlockPos from = player.blockPosition();
			Set<Long> paved = Set.copyOf(memory.paved);
			EndMap.City end = new EndMap.City(memory.home, List.of(), List.of(), List.of(), null, null);
			asked = search != null ? EndMap.work(() -> EndMap.reach(from, List.of(end), paved, search::at, c -> 0))
					: EndMap.ask(memory.seed, m -> EndMap.reach(from, List.of(end), paved, (x, z) -> m.land(x, z) ? 1 : -1, c -> 0));
			return;
		}
		if (!asked.isDone()) {
			return;
		}
		EndMap.Leg way = asked.join();
		asked = null;
		int need = way == null ? CLIMB : way.blocks() * 11 / 10 + RESERVE;
		if (!gathered && arm.blocks() < need && canDig()) {
			startGather(need);
			return;
		}
		gathered = false;
		line = new ArrayList<>(way == null ? List.of() : way.way());
		line.add(memory.home);
		passed = 0;
		fails = 0;
		stage = Stage.HOME;
	}

	private void map() {
		walk.stand();
		if (!recovered) {
			recovered = true;
			BlockPos last = memory.box;
			if (last != null && nearby(last)) {
				if (pack.recover()) {
					startPack();
					return;
				}
				pilot.say("Last time I had put a shulker box down at " + last.toShortString() + ", but I can't find it any more.");
			}
		}
		if (memory.chest != null && nearby(memory.chest) && !chestTried) {
			chestTried = true;
			boolean there = Terrain.id(terrain.state(memory.chest)).equals("ender_chest");
			ItemEntity lying = there ? null : lyingChest(new AABB(memory.chest).inflate(FETCH_CHEST));
			if (there ? arm.silkTouch() : lying != null) {
				startStore(null, there && packable());
				chestAt = memory.chest;
				if (!there) {
					// It was stopped after it had dug it up and before it had it.
					storing = ALONG;
					packing = false;
					walk.go(EndWay.item(lying.position()), arm.blocks(), EndWay.PLACE);
				}
				fetched = !there;
				return;
			}
		}
		if (over || memory.citiesLeft <= 0) {
			if (now >= storeAgain && (worth() > unstored || packable())) {
				BlockPos vault = enderChests() > 0 ? null : vault();
				if (enderChests() > 0 || (vault != null && effort(Vec3.atCenterOf(vault)) < 80)) {
					startStore(vault, packable());
					return;
				}
				if (pack.ready()) {
					startPack();
					return;
				}
			}
			if (!homeward) {
				settle();
				return;
			}
			if (!walksHome && canFly(memory.home) && flat(memory.home, player.blockPosition()) > FLY_FROM) {
				takeOff(null);
				return;
			}
			if (dressing()) {
				return;
			}
			if (memory.flown) {
				trek();
				return;
			}
			line = wayHome();
			passed = 0;
			fails = 0;
			stage = Stage.HOME;
			return;
		}
		if (spent()) {
			return;
		}
		if (arm.silkTouch() && enderChests() > 0 && now >= storeAgain && worth() - unstored >= STORE_AT) {
			startStore(null, packable());
			return;
		}
		if ((search != null || sure) && asked == null) {
			if (soar() || dressing()) {
				return;
			}
		}
		if (search != null) {
			if (!explore()) {
				return;
			}
		} else if (!sure) {
			// Bridges to places where there is nothing would be a pity.
			if (agrees == null) {
				List<int[]> ground = EndMap.ground(level, player.blockPosition());
				agrees = EndMap.ask(memory.seed, m -> m.agrees(ground));
			} else if (agrees.isDone()) {
				sure = true;
				if (agrees.join() == null) {
					pilot.say("There is too little land here to check the seed. I'll trust it.");
				}
				if (Boolean.FALSE.equals(agrees.join())) {
					memory.arrived();
					finish("Stopped: this land does not come from the seed " + memory.seed + ". Give me the right one with /pilot end seed <seed>.");
				}
			}
			return;
		}
		if (asked == null && search == null) {
			setOut();
			BlockPos from = player.blockPosition();
			Set<String> done = done();
			Set<Long> paved = Set.copyOf(memory.paved);
			EndMap.City city = bound;
			asked = EndMap.ask(memory.seed, m -> city == null ? m.next(from, done, paved, RADIUS)
					: EndMap.reach(from, List.of(city), paved, (x, z) -> m.land(x, z) ? 1 : -1, c -> 0));
			return;
		}
		if (!asked.isDone()) {
			return;
		}
		leg = asked.join();
		asked = null;
		if (leg == null) {
			turnBack(search != null ? "I found no other city around here" : "There is no other city within " + (memory.flown ? EndMap.FARTHEST : RADIUS) + " blocks");
			return;
		}
		if (hopsIn(leg.city())) {
			// No stairs to build, so there is nothing to dig for.
			if (arm.blocks() < RESERVE && canDig() && !gathered) {
				startGather(BLOCKS_FLYING);
				return;
			}
			gathered = false;
			line = List.of();
			passed = 0;
			fails = 0;
			stage = Stage.GO;
			planned = player.blockPosition();
			enter(leg.city());
			return;
		}
		if (memory.flown && leg.blocks() > BRIDGE) {
			if (wings() > 0) {
				leaveOut(leg.city());
			} else {
				turnBack(worn());
			}
			return;
		}
		List<BlockPos> way = known(leg.way());
		// On a long way over new land it goes down and up again many times, and up takes blocks.
		int fresh = EndMap.CELL * (int) way.stream().filter(p -> p.getY() == 0).count();
		int need = leg.blocks() * 11 / 10 + fresh / 10 + CLIMB + RESERVE;
		if (search == null && bag.pickaxeUses() < PLENTY && arm.blocks() + bag.pickaxeUses() < need + homeNeeds()) {
			turnBack("The next city takes about " + need + " blocks, and my pickaxes won't last for that");
			return;
		}
		// While searching it plans often, and shall not dig for a handful of blocks every time.
		if (!gathered && arm.blocks() < (search != null ? need / 2 : need) && canDig()) {
			startGather(need);
			return;
		}
		if (arm.blocks() < (search != null ? Math.min(leg.blocks(), PLAN_AGAIN) : leg.blocks()) + Math.max(RESERVE, reserve())) {
			turnBack("The next city takes " + leg.blocks() + " blocks and I have " + arm.blocks()
					+ (!canDig() ? ", and no pickaxe is left to dig more" : ""));
			return;
		}
		gathered = false;
		line = way;
		passed = 0;
		fails = 0;
		stage = Stage.GO;
		planned = player.blockPosition();
		if (EndSearch.guess(leg.city())) {
			Pilot.debug("end looks for a city at " + leg.city().key() + ", " + leg.length() + " blocks away, about " + leg.blocks() + " to bridge");
			return;
		}
		if (leg.city().key().equals(told)) {
			return;
		}
		told = leg.city().key();
		pilot.say("Next city at " + leg.city().base().toShortString() + ": " + leg.length() + " blocks away, about " + leg.blocks() + " of that over the void.");
	}

	/** Without a seed: asks for the way to a city in sight, or to the next place where one could be. Returns true once it has asked. */
	private boolean explore() {
		if (asked != null) {
			return true;
		}
		if (!search.settled()) {
			return false;
		}
		if (looked > GIVE_UP_AFTER) {
			turnBack("I have looked at " + looked + " places and found no city");
			return false;
		}
		BlockPos from = player.blockPosition();
		List<EndMap.City> goals = bound != null ? List.of(bound) : search.goals(from);
		Set<Long> paved = Set.copyOf(memory.paved);
		asked = EndMap.work(() -> goals.isEmpty() ? null : EndMap.reach(from, goals, paved, search::at, c -> EndSearch.guess(c) ? EndMap.inward(from, c.base(), RADIUS) : 0));
		return true;
	}

	/** Where it has been already it takes the same way again, because there the bridges stand. Places it knows have a height, the others don't. */
	private List<BlockPos> known(List<BlockPos> way) {
		Map<Long, BlockPos> places = new HashMap<>();
		memory.trail.forEach(p -> places.putIfAbsent(EndMap.cell(p), p));
		BlockPos feet = player.blockPosition();
		// Up in a tower it starts from the foot of it.
		BlockPos low = memory.trail.stream().filter(p -> flat(p, feet) < 12 && p.getY() <= feet.getY()).min(Comparator.comparingInt(BlockPos::getY)).orElse(feet);
		List<BlockPos> line = new ArrayList<>();
		for (int i = 0; i < way.size(); i++) {
			int last = i - 1;
			while (last + 1 < way.size() && places.containsKey(EndMap.cell(way.get(last + 1)))) {
				last++;
			}
			if (last - i < KNOWN) {
				line.add(way.get(i));
				continue;
			}
			long goal = EndMap.cell(way.get(last));
			List<BlockPos> route = route(i == 0 ? low : places.get(EndMap.cell(way.get(i))), p -> EndMap.cell(p) == goal, Integer.MAX_VALUE);
			// Two bridges can pass each other without meeting.
			line.addAll(route != null && route.size() * 4 < 3 * EndMap.CELL * (last - i) ? route : way.subList(i, last + 1));
			i = last;
		}
		return List.copyOf(line);
	}

	/** Whether the plan is out of date: the place holds no city, one has come into sight, or there is much new land. */
	private boolean outdated() {
		if (search == null || !player.onGround()) {
			return false;
		}
		if (flat(planned, player.blockPosition()) > PLAN_AGAIN) {
			return true;
		}
		if (!EndSearch.guess(leg.city()) || now % 20 != 0) {
			return false;
		}
		List<EndMap.City> goals = search.goals(player.blockPosition());
		if (!search.open(leg.city())) {
			looked++;
			return true;
		}
		return !goals.isEmpty() && !EndSearch.guess(goals.getFirst());
	}

	private static double flat(BlockPos a, BlockPos b) {
		return Math.hypot(a.getX() - b.getX(), a.getZ() - b.getZ());
	}

	/** Goes along a line of places in pieces short enough for the loaded chunks. Those with a height are on the way it already knows. back: nothing has to be kept for later. */
	private Hands.Result follow(boolean back) {
		if (!walk.active()) {
			BlockPos feet = player.blockPosition();
			for (int i = passed; i < Math.min(line.size(), passed + 8); i++) {
				if (flat(feet, line.get(i)) < 5 && (line.get(i).getY() == 0 || Math.abs(feet.getY() - line.get(i).getY()) < 3)) {
					passed = i + 1;
				}
			}
			if (passed >= line.size()) {
				return Hands.Result.DONE;
			}
			aim = passed;
			double length = flat(feet, line.get(aim));
			int stretch = STRETCH >> Math.min(fails, 3);
			while (aim + 1 < line.size() && terrain.loaded(line.get(aim + 1).atY(64))) {
				length += flat(line.get(aim), line.get(aim + 1));
				if (length > stretch) {
					break;
				}
				aim++;
			}
			BlockPos to = line.get(aim);
			boolean known = to.getY() > 0;
			walk.go(known ? EndWay.near(to, 1.5) : EndWay.over(to, 3, DEAR), back ? arm.blocks() : spare(), known ? 4 * EndWay.PLACE : DEAR, known ? EndWay.Falls.FREE : falls());
		}
		Hands.Result result = walk.tick();
		if (result == Hands.Result.DONE) {
			passed = aim + 1;
			fails = 0;
		} else if (result == Hands.Result.FAILED && ++fails > 4) {
			return Hands.Result.FAILED;
		}
		return Hands.Result.BUSY;
	}

	private void go() {
		EndMap.City city = leg.city();
		if (outdated()) {
			walk.cancel();
			stage = Stage.MAP;
			return;
		}
		if (EndSearch.guess(city)) {
			Hands.Result result = follow(false);
			if (result == Hands.Result.FAILED && walk.ranOut() && canDig() && gatherFails < 3) {
				startGather(leg.blocks() / 2 + CLIMB + RESERVE);
			} else if (result == Hands.Result.FAILED && walk.ranOut()) {
				turnBack("I ran out of blocks");
			} else if (result != Hands.Result.BUSY) {
				// There, or as close as it gets.
				search.finished(city);
				looked++;
				walk.cancel();
				stage = Stage.MAP;
			}
			return;
		}
		BlockPos feet = player.blockPosition();
		if (player.onGround() && (hopsIn(city) || outside(city) < 6 || city.distance(feet) < 12)) {
			enter(city);
			return;
		}
		Hands.Result result = follow(false);
		if (result == Hands.Result.DONE) {
			enter(city);
		} else if (result == Hands.Result.FAILED) {
			if (walk.ranOut() && canDig() && gatherFails < 3) {
				startGather(leg.blocks() / 2 + CLIMB + RESERVE);
			} else if (walk.ranOut()) {
				turnBack("I ran out of blocks");
			} else {
				memory.done.add(city.key());
				if (search != null) {
					search.finished(city);
				}
				bound = null;
				pilot.say("I can't get to the city at " + city.base().toShortString() + ". I'll leave it out.");
				stage = Stage.MAP;
			}
		}
	}

	/** How far it is to the nearest part of it. */
	private double outside(EndMap.City city) {
		BlockPos feet = player.blockPosition();
		int dx = Math.max(0, Math.max(city.box().minX() - feet.getX(), feet.getX() - city.box().maxX()));
		int dz = Math.max(0, Math.max(city.box().minZ() - feet.getZ(), feet.getZ() - city.box().maxZ()));
		return Math.hypot(dx, dz);
	}

	/** Whether it can fly from here right to the first shulker. */
	private boolean hopsIn(EndMap.City city) {
		return light() && !EndSearch.guess(city) && outside(city) < HOP_IN && terrain.loaded(city.base());
	}

	// ---- Blocks ----

	private void startGather(int need) {
		walk.cancel();
		gatherTo = Math.min(need, arm.blocks() + Math.max(0, bag.freeSlots() - KEEP_FREE) * 64);
		pit = null;
		inPit = false;
		gatherFails = 0;
		wentDown = false;
		badPits.clear();
		grounded = false;
		retreating = false;
		after = Stage.MAP;
		stage = Stage.GATHER;
	}

	private boolean close(EndMap.City city) {
		return city != null && city.distance(player.blockPosition()) < 150;
	}

	private boolean stone(BlockPos pos) {
		return Terrain.id(terrain.state(pos)).equals("end_stone");
	}

	/** Digs out a room under the surface of the island it is on. */
	private void gather() {
		if (arm.blocks() >= gatherTo || !canDig() || gatherFails > 4) {
			walk.cancel();
			stage = after;
			if (after == Stage.CITY) {
				again();
			} else {
				gathered = true;
			}
			return;
		}
		if (retreating) {
			if (follow(true) != Hands.Result.BUSY) {
				walk.cancel();
				retreating = false;
			}
			return;
		}
		if (walk.active()) {
			Hands.Result result = onward();
			if (result == Hands.Result.FAILED) {
				gatherFails++;
				if (!inPit && pit != null) {
					badPits.add(pit);
				}
				if (chore != null) {
					failed.put(chore.key(), 9);
				}
			}
			if (result == Hands.Result.DONE && !inPit && pit != null) {
				inPit = true;
			}
			return;
		}
		chore = null;
		walk.stand();
		if (!inPit) {
			pit = pit();
			// Up in a tower there is no ground around. By now the plan is about the next city, so it goes down in the last one.
			EndMap.City tower = close(visited) ? visited : leg != null && !EndSearch.guess(leg.city()) && close(leg.city()) ? leg.city() : null;
			if (pit == null && tower != null && !wentDown) {
				wentDown = true;
				Pilot.debug("end goes down to dig blocks at " + tower.base().toShortString());
				walk.go(EndWay.near(tower.base(), 8), arm.blocks(), EndWay.PLACE, EndWay.Falls.FREE, hopper());
				return;
			}
			if ((pit == null || !badPits.isEmpty()) && !grounded) {
				// The nearest land can lie across the void. Then it goes back to the last it stood on.
				grounded = true;
				badPits.clear();
				pit = null;
				List<BlockPos> back = route(player.blockPosition(), memory.ground::contains, arm.blocks());
				Pilot.debug("end goes back to land with " + arm.blocks() + " blocks: " + (back == null ? "knows none" : back.getLast().toShortString()));
				if (back != null) {
					retreating = true;
					line = back;
					passed = 0;
					fails = 0;
				} else {
					walk.go(land, arm.blocks(), EndWay.PLACE);
				}
				return;
			}
			if (pit == null) {
				gatherFails = 9;
				return;
			}
			// There it can dig its way up again.
			walk.go(EndWay.near(pit, 0.5), spare(), DEAR, new EndWay.Falls(light() ? 0 : EndWay.UP_AGAIN, p -> true), hopper());
			return;
		}
		BlockPos feet = walk.anchor();
		List<ItemEntity> lying = level.getEntitiesOfClass(ItemEntity.class, player.getBoundingBox().inflate(7, 3, 7),
				e -> e.isAlive() && EndHands.block(e.getItem()) && !failed.containsKey(e.getId()));
		BlockPos cell = lying.size() > 9 ? null : ore(feet, 5, true);
		if (cell != null) {
			arm.dig(cell);
			return;
		}
		if (!lying.isEmpty()) {
			ItemEntity item = lying.stream().min((a, b) -> Double.compare(a.distanceToSqr(player), b.distanceToSqr(player))).orElseThrow();
			chore = new Chore(Kind.ITEM, item, null);
			if (EndWay.item(item.position()).there(feet)) {
				if (++waited > 60) {
					waited = 0;
					failed.put(item.getId(), 9);
				}
				return;
			}
			waited = 0;
			walk.go(EndWay.item(item.position()), arm.blocks(), EndWay.PLACE);
			return;
		}
		cell = ore(feet, 12, false);
		if (cell == null) {
			inPit = false;
			gatherFails++;
			return;
		}
		walk.go(EndWay.reach(new AABB(cell), 3), arm.blocks(), EndWay.PLACE);
	}

	/** The nearest end stone in the two layers of the room. */
	private BlockPos ore(BlockPos feet, int radius, boolean inReach) {
		BlockPos best = null;
		double nearest = Double.MAX_VALUE;
		for (int y = pit.getY(); y < pit.getY() + 2; y++) {
			for (int x = feet.getX() - radius; x <= feet.getX() + radius; x++) {
				for (int z = feet.getZ() - radius; z <= feet.getZ() + radius; z++) {
					BlockPos pos = new BlockPos(x, y, z);
					if (pos.equals(feet.below()) && !walk.floor(pos.below())) {
						continue;
					}
					double distance = pos.distSqr(feet);
					if (distance < nearest && stone(pos) && (!inReach || (arm.reaches(pos) && !arm.dug(pos)))) {
						best = pos;
						nearest = distance;
					}
				}
			}
		}
		return best;
	}

	/** A place three blocks down in solid ground. */
	private BlockPos pit() {
		BlockPos feet = walk.anchor();
		BlockPos best = null;
		double nearest = Double.MAX_VALUE;
		for (int dx = -PIT_RADIUS; dx <= PIT_RADIUS; dx++) {
			for (int dz = -PIT_RADIUS; dz <= PIT_RADIUS; dz++) {
				double distance = Math.hypot(dx, dz);
				int x = feet.getX() + dx;
				int z = feet.getZ() + dz;
				if (distance >= nearest || badPits.stream().anyMatch(p -> flat(p, new BlockPos(x, 0, z)) < 8)) {
					continue;
				}
				for (int y = feet.getY() + 5; y > feet.getY() - 12; y--) {
					BlockPos top = new BlockPos(feet.getX() + dx, y, feet.getZ() + dz);
					if (!stone(top)) {
						continue;
					}
					if (solid(top)) {
						best = top.below(2);
						nearest = distance;
					}
					break;
				}
			}
		}
		return best;
	}

	/** Any place with enough stone below it to dig there. */
	private final EndWay.Goal land = new EndWay.Goal() {
		@Override
		public boolean there(BlockPos feet) {
			return stone(feet.below()) && solid(feet.below());
		}

		@Override
		public double left(int x, int y, int z) {
			return 0;
		}
	};

	private boolean solid(BlockPos top) {
		return thick(top) && thick(top.east(3)) && thick(top.west(3)) && thick(top.north(3)) && thick(top.south(3));
	}

	private boolean thick(BlockPos top) {
		for (int down = 1; down < 5; down++) {
			if (!stone(top.below(down))) {
				return false;
			}
		}
		return true;
	}

	// ---- In a city ----

	private void setOut() {
		if (began < 0) {
			began = now;
			beganAt = player.blockPosition();
		}
	}

	private void enter(EndMap.City city) {
		walk.cancel();
		bound = null;
		if (began >= 0) {
			Pilot.debug("end travelled " + (int) flat(beganAt, player.blockPosition()) + " blocks in " + (now - began) + " ticks");
			began = -1;
		}
		if (city.key().equals(entered)) {
			again();
			stage = Stage.CITY;
			return;
		}
		entered = city.key();
		visited = city;
		digs = 0;
		unseen.clear();
		city.shulkers().forEach(spot -> unseen.put(spot, 0));
		chests.clear();
		vaults.clear();
		vaults.addAll(city.vaults());
		elytra = null;
		if (memory.loot) {
			chests.addAll(city.chests());
			elytra = city.elytra();
		}
		listed.clear();
		listed.addAll(city.shulkers());
		listed.addAll(city.chests());
		looked = 0;
		chore = null;
		quiet = 0;
		found = search != null;
		repacks = 0;
		balance("way");
		failed.clear();
		killsBefore = kills;
		shellsBefore = shells();
		dugUpBefore = dugUp;
		stage = Stage.CITY;
		Pilot.debug("end city " + city.key() + ": " + city.shulkers().size() + " shulkers expected, " + chests.size() + " chests, " + vaults.size() + " ender chests, ship " + (city.elytra() != null));
	}

	/** Back from digging blocks: it goes on where it was, and tries again what it could not reach. */
	private void again() {
		chore = null;
		quiet = 0;
		failed.clear();
	}

	private boolean room(ItemStack stack) {
		return bag.freeSlots() > (EndPack.mark(stack) || Packer.box(stack) || enderChest(stack) ? 0 : EndHands.block(stack) || pack.boxes() > 0 ? KEEP_FREE : LOOT_FREE) || bag.stacks(stack);
	}

	/** Worth carrying home, besides shells. */
	private static boolean loot(ItemStack stack) {
		String id = Bag.id(stack);
		return id.equals("elytra") || id.startsWith("diamond") || id.startsWith("emerald") || id.equals("gold_ingot") || id.equals("iron_ingot")
				|| id.equals("enchanted_book") || id.endsWith("_smithing_template") || id.startsWith("netherite");
	}

	private boolean wanted(ItemStack stack) {
		// A box or an ender chest that lies around is one it has lost itself.
		return (shell(stack) || Packer.box(stack) || enderChest(stack) || (memory.loot && loot(stack)) || (EndHands.block(stack) && arm.blocks() < CLIMB)) && room(stack);
	}

	/** Roughly how long it takes to get somewhere. Up costs blocks, unless it flies. */
	private double effort(Vec3 to) {
		double walk = onFoot(to);
		return light() ? Math.min(walk, LIFT + THROUGH_AIR * to.distanceTo(player.position())) : walk;
	}

	private double onFoot(Vec3 to) {
		double up = to.y - player.getY();
		return Math.hypot(to.x - player.getX(), to.z - player.getZ()) + (up > 0 ? 2.5 * up : -0.4 * up);
	}

	private boolean skip(Object key) {
		return failed.getOrDefault(key, 0) >= 2;
	}

	private Chore pick() {
		Chore best = null;
		double least = Double.MAX_VALUE;
		AABB around = AABB.of(leg.city().box()).inflate(40, 80, 40);
		for (ItemEntity item : level.getEntitiesOfClass(ItemEntity.class, player.getBoundingBox().inflate(90), Entity::isAlive)) {
			if (item.getY() < 5 || item.getDeltaMovement().y < -0.3 || skip(item.getId()) || !wanted(item.getItem())) {
				continue;
			}
			boolean block = EndHands.block(item.getItem());
			double cost = effort(item.position());
			if (block && cost > 8) {
				continue;
			}
			// Things vanish after five minutes.
			cost = item.tickCount > SPOILS_SOON ? cost - 1000 : cost - 5;
			if (cost < least) {
				least = cost;
				best = new Chore(Kind.ITEM, item, null);
			}
		}
		for (Shulker shulker : shulkers) {
			double cost = effort(shulker.position());
			if (cost < least && around.contains(shulker.position()) && !skip(shulker.getId()) && fought.getOrDefault(shulker.getId(), 0) < FIGHT_LIMIT) {
				least = cost;
				best = new Chore(Kind.SHULKER, shulker, null);
			}
		}
		if (elytra != null && bag.freeSlots() > 0 && !skip(elytra) && effort(Vec3.atCenterOf(elytra)) + 30 < least) {
			least = effort(Vec3.atCenterOf(elytra)) + 30;
			best = new Chore(Kind.ELYTRA, null, elytra);
		}
		for (BlockPos chest : chests) {
			if (!skip(chest) && effort(Vec3.atCenterOf(chest)) + 30 < least) {
				least = effort(Vec3.atCenterOf(chest)) + 30;
				best = new Chore(Kind.CHEST, null, chest);
			}
		}
		if (collects() && (bag.freeSlots() > 0 || enderChests() % 64 > 0)) {
			for (BlockPos spot : vaults) {
				Chore dig = new Chore(Kind.VAULT, null, spot);
				if (!skip(dig.key()) && effort(dig.place()) + 30 < least) {
					least = effort(dig.place()) + 30;
					best = dig;
				}
			}
		}
		for (BlockPos spot : unseen.keySet()) {
			if (!skip(spot) && effort(Vec3.atCenterOf(spot)) + 60 < least) {
				least = effort(Vec3.atCenterOf(spot)) + 60;
				best = new Chore(Kind.LOOK, null, spot);
			}
		}
		return best;
	}

	/** Land explored in an older version of the game can lack a city that the seed promises now. */
	private boolean missing(BlockPos base) {
		for (BlockPos pos : BlockPos.betweenClosed(base.offset(-5, -1, -5), base.offset(5, 10, 5))) {
			if (Terrain.id(terrain.state(pos)).startsWith("purpur")) {
				return false;
			}
		}
		return true;
	}

	/** Without a seed the city only shows piece by piece. */
	private void discover() {
		EndMap.City city = search.look(leg.city().base());
		leg = new EndMap.Leg(city, leg.way(), leg.blocks(), leg.length());
		for (BlockPos spot : city.shulkers()) {
			if (listed.add(spot)) {
				unseen.put(spot, 0);
			}
		}
		if (memory.loot) {
			city.chests().stream().filter(listed::add).forEach(chests::add);
			if (elytra == null && city.elytra() != null && listed.add(city.elytra())) {
				elytra = city.elytra();
			}
		}
	}

	/** Some cities have an ender chest of their own. What is in it is the same as in every other. The seed tells about them, but one can be gone. */
	private void findVaults() {
		// The one it is digging at still has to be counted.
		vaults.removeIf(v -> (chore == null || !v.equals(chore.spot())) && terrain.loaded(v) && !Terrain.id(terrain.state(v)).equals("ender_chest"));
		var box = leg.city().box();
		for (int x = (box.minX() - 8) >> 4; x <= (box.maxX() + 8) >> 4; x++) {
			for (int z = (box.minZ() - 8) >> 4; z <= (box.maxZ() + 8) >> 4; z++) {
				level.getChunk(x, z).getBlockEntities().forEach((pos, entity) -> {
					if (entity instanceof EnderChestBlockEntity) {
						vaults.add(pos.immutable());
					}
				});
			}
		}
	}

	/** Whether it digs up the ender chests of the cities. Without Silk Touch only obsidian would come out. */
	private boolean collects() {
		return memory.loot && arm.silkTouch();
	}

	/** What drops is picked up like everything else that lies around. */
	private void takeVault() {
		BlockPos spot = chore.spot();
		if (!Terrain.id(terrain.state(spot)).equals("ender_chest")) {
			vaults.remove(spot);
			// Otherwise it was gone already when it got there.
			dugUp += waited > 1 ? 1 : 0;
			Pilot.debug("end dug up the ender chest at " + spot.toShortString() + ", " + enderChests() + " in the bag");
		} else if (!arm.reaches(spot)) {
			// Pushed away. It sets out anew.
			chore = null;
		} else if (waited > DIG_VAULT) {
			failed(1);
		} else if (waited > FILL_GAPS || !filling(spot)) {
			arm.dig(spot, true);
		}
	}

	/** Where something that drops here would fall far down. It can roll off over a corner too. */
	private List<BlockPos> edges(BlockPos spot) {
		List<BlockPos> edges = gaps(spot);
		for (Direction side : Direction.Plane.HORIZONTAL) {
			BlockPos corner = spot.relative(side).relative(side.getClockWise());
			if (!closed(corner) && !closed(corner.below())) {
				edges.add(corner.below());
			}
		}
		edges.removeIf(e -> Stream.iterate(e.below(), BlockPos::below).limit(DEEP).anyMatch(this::closed));
		return edges;
	}

	/** Puts a block in all those places. Returns false when there is none left that it can fill. */
	private boolean filling(BlockPos spot) {
		boolean waiting = false;
		for (BlockPos edge : edges(spot)) {
			EndHands.Put put = arm.place(edge);
			if (put == EndHands.Put.SENT || put == EndHands.Put.SWITCHING) {
				return true;
			}
			waiting |= put == EndHands.Put.WAITING;
		}
		return waiting;
	}

	/** The nearest one that it can get to. */
	private BlockPos vault() {
		return vaults.stream().filter(v -> !skip(v)).min(Comparator.comparingDouble(v -> effort(Vec3.atCenterOf(v)))).orElse(null);
	}

	private void city() {
		if (search != null && now % 20 == 0) {
			discover();
		}
		if (now % 40 == 0) {
			findVaults();
			if (!silkTold && memory.loot && !arm.silkTouch() && vaults.stream().anyMatch(v -> !v.equals(chestAt))) {
				silkTold = true;
				pilot.say("There is an ender chest in this city. I can only take it along with a Silk Touch pickaxe, so I leave it standing.");
			}
		}
		if (!found && terrain.loaded(leg.city().base())) {
			if (missing(leg.city().base())) {
				memory.done.add(leg.city().key());
				memory.save();
				if (++missed > 1) {
					turnBack("The second city in a row is not where the seed says");
					return;
				}
				pilot.say("There is no city at " + leg.city().base().toShortString() + " although the seed says so. On to the next.");
				stage = Stage.MAP;
				return;
			}
			found = true;
			missed = 0;
		}
		if ((!arm.armed() || stranding()) && busy()) {
			turnBack(arm.armed() ? USED_UP : "My weapon is used up");
			return;
		}
		// Close enough for long enough that the server has told about everything that lives there.
		unseen.replaceAll((spot, ticks) -> spot.distToCenterSqr(player.position()) < SEES * SEES ? ticks + 1 : 0);
		unseen.values().removeIf(ticks -> ticks > SEES);
		if (chore != null && over(chore)) {
			chore = null;
			walk.cancel();
		}
		if (chore == null) {
			if (storeNow(false)) {
				return;
			}
			chore = pick();
			if (chore == null) {
				walk.stand();
				if (++quiet > QUIET && !storeNow(true)) {
					leave();
				}
				return;
			}
			Pilot.debug("end chore " + chore.kind() + " at " + BlockPos.containing(chore.place()).toShortString() + " from " + player.blockPosition().toShortString());
			quiet = 0;
			arrived = false;
			closeBy = false;
			waited = 0;
			rolled = 0;
			walk.cancel();
		}
		if (!arrived || (chore.thing() != null && chore.thing().position().distanceTo(aimedAt) > 1)) {
			approach();
			return;
		}
		waited++;
		if (chore.kind() == Kind.ITEM && waited == ROLLS && rolled < 2 && !EndWay.item(chore.place()).there(walk.anchor())) {
			// It was still rolling when it set out for it.
			rolled++;
			arrived = false;
			return;
		}
		if (chore.kind() == Kind.CHEST) {
			openChest();
			return;
		}
		walk.stand();
		switch (chore.kind()) {
			case ELYTRA -> takeElytra();
			case VAULT -> takeVault();
			default -> {
				if (waited > 40) {
					failed(1);
				}
			}
		}
	}

	/** Whether there is more left to do here than to pick something up nearby. Otherwise it can just as well finish the city. */
	private boolean busy() {
		Chore next = chore != null ? chore : pick();
		return next != null && (next.kind() != Kind.ITEM || effort(next.place()) > STEPS_AWAY);
	}

	private boolean over(Chore c) {
		return switch (c.kind()) {
			case ITEM, SHULKER -> !c.thing().isAlive() || skip(c.key());
			case LOOK -> !unseen.containsKey(c.spot());
			case ELYTRA -> elytra == null;
			case CHEST -> !chests.contains(c.spot());
			case VAULT -> !vaults.contains(c.spot()) || !collects();
		};
	}

	private void failed(int weight) {
		failed.merge(chore.key(), weight, Integer::sum);
		Pilot.debug("end chore " + chore.kind() + " failed at " + BlockPos.containing(chore.place()).toShortString());
		chore = null;
		walk.cancel();
	}

	private void approach() {
		if (!walk.active() || (chore.thing() != null && chore.thing().position().distanceTo(aimedAt) > 1)) {
			arrived = false;
			aimedAt = chore.place();
			EndWay.Goal goal = switch (chore.kind()) {
				case ITEM -> EndWay.item(aimedAt);
				case SHULKER -> EndWay.reach(chore.thing().getBoundingBox(), 4.3);
				case LOOK -> EndWay.reach(new AABB(chore.spot()), 20);
				case ELYTRA -> EndWay.reach(new AABB(chore.spot()), 3);
				case CHEST -> EndWay.reach(new AABB(chore.spot()), 3.8);
				case VAULT -> EndWay.reach(new AABB(chore.spot()), edges(chore.spot()).isEmpty() ? 3 : 2);
			};
			walk.go(goal, closeBy ? Math.max(0, arm.blocks() - reserve() + LAST_BIT) : spare(), EndWay.WORTH, EndWay.Falls.FREE, hopper());
			if (!closeBy && canDig() && digs < DIGS) {
				walk.allOrNothing();
			}
		}
		Hands.Result result = onward();
		if (result == Hands.Result.DONE) {
			arrived = true;
			waited = 0;
		} else if (result == Hands.Result.FAILED) {
			boolean ranOut = walk.ranOut() || arm.blocks() < Math.max(RESERVE, reserve());
			if (ranOut && !closeBy && aimedAt.distanceTo(player.position()) < CLOSE_BY) {
				closeBy = true;
				return;
			}
			int gap = gap(aimedAt);
			failed(1);
			if (ranOut && canDig() && !stranding() && !gathered && digs < DIGS) {
				digs++;
				int need = light() ? BLOCKS_FLYING : CLIMB + gap;
				startGather(Math.max(need + Math.max(RESERVE, reserve()), arm.blocks() + CLIMB / 2));
				after = Stage.CITY;
			}
		}
	}

	/** How far it is from the nearest place it has stood on: about what a bridge there takes. */
	private int gap(Vec3 to) {
		double least = memory.trail.stream().mapToDouble(p -> Math.hypot(to.x - p.getX(), to.z - p.getZ()) + Math.max(0, to.y - p.getY())).min().orElse(0);
		return (int) Math.min(least, FARTHEST_GAP);
	}

	private void takeElytra() {
		AABB around = new AABB(elytra).inflate(1.5);
		List<ItemFrame> frames = level.getEntitiesOfClass(ItemFrame.class, around, f -> !f.getItem().isEmpty());
		if (frames.isEmpty()) {
			// Taken now, or gone long before.
			if (waited > QUIET) {
				elytra = null;
			}
			return;
		}
		if (waited % 20 == 5) {
			arm.hit(frames.getFirst());
		}
		if (waited > 200) {
			elytra = null;
		}
	}

	private void openChest() {
		BlockPos chest = chore.spot();
		if (!Terrain.id(terrain.state(chest)).equals("chest") || waited > 200) {
			chests.remove(chest);
			return;
		}
		if (walk.standUpright() && waited % 30 == 10) {
			settle = 0;
			clicks = 0;
			pilot.boxes.expect(chest);
			arm.use(chest, Direction.UP);
		}
	}

	/** With a chest open: takes what is worth it, one stack at a time. */
	private void empty() {
		if (++settle < 8 || !pilot.boxes.ready()) {
			return;
		}
		Slot slot = Boxes.find(pilot.boxes.boxSlots(), s -> (shell(s) || loot(s)) && room(s));
		if (slot == null || ++clicks > 30) {
			pilot.boxes.close();
			if (chore != null && chore.kind() == Kind.CHEST) {
				chests.remove(chore.spot());
			}
			return;
		}
		pilot.boxes.click(slot, 0, ContainerInput.QUICK_MOVE);
	}

	/** Nothing is left to do in this city. */
	private void tally() {
		EndMap.City city = leg.city();
		long left = shulkers.stream().filter(s -> AABB.of(city.box()).inflate(16).contains(s.position())).count();
		int dug = dugUp - dugUpBefore;
		int standing = collects() ? vaults.size() : 0;
		memory.done.add(city.key());
		if (search != null) {
			search.finished(city);
		}
		memory.citiesLeft--;
		memory.save();
		cleared++;
		gathered = false;
		balance("city");
		pilot.say("City at " + city.base().toShortString() + " done: " + (kills - killsBefore) + " shulkers killed, " + (shells() - shellsBefore) + " shells"
				+ (dug > 0 ? ", " + count(dug, "ender chest") + " dug up" : "")
				+ (standing > 0 ? ", " + count(standing, "ender chest") + " left that I couldn't get" : "")
				+ (left > 0 ? ", " + left + " shulkers left that I couldn't get to" : "")
				+ (elytra != null ? ", the elytra is still in its frame at " + elytra.toShortString() : "") + ".");
	}

	private static String count(int many, String what) {
		return many + " " + what + (many == 1 ? "" : "s");
	}

	private void leave() {
		tally();
		stage = Stage.MAP;
		carried++;
		// Without Silk Touch every chest works only once, so they are spread over the trip.
		if (worth() > unstored && now >= storeAgain && enderChests() > 0 && (arm.silkTouch() || carried * enderChests() > Math.min(memory.citiesLeft, AHEAD))) {
			startStore(null, packable());
		} else if (bag.freeSlots() == 0 && bag.count(EndTask::shell) % 64 == 0) {
			turnBack("My bag is full");
		}
	}

	// ---- Ender chest ----

	private static boolean enderChest(ItemStack stack) {
		return Bag.id(stack).equals("ender_chest");
	}

	private int enderChests() {
		return bag.count(EndTask::enderChest);
	}

	static boolean elytra(ItemStack stack) {
		return Bag.id(stack).equals("elytra");
	}

	/** The kind of thing it gathers on a trip. */
	static boolean prize(ItemStack stack) {
		return shell(stack) || loot(stack);
	}

	private static boolean tool(ItemStack stack) {
		return Bag.weapon(stack) || Bag.id(stack).endsWith("_pickaxe");
	}

	/** Whether it goes into the ender chest. */
	private boolean storable(ItemStack stack) {
		return Packer.box(stack) ? pack.packed(stack) : packs(stack);
	}

	/** Whether it is something gathered here, which goes into a shulker box, and not what the player brought or it still needs. */
	boolean packs(ItemStack stack) {
		if (stack.isEmpty() || !prize(stack)) {
			return false;
		}
		if (!stack.isDamageableItem()) {
			return true;
		}
		if (elytra(stack)) {
			return spareElytra(stack);
		}
		String kind = EndPack.kind(stack);
		if (bag.count(s -> EndPack.kind(s).equals(kind)) <= memory.own.getOrDefault(kind, 0)) {
			return false;
		}
		if (EndHands.silky(stack) && bag.count(EndHands::silky) == 1) {
			// The only one it can dig up ender chests with.
			return false;
		}
		// The last one that still works stays in any case.
		return !tool(stack) || (Bag.weapon(stack) ? arm.weapons() > 1 : lasting(stack));
	}

	/** An elytra it neither came with nor needs to fly with. The ones it finds are as good as new. */
	private boolean spareElytra(ItemStack stack) {
		int all = EndFly.elytras(player).size();
		if (all <= Math.max(brought(), memory.fly ? 1 : 0)) {
			return false;
		}
		String kind = EndPack.kind(stack);
		if (memory.own.containsKey(kind) && !kind.equals("elytra")) {
			return false;
		}
		int least = Integer.MAX_VALUE;
		int uses = EndFly.uses(player);
		for (int i = 0; i < BAG_SLOTS; i++) {
			ItemStack other = player.getInventory().getItem(i);
			if (elytra(other) && !(memory.own.containsKey(EndPack.kind(other)) && !EndPack.kind(other).equals("elytra"))) {
				least = Math.min(least, other.getDamageValue());
			}
		}
		return stack.getDamageValue() == least && (!memory.fly || uses - EndFly.uses(stack) > WINGS_LEFT);
	}

	/** Out of the elytra and back into the armour, before anything can hit it. */
	private boolean dressing() {
		if (!wing.undressed() || dressed > 2) {
			return false;
		}
		dressed++;
		stage = Stage.FLY;
		wing.dress();
		return true;
	}

	/** Something of this went from the bag into a box or a chest. */
	void away(ItemStack stack, int count) {
		stored += shell(stack) ? count : 0;
		elytras += elytra(stack) ? count : 0;
	}

	/** Whether there is loot that is in no shulker box yet, and a box for it. */
	private boolean packable() {
		boolean chest = (enderChests() > 0 && arm.silkTouch()) || vault() != null;
		return pack.ready() || (chest && repacks < REPACKS && !memory.loose.isEmpty() && (pack.boxes() > 0 || !memory.boxed.isEmpty()));
	}

	/** Whether the other pickaxes are enough for what is left to do. Otherwise it goes on with the one it found. */
	private boolean lasting(ItemStack without) {
		int uses = -uses(without);
		for (int i = 0; i < BAG_SLOTS; i++) {
			uses += uses(player.getInventory().getItem(i));
		}
		return uses >= BLOCKS_PER_CITY * (Math.min(memory.citiesLeft, AHEAD) + 1);
	}

	private static int uses(ItemStack stack) {
		return Bag.usablePickaxe(stack) ? stack.getMaxDamage() - stack.getDamageValue() : 0;
	}

	/** How bad it would be to lose what is in the bag. */
	private double worth() {
		double worth = 0;
		for (int i = 0; i < BAG_SLOTS; i++) {
			ItemStack stack = player.getInventory().getItem(i);
			if (storable(stack)) {
				String id = Bag.id(stack);
				worth += stack.getCount() * (shell(stack) ? 3 : elytra(stack) || id.endsWith("shulker_box") ? STORE_AT
						: id.endsWith("_ingot") || id.equals("emerald") ? 0.1 : 2);
			}
		}
		return worth;
	}

	/** Whether nobody can disturb it while a chest is open. */
	boolean calm() {
		return player.onGround() && bullets.isEmpty() && !threatened(ANGRY_NEAR)
				&& shulkers.stream().noneMatch(s -> s.distanceTo(player) < SHULKER_SIGHT && fought.getOrDefault(s.getId(), 0) < FIGHT_LIMIT);
	}

	/** Puts things away in the middle of a city, or with last before it goes on to the next. Returns false when there is no need or no way. */
	private boolean storeNow(boolean last) {
		double gain = worth() - unstored;
		// Loot takes a slot for every kind of thing, so a box is worth a stop when there is little room.
		boolean boxes = last ? packable() : bag.freeSlots() <= LOOT_FREE && pack.ready();
		if (now < storeAgain || (gain <= 0 && !(last && boxes)) || (!last && ((gain < STORE_AT && !boxes) || !calm()))) {
			return false;
		}
		if (!last && !firm()) {
			return false;
		}
		if (arm.silkTouch() && enderChests() > 0) {
			startStore(null, boxes);
			return true;
		}
		BlockPos vault = vault();
		if (vault != null && (last || gain >= STORE_AT + onFoot(Vec3.atCenterOf(vault)) / 5)) {
			startStore(vault, boxes);
			return true;
		}
		if (boxes && pack.ready()) {
			startPack();
			return true;
		}
		return false;
	}

	/** vault: a chest that is standing already, or null to put down its own. boxes: into shulker boxes first, also what is loose in there. */
	private void startStore(BlockPos vault, boolean boxes) {
		Pilot.debug("end stores things " + (vault == null ? "in its own chest" : "in the chest at " + vault.toShortString()) + (boxes ? ", in boxes" : ""));
		walk.cancel();
		chore = null;
		back = stage;
		stage = Stage.STORE;
		chestAt = vault;
		ours = vault == null;
		packing = boxes;
		// A chest that stays behind opens only once, and then what is in the bag goes into it.
		taking = boxes && !(ours && !arm.silkTouch()) && (!memory.loose.isEmpty() || !memory.boxed.isEmpty());
		repacks += taking ? 1 : 0;
		chestless = false;
		chestFails = 0;
		storing = packing && !taking ? PACK : ours ? PUT : OPEN;
		storeTicks = 0;
		waited = 0;
	}

	/** Without an ender chest: into shulker boxes, and those stay in the bag. */
	private void startPack() {
		startStore(null, true);
		ours = false;
		taking = false;
		chestless = true;
		storing = PACK;
	}

	/** Whether there is room beside it for a chest that does not fall down somewhere when it is dug up again. */
	private boolean firm() {
		BlockPos feet = walk.anchor();
		return Direction.Plane.HORIZONTAL.stream().map(feet::relative)
				.anyMatch(p -> terrain.state(p).isAir() && terrain.state(p.above()).isAir() && walk.floor(p.below()) && gaps(p).size() <= 1);
	}

	/** Where something that drops at this place could fall further down. */
	private List<BlockPos> gaps(BlockPos spot) {
		List<BlockPos> gaps = new ArrayList<>();
		if (!closed(spot.below())) {
			gaps.add(spot.below());
		}
		for (Direction side : Direction.Plane.HORIZONTAL) {
			BlockPos cell = spot.relative(side);
			if (!closed(cell) && !closed(cell.below())) {
				gaps.add(cell.below());
			}
		}
		return gaps;
	}

	private boolean standing() {
		return chestAt != null && Terrain.id(terrain.state(chestAt)).equals("ender_chest");
	}

	private void store() {
		if (storing == PACK) {
			if (packing && !pack.busy()) {
				pack.start();
			}
			packing = false;
			Hands.Result result = pack.tick();
			if (result == Hands.Result.BUSY) {
				return;
			}
			boxedSome |= result == Hands.Result.DONE;
			waited = 0;
			storeTicks = 0;
			if (chestless) {
				finishStore();
			} else {
				storing = standing() ? OPEN : PUT;
			}
			return;
		}
		if (walk.active()) {
			Hands.Result result = onward();
			if (result != Hands.Result.BUSY) {
				waited = 0;
			}
			if (result == Hands.Result.FAILED) {
				if (storing == ALONG && (enderChests() == 0 || looseChest(player.getBoundingBox().inflate(FETCH_CHEST)) != null) && ++chestFails < CHEST_TRIES) {
					waited = 15;
					return;
				}
				finishStore();
			}
			return;
		}
		if (storing != OPEN) {
			// Not while it opens the chest: it would sneak again every time, and then nothing opens.
			walk.stand();
		}
		if (++storeTicks > 600) {
			if (ours && storing != ALONG && arm.silkTouch() && standing()) {
				// It does not open, but it can still come along.
				storing = ALONG;
				waited = 0;
				storeTicks = 300;
				return;
			}
			// Without it the things just stay in the bag.
			finishStore();
			return;
		}
		if (storing == PUT) {
			BlockPos feet = walk.anchor();
			if (standing()) {
				storing = OPEN;
				waited = 0;
				return;
			}
			if (chestAt == null || !arm.reaches(chestAt)) {
				chestAt = Arrays.stream(Direction.values()).filter(d -> d.getAxis().isHorizontal()).map(feet::relative)
						.filter(p -> terrain.state(p).isAir() && terrain.state(p.above()).isAir() && (walk.floor(p.below()) || !closed(p.below())))
						.min(Comparator.comparingInt(p -> gaps(p).size())).orElse(null);
				if (chestAt == null) {
					finishStore();
				}
				return;
			}
			if (arm.silkTouch() && storeTicks < 120 && arm.blocks() > 0) {
				// Dug up again at an edge, the chest would often fall down there.
				List<BlockPos> gaps = gaps(chestAt);
				for (BlockPos gap : gaps) {
					EndHands.Put put = arm.place(gap);
					if (put == EndHands.Put.SENT || put == EndHands.Put.SWITCHING) {
						return;
					}
				}
				if (!gaps.isEmpty()) {
					return;
				}
			}
			if (arm.put(chestAt, EndTask::enderChest) == EndHands.Put.SENT && arm.silkTouch()) {
				memory.chest = chestAt;
				memory.save();
			}
		} else if (storing == OPEN) {
			if (!arm.reaches(chestAt)) {
				walk.go(EndWay.reach(new AABB(chestAt), 3.5), arm.blocks(), EndWay.WORTH, EndWay.Falls.FREE, hopper());
			} else if (!standing()) {
				finishStore();
			} else if (walk.standUpright() && ++waited % 30 == 5) {
				settle = 0;
				clicks = 0;
				pilot.boxes.expect(chestAt);
				arm.use(chestAt, Direction.UP);
			}
		} else {
			takeChestAlong();
		}
	}

	private void takeChestAlong() {
		if (!ours || !arm.silkTouch()) {
			finishStore();
			return;
		}
		if (standing()) {
			waited = 0;
			if (arm.reaches(chestAt)) {
				arm.dig(chestAt, true);
			} else {
				walk.go(EndWay.reach(new AABB(chestAt), 3), arm.blocks(), EndWay.PLACE);
			}
			return;
		}
		if (++waited < 15) {
			return;
		}
		AABB around = player.getBoundingBox().inflate(FETCH_CHEST);
		ItemEntity lying = lyingChest(around);
		if (lying == null && looseChest(around) != null) {
			// It has gone over the edge. Where it ends up shows once it is down.
			waited = 15;
		} else if (lying != null && !EndWay.item(lying.position()).there(walk.anchor())) {
			walk.go(EndWay.item(lying.position()), arm.blocks(), EndWay.WORTH, EndWay.Falls.FREE, hopper());
		} else if (waited > (lying == null ? 30 : 80)) {
			finishStore();
		}
	}

	private ItemEntity lyingChest(AABB around) {
		ItemEntity chest = looseChest(around);
		return chest != null && chest.getDeltaMovement().y > -0.3 ? chest : null;
	}

	/** One that lies around or is still falling. */
	private ItemEntity looseChest(AABB around) {
		return level.getEntitiesOfClass(ItemEntity.class, around.expandTowards(0, -EndWalk.FAR_DOWN, 0),
				e -> e.isAlive() && enderChest(e.getItem())).stream().findFirst().orElse(null);
	}

	private static boolean enderOpen() {
		Screen screen = Minecraft.getInstance().gui.screen();
		return screen != null && screen.getTitle().getContents() instanceof TranslatableContents title && title.getKey().equals("container.enderchest");
	}

	/** With the ender chest open: takes out what it has put in there loose, and the box it began to fill. Everything else in there is the player's. */
	private void unload() {
		if (++settle < 8 || !pilot.boxes.ready()) {
			return;
		}
		List<Slot> slots = pilot.boxes.boxSlots();
		memory.loose.entrySet().removeIf(e -> e.getKey() >= slots.size() || !Bag.id(slots.get(e.getKey()).getItem()).equals(e.getValue()));
		boolean room = bag.freeSlots() > 0 && ++clicks <= 80;
		Slot slot = room && !memory.boxed.isEmpty() ? Boxes.find(slots, s -> Packer.box(s) && EndPack.kind(s).equals(memory.boxed)) : null;
		if (room) {
			memory.boxed = "";
		}
		if (slot == null && room && bag.freeSlots() > KEEP_FREE && !memory.loose.isEmpty()) {
			slot = slots.get(memory.loose.keySet().iterator().next());
		}
		if (slot == null && !once.answered()) {
			return;
		}
		if (slot == null) {
			pilot.boxes.close();
			taking = false;
			memory.save();
			storing = PACK;
			waited = 0;
			return;
		}
		ItemStack stack = slot.getItem().copy();
		memory.loose.remove(slots.indexOf(slot));
		pilot.boxes.click(slot, 0, ContainerInput.QUICK_MOVE);
		once.clicked(slot);
		away(stack, slot.getItem().getCount() - stack.getCount());
	}

	/** Remembers what of its own is in the chest now, to get it out again later. */
	private void noteLoose() {
		List<Slot> slots = pilot.boxes.boxSlots();
		memory.loose.keySet().removeIf(i -> i >= slots.size() || !slots.get(i).hasItem());
		for (int i : blank) {
			ItemStack stack = slots.get(i).getItem();
			if (pack.packed(stack) && EndPack.hasRoom(stack)) {
				memory.boxed = EndPack.kind(stack);
			} else if (prize(stack)) {
				memory.loose.put(i, Bag.id(stack));
			}
		}
		blank = Set.of();
		memory.save();
	}

	private void stash() {
		if (++settle < 8 || !pilot.boxes.ready()) {
			return;
		}
		if (clicks == 0) {
			List<Slot> slots = pilot.boxes.boxSlots();
			blank = new HashSet<>();
			for (int i = 0; i < slots.size(); i++) {
				if (!slots.get(i).hasItem()) {
					blank.add(i);
				}
			}
		}
		Slot slot = once.find(pilot.boxes.bagSlots(), s -> pack.packed(s) && fits(s));
		if (slot == null) {
			slot = once.find(pilot.boxes.bagSlots(), s -> packs(s) && shell(s) && fits(s));
		}
		if (slot == null) {
			slot = once.find(pilot.boxes.bagSlots(), s -> packs(s) && elytra(s) && fits(s));
		}
		if (slot == null) {
			slot = once.find(pilot.boxes.bagSlots(), s -> storable(s) && fits(s));
		}
		if (slot == null && !once.answered()) {
			return;
		}
		if (slot == null || ++clicks > 40) {
			if (slot == null && !fullTold && Boxes.find(pilot.boxes.bagSlots(), this::storable) != null) {
				fullTold = true;
				pilot.say("Your ender chest is full. What doesn't fit stays in the bag.");
			}
			noteLoose();
			pilot.boxes.close();
			storing = ALONG;
			waited = 0;
			return;
		}
		ItemStack stack = slot.getItem().copy();
		Slot place = pack.boxes() > 0 || !memory.boxed.isEmpty() ? apart(stack) : null;
		if (place != null) {
			pilot.boxes.click(slot, 0, ContainerInput.PICKUP);
			pilot.boxes.click(place, 0, ContainerInput.PICKUP);
		} else {
			pilot.boxes.click(slot, 0, ContainerInput.QUICK_MOVE);
		}
		once.clicked(slot);
		// What didn't fit is still in the bag.
		away(stack, stack.getCount() - slot.getItem().getCount());
		carried = 0;
		carriedAway = true;
	}

	/** Where to put something in the ender chest so that it doesn't end up in a stack of the player's. Null when it can't. */
	private Slot apart(ItemStack stack) {
		List<Slot> slots = pilot.boxes.boxSlots();
		Slot empty = null;
		boolean theirs = false;
		for (int i = 0; i < slots.size(); i++) {
			ItemStack there = slots.get(i).getItem();
			if (there.isEmpty()) {
				empty = empty == null ? slots.get(i) : empty;
			} else if (ItemStack.isSameItemSameComponents(there, stack)) {
				if (!memory.loose.containsKey(i) && !blank.contains(i)) {
					theirs |= there.getCount() < there.getMaxStackSize();
				} else if (there.getCount() + stack.getCount() <= there.getMaxStackSize()) {
					return slots.get(i);
				}
			}
		}
		return theirs ? empty : null;
	}

	private boolean fits(ItemStack stack) {
		return pilot.boxes.boxSlots().stream().anyMatch(s -> !s.hasItem()
				|| (ItemStack.isSameItemSameComponents(s.getItem(), stack) && s.getItem().getCount() < s.getItem().getMaxStackSize()));
	}

	private void finishStore() {
		Pilot.debug("end is done with the chest at step " + storing + ", " + stored + " shells in it so far, " + enderChests() + " ender chests in the bag");
		walk.cancel();
		if (memory.chest != null && !Terrain.id(terrain.state(memory.chest)).equals("ender_chest")) {
			memory.chest = null;
			memory.save();
		}
		if (storing == ALONG) {
			unstored = fetched ? 0 : worth();
			fetched = false;
		} else if (chestless) {
			// The boxes in the bag still count as something to put away, if there is an ender chest for later.
			unstored = enderChests() > 0 ? 0 : worth();
			storeAgain = now + (pack.ready() ? 300 : 0);
		} else {
			storeAgain = now + 300;
			if (!ours) {
				failed.put(chestAt, 9);
			}
		}
		stage = over ? Stage.MAP : back;
	}

	// ---- The end of the trip ----

	/** Stops where it is, but not within range of a shulker. */
	private void settle() {
		if (!quieted && memory.fly && wings() > 0 && shulkers.stream().anyMatch(s -> s.isAlive() && s.distanceTo(player) < EndFly.SHOT)) {
			quieted = true;
			setOut();
			bound = null;
			stage = Stage.FLY;
			wing.go(walk.anchor(), true, false, this::foes);
			return;
		}
		if (dressing()) {
			return;
		}
		walk.stand();
		memory.save();
		balance("stop");
		finish("Done: " + summary() + ". I'm at " + walk.anchor().toShortString() + "." + where() + why);
	}

	private String summary() {
		return cleared + (cleared == 1 ? " city, " : " cities, ") + kills + " shulkers, " + shells() + " shells"
				+ (elytras() > 0 ? ", " + elytras() + " elytra" : "")
				+ (dugUp > 0 ? ", " + count(dugUp, "ender chest") + " dug up (" + enderChests() + " in your bag now)" : "") + (resumed ? " since the last start" : "");
	}


	private List<BlockPos> wayHome() {
		List<BlockPos> way = new ArrayList<>();
		if (memory.trail.size() > 1) {
			BlockPos first = memory.trail.getFirst();
			List<BlockPos> route = route(player.blockPosition(), first::equals, Integer.MAX_VALUE);
			if (route != null) {
				way.addAll(route);
			}
		}
		way.add(memory.home);
		return way;
	}

	/** The shortest way over places it has stood on, from the nearest to the first that will do. climb: so many blocks up at once at most. Null when there is none. */
	private List<BlockPos> route(BlockPos feet, Predicate<BlockPos> wanted, int climb) {
		List<BlockPos> trail = memory.trail;
		int size = trail.size();
		if (size == 0) {
			return null;
		}
		double[] cost = new double[size];
		int[] from = new int[size];
		Arrays.fill(cost, Double.MAX_VALUE);
		Set<Integer> settled = new HashSet<>();
		PriorityQueue<double[]> open = new PriorityQueue<>((a, b) -> Double.compare(a[1], b[1]));
		int start = 0;
		for (int i = 0; i < size; i++) {
			if (trail.get(i).distSqr(feet) <= trail.get(start).distSqr(feet)) {
				start = i;
			}
		}
		cost[start] = 0;
		from[start] = -1;
		open.add(new double[] {start, 0});
		while (!open.isEmpty()) {
			int at = (int) open.poll()[0];
			if (!settled.add(at)) {
				continue;
			}
			if (wanted.test(trail.get(at))) {
				List<BlockPos> way = new ArrayList<>();
				for (int i = at; i != -1; i = from[i]) {
					way.addFirst(trail.get(i));
				}
				return way;
			}
			for (int i = 0; i < size; i++) {
				BlockPos a = trail.get(at);
				BlockPos b = trail.get(i);
				boolean next = Math.abs(i - at) == 1;
				if (!(next || (a.closerThan(b, 8) && Math.abs(a.getY() - b.getY()) < 4)) || settled.contains(i) || climb(a, b) > climb) {
					continue;
				}
				// Up again where it only fell down takes blocks.
				double way = cost[at] + Math.sqrt(a.distSqr(b)) + 2 * Math.max(0, b.getY() - a.getY()) + (next ? 0 : 1);
				if (way < cost[i]) {
					cost[i] = way;
					from[i] = at;
					open.add(new double[] {i, way});
				}
			}
		}
		return null;
	}

	/** On the way back it digs in good time, while it is on land. */
	private boolean refill() {
		if (now % 10 != 0 || !player.onGround() || !canDig() || arm.blocks() >= homeNeeds() + RESERVE) {
			return false;
		}
		BlockPos feet = walk.anchor();
		if (!land.there(feet) || (homeDug != null && homeDug.closerThan(feet, DIG_APART))) {
			return false;
		}
		needsAt = -1;
		if (arm.blocks() >= homeNeeds() + RESERVE) {
			return false;
		}
		homeDug = feet;
		startGather(homeNeeds() + 2 * RESERVE);
		return true;
	}

	private void home() {
		if (player.onGround() && memory.home.closerThan(player.blockPosition(), 2.5)) {
			walk.stand();
			String result = "Done: " + summary() + ". Back where I started." + where() + why;
			memory.arrived();
			memory.save();
			balance("home");
			finish(result);
			return;
		}
		if (refill()) {
			return;
		}
		Hands.Result result = follow(true);
		if (result == Hands.Result.DONE && line.size() > 1) {
			line = List.of(memory.home);
			passed = 0;
		} else if (result == Hands.Result.DONE) {
			// Near enough for the line, but not for the end of the trip.
			walk.go(EndWay.near(memory.home, 1), arm.blocks(), EndWay.PLACE);
		} else if (result == Hands.Result.FAILED && homeDigs < HOME_DIGS && arm.blocks() < CLIMB && canDig()) {
			// On the way out it dropped down ledges, and up again takes blocks.
			homeDigs++;
			startGather(CLIMB + RESERVE);
		} else if (result == Hands.Result.FAILED) {
			finish("Stopped: I can't find the way back to " + memory.home.toShortString() + ". I have " + shells() + " shells." + why);
		}
	}

	/** Where the loot is, for the last message. */
	private String where() {
		int boxes = bag.count(pack::packed);
		boolean loose = bag.count(this::packs) > 0;
		List<String> places = new ArrayList<>();
		if (stored > 0 && boxes == 0) {
			places.add(memory.loose.isEmpty() || !boxedSome ? "in the ender chest" : "in the ender chest, some of it loose because no box had room");
		} else if (boxes > 0) {
			places.add("in " + (boxes == 1 ? "a shulker box" : boxes + " shulker boxes") + " in your bag" + (carriedAway ? ", and in the ender chest" : ""));
		}
		if (loose) {
			places.add(places.isEmpty() ? "in your bag" : "the rest in your bag");
		}
		String wings = memory.fly && EndFly.elytras(player).size() > brought() ? " The elytra I found is in your bag, to fly with." : "";
		return (places.isEmpty() ? "" : " The loot is " + String.join(", ", places) + ".") + wings;
	}

	/** Elytra the player came with. */
	private int brought() {
		return memory.own.entrySet().stream().filter(e -> e.getKey().startsWith("elytra")).mapToInt(Map.Entry::getValue).sum();
	}

	/** How many it has found. */
	private int elytras() {
		return Math.max(0, elytras + EndFly.elytras(player).size() - brought());
	}
}
