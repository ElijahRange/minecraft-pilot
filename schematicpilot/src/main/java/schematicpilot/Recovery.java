package schematicpilot;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.DeathScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.GlobalPos;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;

/** After a death on a long job: respawns, and starts the task that fetches what was dropped and then carries on. */
final class Recovery {
	/** The button on the death screen takes a second to work as well. */
	private static final int BEFORE_RESPAWN = 30;
	private static final int ASK_AGAIN = 100;
	private static final int SETTLE = 40;
	private static final int WATCH = 1200;
	private static final int MAX_DEATHS = 3;
	private static final int FORGET = 12000;
	private static final int BLINK = 40;

	/** What to fetch from where, and what to carry on with afterwards. */
	static final class Trip {
		final Function<Pilot, Task> resume;
		/** The building site, which must stay as it is on the way. */
		final Predicate<BlockPos> site;
		final List<GlobalPos> places = new ArrayList<>();
		final Map<Item, Integer> lost = new LinkedHashMap<>();

		Trip(Function<Pilot, Task> resume, Predicate<BlockPos> site) {
			this.resume = resume;
			this.site = site;
		}

		String where() {
			return places.stream().map(p -> p.pos().toShortString()).distinct().collect(Collectors.joining(" and "));
		}
	}

	private static final List<Long> deaths = new ArrayList<>();
	private static Map<Item, Integer> carried = Map.of();
	private static int empty;
	private static Trip trip;
	private static boolean dead;
	private static int waited;
	private static int settled;
	private static int watching;
	private static long clock;

	private Recovery() {
	}

	/** Waiting to respawn, or just did. */
	static boolean active() {
		return dead;
	}

	static boolean cancel() {
		boolean was = dead;
		dead = false;
		watching = 0;
		trip = null;
		return was;
	}

	/** The player started a job by hand, so earlier deaths no longer count. */
	static void reset() {
		deaths.clear();
	}

	/** Everything on the player, worn things included. */
	static Map<Item, Integer> carrying(LocalPlayer player) {
		Map<Item, Integer> items = new LinkedHashMap<>();
		for (int slot = 0; slot < player.getInventory().getContainerSize(); slot++) {
			ItemStack stack = player.getInventory().getItem(slot);
			if (!stack.isEmpty()) {
				items.merge(stack.getItem(), stack.getCount(), Integer::sum);
			}
		}
		return items;
	}

	/** Called every tick of a job. After a death the inventory can be empty before the player is known to be dead. */
	static void remember(LocalPlayer player) {
		Map<Item, Integer> now = carrying(player);
		empty = now.isEmpty() && !carried.isEmpty() ? empty + 1 : 0;
		if (empty == 0 || empty > BLINK) {
			carried = now;
		}
	}

	/** The job stopped because of low health. If that was not enough and nobody took over, the death still counts as its own. */
	static void watch(Trip next) {
		trip = next;
		watching = next == null ? 0 : WATCH;
	}

	static void died(Minecraft mc, Level level, LocalPlayer player, Trip next) {
		if (next == null) {
			return;
		}
		trip = next;
		if (trip.places.isEmpty() || !carried.isEmpty()) {
			trip.places.add(GlobalPos.of(level.dimension(), player.blockPosition()));
		}
		carried.forEach((item, count) -> trip.lost.merge(item, count, Math::max));
		Pilot.debug("died at " + player.blockPosition() + " with " + carried);
		carried = Map.of();
		empty = 0;
		deaths.removeIf(t -> clock - t > FORGET);
		deaths.add(clock);
		dead = true;
		waited = 0;
		settled = 0;
		Pilot.keepRunning(mc, true);
	}

	static void onTick(Minecraft mc) {
		clock++;
		if (!dead && watching == 0) {
			return;
		}
		if (mc.player == null || mc.level == null) {
			cancel();
			Pilot.keepRunning(mc, false);
			return;
		}
		if (!dead) {
			watching--;
			if (someonePlays(mc)) {
				cancel();
			} else if (mc.player.isDeadOrDying()) {
				watching = 0;
				died(mc, mc.level, mc.player, trip);
			}
			return;
		}
		if (mc.player.isDeadOrDying()) {
			if (mc.level.getLevelData().isHardcore()) {
				cancel();
				Pilot.report(mc, "You died at " + mc.player.blockPosition().toShortString() + ", and there is no coming back in hardcore.");
			} else if (++waited >= BEFORE_RESPAWN && (waited - BEFORE_RESPAWN) % ASK_AGAIN == 0) {
				mc.player.respawn();
			}
			return;
		}
		if (mc.gui.screen() instanceof DeathScreen) {
			mc.gui.setScreen(null);
		}
		if (mc.gui.screen() != null || mc.gui.overlay() != null || ++settled < SETTLE) {
			return;
		}
		Trip next = trip;
		if (deaths.size() >= MAX_DEATHS) {
			cancel();
			Pilot.report(mc, "You died " + deaths.size() + " times within ten minutes, so I stopped. Your things are at " + next.where()
					+ ". Type /builder start to carry on.");
			return;
		}
		dead = false;
		BlockPos gate = Project.current(mc).portal(mc.player.blockPosition());
		if (gate != null && !next.places.isEmpty() && next.places.stream().noneMatch(p -> p.dimension().equals(mc.level.dimension())) && next.places.stream().allMatch(p -> p.dimension() == Level.NETHER || p.dimension() == Level.OVERWORLD)) {
			Pilot.start(mc, pilot -> new PortalTask(pilot, gate, next.site, over -> new RecoverTask(over, next), next));
			return;
		}
		Pilot.start(mc, pilot -> new RecoverTask(pilot, next));
	}

	private static boolean someonePlays(Minecraft mc) {
		for (KeyMapping key : new KeyMapping[] {mc.options.keyUp, mc.options.keyDown, mc.options.keyLeft, mc.options.keyRight, mc.options.keyJump,
				mc.options.keyAttack, mc.options.keyUse}) {
			if (key.isDown()) {
				return true;
			}
		}
		return false;
	}
}
