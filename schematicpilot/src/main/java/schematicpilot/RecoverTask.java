package schematicpilot;

import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import net.minecraft.core.BlockPos;
import net.minecraft.core.GlobalPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.AABB;

/** After a respawn: goes back to where the player died, picks up what was dropped and puts armour back on. */
final class RecoverTask extends Task {
	private static final double STRETCH = 28;
	private static final double NEAR = 4;
	/** Things roll down from scaffolding and drift in water. */
	private static final double SPREAD = 20;
	private static final int MAX_FAILURES = 4;
	private static final int LOOK_AROUND = 40;
	private static final int BED_NEAR = 5;
	/** No digging this close to a bed, because that is somebody's house. */
	private static final double HOUSE = 16;
	private static final int DRESS_LIMIT = 40;
	private static final List<EquipmentSlot> ARMOUR = List.of(EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET);

	private final Recovery.Trip trip;
	private final boolean home;
	private BlockPos place;
	private boolean arrived;
	private boolean collected;
	private int failures;
	private int waiting;
	private int dressing;
	private String summary;
	private boolean carryOn;
	/** Whoever flew up there left nothing to climb on. So it digs what it takes to get up there out of the ground first. */
	private DigTask earth;
	private boolean dug;
	/** What has fallen off the building, or rolled away further than one looks from up there. */
	private final Map<Integer, Integer> strayed = new HashMap<>();
	private int strays;
	private static final int MAX_STRAYS = 16;
	private static final int STRAY_TRIES = 2;
	private static final int GLANCE = 5;
	private static final int RIM = 9;
	/** Where the thing itself lies, while it is on its way to the top of the wall around it. */
	private BlockPos inside;
	private static final double ASIDE = 24;
	private static final double DEEP = 96;
	private static final int HIGH = 3;
	private static final int SPARE = 12;
	private static final int MOST = 192;

	RecoverTask(Pilot pilot, Recovery.Trip trip) {
		super(pilot);
		this.trip = trip;
		BlockPos start = terrain.feet();
		home = BlockPos.betweenClosedStream(start.offset(-BED_NEAR, -2, -BED_NEAR), start.offset(BED_NEAR, 2, BED_NEAR))
				.map(p -> Terrain.id(terrain.state(p))).anyMatch(id -> id.endsWith("_bed") || id.equals("respawn_anchor"));
		// The guard goes by the site, so the house has to be part of it.
		pilot.site = p -> trip.site.test(p) || home && p.closerThan(start, HOUSE);
		terrain.forbidden = pilot.site;
		terrain.noClimbing = trip.site;
		terrain.doorway = p -> true;
		walker.shutsDoors = true;
		// With the inventory kept there may be nothing to fetch.
		Map<Item, Integer> have = Recovery.carrying(terrain.player);
		trip.lost.replaceAll((item, count) -> count - have.getOrDefault(item, 0));
		trip.lost.values().removeIf(count -> count <= 0);
		Pilot.debug("respawned at " + start + (home ? " at home" : "") + ", going to " + trip.where() + " for " + trip.lost);
	}

	@Override
	String check() {
		String where = trip.where();
		trip.places.removeIf(p -> !p.dimension().equals(terrain.level.dimension()));
		return trip.places.isEmpty() ? "You died in another dimension, at " + where + ", and I can't get back there by myself. Your things are there. "
				+ "Go there and type /builder start to carry on." : null;
	}

	@Override
	boolean longRunning() {
		return true;
	}

	@Override
	boolean hurries() {
		return true;
	}

	@Override
	Recovery.Trip trip() {
		return trip;
	}

	@Override
	Function<Pilot, Task> followedBy() {
		return carryOn ? trip.resume : null;
	}

	@Override
	String status() {
		if (collected) {
			return "Putting armour back on";
		}
		if (earth != null) {
			return "Going back to where you died, " + earth.status();
		}
		return arrived ? "Picking up what you dropped" : "Going back to where you died, " + (place == null ? 0 : (int) away()) + " blocks to go";
	}

	private double away() {
		return Math.sqrt(terrain.feet().distSqr(place));
	}

	@Override
	void tick() {
		if (walker.closeBehind()) {
			return;
		}
		if (collected) {
			if (!dress()) {
				carryOn = true;
				finish(summary);
			}
			return;
		}
		if (place == null) {
			place = trip.places.stream().map(GlobalPos::pos).min(Comparator.comparingDouble(p -> p.distSqr(terrain.feet()))).orElse(null);
			arrived = false;
			failures = 0;
			waiting = 0;
			if (place == null && (place = stray()) != null) {
				return;
			}
			if (place == null) {
				remember();
				summary = summary();
				collected = true;
			}
			return;
		}
		if (earth != null) {
			earth.tick();
			if (earth.result() != null) {
				Pilot.debug("something to climb with: " + earth.result());
				earth = null;
				walker.cancel();
				bag.bare = s -> false;
				terrain.extraBreakable = p -> false;
				terrain.wetBreakable = p -> false;
				terrain.wade = false;
			}
			return;
		}
		if (!arrived) {
			travel();
			return;
		}
		if (inside != null) {
			place = inside;
			inside = null;
			arrived = false;
			failures = 0;
			return;
		}
		Map<Item, Integer> have = Recovery.carrying(terrain.player);
		if (collect(s -> trip.lost.getOrDefault(s.getItem(), 0) > have.getOrDefault(s.getItem(), 0), SPREAD)) {
			waiting = 0;
			return;
		}
		// The things may not have arrived from the server yet.
		if (++waiting >= (strays > 0 ? GLANCE : LOOK_AROUND)) {
			trip.places.removeIf(p -> lower(p.pos()).equals(place) || p.pos().equals(place));
			last = place;
			place = null;
		}
	}

	private BlockPos last;

	/** In mid-air nothing stays. What was dropped up there lies on what is below. */
	private BlockPos lower(BlockPos pos) {
		BlockPos low = pos;
		while (terrain.loaded(low) && terrain.state(low.below()).isAir() && low.getY() > terrain.level.getMinY()) {
			low = low.below();
		}
		return low.getY() > terrain.level.getMinY() ? low : pos;
	}

	/** Something of the player's that still lies about, or null. */
	private BlockPos stray() {
		if (last == null || ++strays > MAX_STRAYS) {
			return null;
		}
		Map<Item, Integer> have = Recovery.carrying(terrain.player);
		ItemEntity next = terrain.level.getEntitiesOfClass(ItemEntity.class, new AABB(last).inflate(ASIDE, DEEP, ASIDE), e -> e.isAlive() && strayed.getOrDefault(e.getId(), 0) < STRAY_TRIES
				&& trip.lost.getOrDefault(e.getItem().getItem(), 0) > have.getOrDefault(e.getItem().getItem(), 0)).stream()
				// Dirt can be had anywhere, an elytra can't. And from the top of a tower one gets into it, but not the other way round.
				.min(Comparator.<ItemEntity>comparingInt(e -> strayed.getOrDefault(e.getId(), 0)).thenComparing(e -> !e.getItem().isDamageableItem())
						.thenComparingInt(e -> -e.blockPosition().getY()).thenComparingDouble(e -> e.distanceTo(terrain.player))).orElse(null);
		if (next == null) {
			return null;
		}
		strayed.merge(next.getId(), 1, Integer::sum);
		lookAnew();
		// The build takes away again what it climbs on in there.
		terrain.noClimbing = p -> false;
		BlockPos at = rests(terrain, next);
		BlockPos top = strayed.get(next.getId()) > 1 ? rim(at) : null;
		inside = top == null ? null : at;
		Pilot.debug("the " + Bag.id(next.getItem()) + " lies at " + at.toShortString() + (top == null ? "" : ", going there over " + top.toShortString()));
		return top == null ? at : top;
	}

	/** What fell into a building is only to be had over its walls. The highest place around it to stand on, or null when that is no higher. */
	private BlockPos rim(BlockPos at) {
		BlockPos best = null;
		for (BlockPos pos : BlockPos.betweenClosed(at.offset(-RIM, 0, -RIM), at.offset(RIM, 0, RIM))) {
			BlockPos top = pos.atY(terrain.level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING, pos.getX(), pos.getZ()));
			if (terrain.loaded(top) && terrain.standable(top) && (best == null || top.getY() > best.getY() || top.getY() == best.getY() && top.distSqr(terrain.feet()) < best.distSqr(terrain.feet()))) {
				best = top;
			}
		}
		return best == null || best.getY() <= at.getY() + HIGH ? null : best;
	}

	/** What it has climbed on has to come down again, and only the build does that. */
	private void remember() {
		Project project = Project.current(pilot.mc);
		boolean more = false;
		for (BlockPos pos : terrain.placed) {
			if (terrain.loaded(pos) && Bag.scaffold(terrain.state(pos).getBlock().asItem().getDefaultInstance())) {
				project.scaffold.put(pos, Terrain.id(terrain.state(pos)));
				more = true;
			}
		}
		if (more) {
			project.save(pilot.mc);
		}
	}

	@Override
	void stopped() {
		remember();
	}

	private void travel() {
		if (!walker.active()) {
			place = lower(place);
		}
		if (walker.active()) {
			Hands.Result result = walker.tick();
			if (result == Hands.Result.DONE) {
				failures = 0;
			} else if (result == Hands.Result.FAILED && ++failures > MAX_FAILURES) {
				int up = place.getY() - terrain.feet().getY();
				if (!dug && up > HIGH && bag.count(Bag::scaffold) < up + SPARE) {
					dug = true;
					failures = 1;
					earth = new DigTask(pilot, "dirt", Math.min(MOST, up + SPARE));
				} else if (away() <= SPREAD) {
					arrived = true;
				} else if (strays > 0) {
					// Only one of many things. It goes on without it.
					trip.places.clear();
					place = null;
				} else {
					remember();
					finish("I could not find a way back to where you died, " + place.toShortString() + ". Your things are still there. "
							+ (home ? "I open wooden doors, but I do not dig through a house. " : "") + "Go there and type /builder start to carry on.");
				}
			}
			return;
		}
		// From here one may see the thing and still not get at it.
		double near = strays > 0 ? 1 : NEAR;
		if (away() <= near + (strays > 0 ? 0.5 : 1)) {
			arrived = true;
			return;
		}
		// Only digs and climbs when there is no other way. After a failure, a shorter stretch gives more ways round.
		walker.start(PathSearch.closer(place, Math.max(near, away() - (failures == 0 ? walker.stretch(place, STRETCH) : STRETCH / (failures / 2 + 1)))), failures > 0, failures > 0 ? Bag::scaffold : null);
	}

	private String summary() {
		Map<Item, Integer> have = Recovery.carrying(terrain.player);
		Map<Item, Integer> gone = new LinkedHashMap<>(trip.lost);
		gone.replaceAll((item, count) -> count - have.getOrDefault(item, 0));
		gone.values().removeIf(count -> count <= 0);
		if (trip.lost.isEmpty()) {
			return "Back where you died. Carrying on.";
		}
		return gone.isEmpty() ? "Got everything back. Carrying on." : "Got back what was left. Gone: " + gone.entrySet().stream().limit(8)
				.map(e -> e.getValue() + " " + Rules.name(e.getKey())).collect(Collectors.joining(", ")) + (gone.size() > 8 ? " and more" : "") + ". Carrying on.";
	}

	/** Puts on one piece after the other. Returns false when nothing is left to put on. */
	private boolean dress() {
		for (EquipmentSlot slot : ARMOUR) {
			if (terrain.player.getItemBySlot(slot).isEmpty() && bag.count(s -> fits(s, slot)) > 0) {
				if (++dressing > DRESS_LIMIT * ARMOUR.size()) {
					return false;
				}
				// Looks up so the click does not land on a block.
				// An elytra goes on the chest as well, but armour comes first.
				boolean plate = slot == EquipmentSlot.CHEST && bag.count(s -> fits(s, slot) && !Wings.elytra(s)) > 0;
				if (bag.equip(s -> fits(s, slot) && !(plate && Wings.elytra(s))) && Controls.turn(terrain.player, terrain.player.getYRot(), -60f) && dressing % 5 == 0) {
					pilot.controls.clickUse = true;
				}
				return true;
			}
		}
		return false;
	}

	private static boolean fits(ItemStack stack, EquipmentSlot slot) {
		var equippable = stack.get(DataComponents.EQUIPPABLE);
		return equippable != null && equippable.slot() == slot && !(stack.getItem() instanceof BlockItem);
	}
}
