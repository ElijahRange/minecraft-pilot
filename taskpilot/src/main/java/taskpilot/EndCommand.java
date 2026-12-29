package taskpilot;

import static net.fabricmc.fabric.api.client.command.v2.ClientCommands.argument;
import static net.fabricmc.fabric.api.client.command.v2.ClientCommands.literal;

import java.util.List;
import java.util.OptionalLong;
import java.util.Set;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;

import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.levelgen.WorldOptions;

/** /pilot end and what belongs to it. */
final class EndCommand {
	static final String HELP = "/pilot end - end cities near you. /pilot end start [cities] - clear them, always further out. /pilot end home - back to where the trip began. /pilot end seed <seed> - once, then it knows where the cities are";
	private static final int LISTED = 5;

	private EndCommand() {
	}

	static LiteralArgumentBuilder<FabricClientCommandSource> tree() {
		return literal("end")
				.executes(c -> list(c.getSource().getClient()))
				.then(literal("seed").then(argument("seed", StringArgumentType.greedyString())
						.executes(c -> seed(c.getSource().getClient(), StringArgumentType.getString(c, "seed")))))
				.then(literal("start")
						.executes(c -> start(c.getSource().getClient(), null))
						.then(argument("cities", IntegerArgumentType.integer(1, 100))
								.executes(c -> start(c.getSource().getClient(), IntegerArgumentType.getInteger(c, "cities")))))
				.then(literal("home").executes(c -> start(c.getSource().getClient(), 0)))
				.then(literal("loot")
						.then(literal("on").executes(c -> loot(c.getSource().getClient(), true)))
						.then(literal("off").executes(c -> loot(c.getSource().getClient(), false))))
				.then(literal("fly")
						.executes(c -> flying(c.getSource().getClient()))
						.then(literal("on").executes(c -> fly(c.getSource().getClient(), true)))
						.then(literal("off").executes(c -> fly(c.getSource().getClient(), false))))
				.then(literal("forget").executes(c -> forget(c.getSource().getClient())));
	}

	private static int fly(Minecraft mc, boolean on) {
		if (busy(mc)) {
			return 0;
		}
		EndMemory memory = EndMemory.of(mc);
		memory.fly = on;
		memory.save();
		return flying(mc);
	}

	private static int flying(Minecraft mc) {
		Pilot.say(mc, EndMemory.of(mc).fly ? "With an elytra I fly from city to city. " + travel(mc) : "I go from city to city on foot and build bridges. /pilot end fly on changes that.");
		return 1;
	}

	/** What it has to travel with, and what would help. */
	private static String travel(Minecraft mc) {
		double range = EndFly.range(mc.player);
		return range > 0 ? "The one you have lasts for about " + (int) range + " blocks. I need no rockets."
				: "You have none, so I build bridges until I find one in a ship. I need no rockets for it.";
	}

	private static int start(Minecraft mc, Integer cities) {
		Pilot.start(mc, p -> new EndTask(p, cities));
		return 1;
	}

	private static int seed(Minecraft mc, String text) {
		OptionalLong seed = WorldOptions.parseSeed(text);
		if (seed.isEmpty() || busy(mc)) {
			return 0;
		}
		long value = seed.getAsLong();
		if (mc.level.dimension() != Level.END) {
			remember(mc, value, "I'll remember that seed for this world, and check it against the land when you start in the End.");
			return 1;
		}
		List<int[]> ground = EndMap.ground(mc.level, mc.player.blockPosition());
		Pilot.say(mc, "Comparing the land here with that seed...");
		EndMap.ask(value, m -> m.agrees(ground)).whenComplete((agrees, error) -> mc.execute(() -> {
			if (error != null) {
				failed(mc, error);
			} else if (Boolean.FALSE.equals(agrees)) {
				Pilot.say(mc, "That is not the seed of this world, the land looks different. I haven't saved it.");
			} else {
				remember(mc, value, agrees == null ? "I'll remember that seed. There is too little land here to check it." : "That's the right seed. I'll remember it for this world.");
			}
		}));
		return 1;
	}

	private static void remember(Minecraft mc, long seed, String message) {
		EndMemory memory = EndMemory.of(mc);
		if (memory.seed != null && memory.seed != seed) {
			// A Realm keeps its name when it gets another world. The way back stays, in case it was only mistyped.
			memory.done.clear();
			memory.seen.clear();
			memory.paved.clear();
			memory.trail.forEach(p -> memory.paved.add(EndMap.cell(p)));
		}
		memory.seed = seed;
		Pilot.say(mc, memory.save() ? message : "I couldn't save the seed. The game log says why.");
	}

	private static void failed(Minecraft mc, Throwable error) {
		System.out.println("[TaskPilot] the end map failed");
		error.printStackTrace(System.out);
		Pilot.say(mc, "That failed. The details are in the game log.");
	}

	private static int loot(Minecraft mc, boolean on) {
		if (busy(mc)) {
			return 0;
		}
		EndMemory memory = EndMemory.of(mc);
		memory.loot = on;
		memory.save();
		Pilot.say(mc, on ? "I'll also take the elytra and the good things from chests." : "I'll only take shulker shells.");
		return 1;
	}

	private static int forget(Minecraft mc) {
		if (busy(mc)) {
			return 0;
		}
		EndMemory memory = EndMemory.of(mc);
		int cities = memory.done.size();
		memory.done.clear();
		memory.seen.clear();
		memory.arrived();
		memory.save();
		Pilot.say(mc, "Forgot the " + cities + " finished cities and the last trip. The seed and the bridges stay.");
		return 1;
	}

	private static boolean busy(Minecraft mc) {
		if (Pilot.running()) {
			Pilot.say(mc, "Stop the current task first.");
			return true;
		}
		return false;
	}

	/** The next cities and what the round trip would take. Works it out in the background. */
	private static int list(Minecraft mc) {
		EndMemory memory = EndMemory.of(mc);
		if (memory.seed == null) {
			Pilot.say(mc, "I can only list cities with the seed of this world: /pilot end seed <number>. Without it, /pilot end start looks for them, which takes longer.");
			return 0;
		}
		if (mc.level.dimension() != Level.END) {
			Pilot.say(mc, "Do this in the End, on one of the outer islands.");
			return 0;
		}
		BlockPos from = mc.player.blockPosition();
		Set<String> done = Set.copyOf(memory.done);
		Set<Long> paved = Set.copyOf(memory.paved);
		Pilot.say(mc, "Looking at the map...");
		double reach = memory.fly ? EndFly.range(mc.player) : 0;
		EndMap.ask(memory.seed, m -> reach > 0 ? m.flights(from, done, reach, LISTED) : m.tour(from, done, paved, EndTask.RADIUS, LISTED)).whenComplete((tour, error) -> mc.execute(() -> {
			if (error != null) {
				failed(mc, error);
			} else {
				show(mc, from, tour, done.size());
			}
		}));
		return 1;
	}

	private static void show(Minecraft mc, BlockPos from, List<EndMap.Leg> tour, int done) {
		if (tour.isEmpty()) {
			Pilot.say(mc, "There is no city left within " + (EndMemory.of(mc).fly && EndFly.range(mc.player) > 0 ? EndMap.FARTHEST : EndTask.RADIUS) + " blocks.");
			return;
		}
		EndMemory memory = EndMemory.of(mc);
		boolean flies = memory.fly && EndFly.range(mc.player) > 0;
		Pilot.say(mc, "The way out, one after the other" + (done > 0 ? ", without the " + done + " finished ones" : "") + ":");
		int blocks = 0;
		int shulkers = 0;
		for (int i = 0; i < tour.size(); i++) {
			EndMap.Leg leg = tour.get(i);
			blocks += leg.blocks();
			shulkers += leg.city().shulkers().size();
			Pilot.say(mc, (i + 1) + ". " + leg.city().base().toShortString() + ", " + (int) leg.city().distance(from) + " blocks from here, "
					+ leg.city().shulkers().size() + " shulkers" + (leg.city().elytra() != null ? ", with ship" : "") + (flies ? "" : ", " + leg.blocks() + " blocks to bridge"));
		}
		Pilot.say(mc, "Together " + (flies ? "" : "about " + blocks + " blocks and ") + shulkers + " shulkers. " + (flies ? "" : "Missing blocks I dig out of the islands. ")
				+ "/pilot end start begins and goes on further out until you stop me, /pilot end start " + tour.size() + " ends there. I don't come back by myself.");
		Pilot.say(mc, flies ? "I fly from one to the next, so I only need blocks inside the cities. " + travel(mc)
				: memory.fly ? travel(mc) : "Flying is off, /pilot end fly on switches it on.");
		int boxes = 0;
		for (int i = 0; i < mc.player.getInventory().getContainerSize(); i++) {
			boxes += Packer.empty(mc.player.getInventory().getItem(i)) ? 1 : 0;
		}
		Pilot.say(mc, boxes > 0 ? "What I find goes into your " + (boxes == 1 ? "empty shulker box" : boxes + " empty shulker boxes") + ", and those into the ender chest if you carry one."
				: "Bring one or two empty shulker boxes, then all the loot goes in there. An ender chest and a Silk Touch pickaxe keep it safe.");
	}
}
