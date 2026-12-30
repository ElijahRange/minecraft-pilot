package schematicpilot;

import static net.fabricmc.fabric.api.client.command.v2.ClientCommands.argument;
import static net.fabricmc.fabric.api.client.command.v2.ClientCommands.literal;

import java.io.IOException;
import java.util.Collection;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Function;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.suggestion.SuggestionProvider;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;

import pilotlive.Host;
import pilotlive.Live;
import pilotlive.Work;

public class SchematicPilotClient implements ClientModInitializer, Work {
	/** Further than this a position is more likely a mistake than a walk to take. */
	private static final double MAX_AWAY = 500;
	private static final double MAX_FLIGHT = 12000;
	private static final String[] HELP = {
			"/builder list - schematics in the schematics folder",
			"/builder load <name> - choose one",
			"/builder here, /builder at <x> <y> <z> - where its lowest corner goes",
			"/builder rotate <0|90|180|270> - turn it",
			"/builder preview - size, materials and time. Changes nothing",
			"/builder show - outline it with particles for half a minute",
			"/builder swap <block> <other block> - use something else instead",
			"/builder fast <on|off> - several blocks at once without aiming, or one by one like a player",
			"/builder boxes <on|off> - whether I use the shulker boxes you carry and those in the chests",
			"/builder stock <on|off> - fetch everything the build takes first and keep it in the chests, or a few layers at a time",
			"/builder seed <number> - the seed of this world. With an elytra I then fly to wherever the land has what the build takes",
			"/builder workshop <on|off> - on a wide site, make what I can out of the things in the chests before I build, or a few at a time meanwhile",
			"/builder water <on|off> - whether I pour the water of the build, or leave that to you",
			"/builder mending <auto|on|off> - spare tools with Mending and repair them with experience from monsters. On auto I do that as long as I carry such tools",
			"/builder repair - hunt hostile monsters around here until everything with Mending is nearly full, also without a build. Give me food, a weapon and armour first",
			"/builder cheat - what I do that no player could, and which of it is on",
			"/builder cheat <name|all> <on|off> - switch one of them",
			"/builder blacklist, /builder blacklist add <item>, remove <item> - what I never fetch or make, because you bring it",
			"/builder chest add, remove, list, scan - chests I may take things from and store in",
			"/builder helper <on|off> - write what happens to logs/schematicpilot.log, and take a few orders from config/schematicpilot-helper.txt",
			"/builder start - gather and build, or carry on with a half-finished build",
			"/builder status, /builder stop - check or stop",
	};

	@Override
	public void onInitializeClient() {
		Live.run("schematicpilot", this);
	}

	@Override
	public void begin(Host host) {
		Pilot.host = host;
		KeyMapping stopKey = host.key("key.schematicpilot.stop", InputConstants.KEY_J);
		host.startTick(mc -> {
			while (stopKey.consumeClick()) {
				Pilot.stop("Stopped.");
			}
			Recovery.onTick(mc);
			Crossing.onTick(mc);
			Portals.tick(mc);
			// The game does not pass keys on while a chest or crafting table is open.
			InputConstants.Key key = KeyMappingHelper.getBoundKeyOf(stopKey);
			if (Pilot.running() && mc.player != null && mc.player.containerMenu != mc.player.inventoryMenu && !stopKey.isUnbound()
					&& key.getType() == InputConstants.Type.KEYBOARD && InputConstants.isKeyDown(key.getValue())) {
				Pilot.stop("Stopped.");
			}
			Pilot.onTick(mc);
			Helper.tick(mc);
			Project.watch(mc);
			Preview.onTick(mc);
		});
		host.endTick(Pilot::afterTick);
		host.stopping(mc -> Pilot.stop("Stopped because the game closed."));
		host.windowKey(key -> !stopKey.matches(key) || !Pilot.stopInWindow());
		host.commands(SchematicPilotClient::commands);
	}

	// ---- Another version of this mod, while the game runs

	@Override
	public boolean calm(Minecraft mc) {
		return Pilot.calm(mc);
	}

	@Override
	public Map<String, Object> handOver(Minecraft mc) {
		return Pilot.handOver(mc);
	}

	@Override
	public void takeOver(Minecraft mc, Map<String, Object> job) {
		if (mc.level != null) {
			Project.again(mc);
		}
		Helper.again();
		Object what = job.get("job");
		if (what == null) {
			return;
		}
		Project project = Project.current(mc);
		Recovery.reset();
		Pilot.start(mc, pilot -> switch ((String) what) {
			case "build" -> {
				String problem = project.problem(mc);
				if (problem != null) {
					throw new IllegalStateException(problem);
				}
				BuildTask build = new BuildTask(pilot, project);
				build.takeOver(job);
				yield build;
			}
			case "repair" -> RepairTask.all(pilot);
			case "watch" -> new WatchTask(pilot);
			default -> throw new IllegalStateException("This version doesn't know the job " + what + ".");
		}, true);
		if (!Pilot.goesOn()) {
			throw new IllegalStateException(Pilot.lastResult());
		}
	}

	@Override
	public void end() {
		Pilot.host = null;
		Atlas.end();
		Helper.end();
	}

	/** Runs a command, and turns a mistake in this mod into a message instead of a crash. */
	private static int run(Minecraft mc, BiConsumer<Minecraft, Project> action) {
		try {
			action.accept(mc, Project.current(mc));
			return 1;
		} catch (RuntimeException e) {
			e.printStackTrace(System.out);
			Pilot.say(mc, "That went wrong: " + e.getMessage());
			return 0;
		}
	}

	private static LiteralArgumentBuilder<FabricClientCommandSource> simple(String name, BiConsumer<Minecraft, Project> action) {
		return literal(name).executes(c -> run(c.getSource().getClient(), action));
	}

	private static final String AT = "/builder at <x> <y> <z>";
	private static final String SWAP = "/builder swap <block> <other block>";

	/**
	 * A command that stops after a number or a word goes on to the server, and on its way there the game throws an error, because it
	 * does not know those of a mod. So all of them end here, with a word on what is missing.
	 */
	private static int usage(CommandContext<FabricClientCommandSource> c, String whole) {
		Pilot.say(c.getSource().getClient(), "Something is missing. It goes like this: " + whole);
		return 0;
	}

	private static LiteralArgumentBuilder<FabricClientCommandSource> unfinished(String name, String whole) {
		return literal(name).executes(c -> usage(c, whole));
	}

	/** For commands that change the plan, which must not happen halfway through a build. */
	private static BiConsumer<Minecraft, Project> idle(BiConsumer<Minecraft, Project> action) {
		return (mc, project) -> {
			if (Pilot.running()) {
				Pilot.say(mc, "Stop the build first with /builder stop.");
			} else {
				action.accept(mc, project);
				project.save(mc);
			}
		};
	}

	private static LiteralArgumentBuilder<FabricClientCommandSource> commands() {
		return simple("builder", SchematicPilotClient::help)
				.then(simple("help", SchematicPilotClient::help))
				.then(simple("list", (mc, project) -> {
					var files = Project.files(mc);
					Pilot.say(mc, files.isEmpty() ? "No .litematic files in " + Project.folder(mc) : "Schematics: " + String.join(", ", files));
				}))
				.then(unfinished("load", "/builder load <name>").then(argument("name", StringArgumentType.greedyString())
						.suggests(names(c -> Project.files(c.getClient())))
						.executes(c -> run(c.getSource().getClient(), idle((mc, project) -> load(mc, project, StringArgumentType.getString(c, "name")))))))
				.then(simple("here", idle((mc, project) -> place(mc, project, mc.player.blockPosition()))))
				.then(unfinished("at", AT).then(argument("x", IntegerArgumentType.integer()).executes(c -> usage(c, AT)).then(argument("y", IntegerArgumentType.integer()).executes(c -> usage(c, AT))
						.then(argument("z", IntegerArgumentType.integer()).executes(c -> run(c.getSource().getClient(), idle((mc, project) -> place(mc, project,
								new BlockPos(IntegerArgumentType.getInteger(c, "x"), IntegerArgumentType.getInteger(c, "y"), IntegerArgumentType.getInteger(c, "z"))))))))))
				.then(rotate())
				.then(simple("preview", Preview::start))
				.then(simple("show", (mc, project) -> {
					String problem = project.problem(mc);
					if (problem != null) {
						Pilot.say(mc, problem);
					} else {
						Preview.show();
						Pilot.say(mc, "Showing the edges for half a minute.");
					}
				}))
				.then(swap())
				.then(literal("fast").then(simple("on", idle((mc, project) -> fast(mc, project, true)))).then(simple("off", idle((mc, project) -> fast(mc, project, false)))))
				.then(literal("boxes").then(simple("on", idle((mc, project) -> boxes(mc, project, true)))).then(simple("off", idle((mc, project) -> boxes(mc, project, false)))))
				.then(literal("stock").then(simple("on", idle((mc, project) -> stock(mc, project, true)))).then(simple("off", idle((mc, project) -> stock(mc, project, false)))))
				.then(simple("seed", (mc, project) -> Pilot.say(mc, project.seed(mc) == null ? "I don't know the seed of this world. Type /builder seed <number>." : "The seed of this world is " + project.seed(mc) + "."))
						.then(argument("number", com.mojang.brigadier.arguments.LongArgumentType.longArg()).executes(c -> {
							long number = com.mojang.brigadier.arguments.LongArgumentType.getLong(c, "number");
							return run(c.getSource().getClient(), idle((mc, project) -> seed(mc, project, number)));
						})))
				.then(blacklist())
				.then(literal("workshop").then(simple("on", idle((mc, project) -> workshop(mc, project, true)))).then(simple("off", idle((mc, project) -> workshop(mc, project, false)))))
				.then(literal("water").then(simple("on", idle((mc, project) -> water(mc, project, true)))).then(simple("off", idle((mc, project) -> water(mc, project, false)))))
				.then(mending())
				.then(simple("repair", (mc, project) -> {
					if (Pilot.running()) {
						Pilot.say(mc, "I am busy with something else. Stop that first with /builder stop, then I repair everything.");
						return;
					}
					Recovery.reset();
					Pilot.start(mc, RepairTask::all);
				}))
				.then(cheat())
				.then(chest())
				.then(literal("helper").then(simple("on", (mc, project) -> helper(mc, project, true))).then(simple("off", (mc, project) -> helper(mc, project, false))))
				.then(simple("start", SchematicPilotClient::start))
				.then(simple("resume", SchematicPilotClient::start))
				.then(simple("stop", (mc, project) -> {
					if (!Pilot.stop("Stopped.")) {
						Pilot.say(mc, "Nothing is running.");
					}
				}))
				.then(simple("status", (mc, project) -> Pilot.say(mc, Pilot.status())));
	}

	private static void help(Minecraft mc, Project project) {
		for (String line : HELP) {
			Pilot.say(mc, line);
		}
	}

	private static void load(Minecraft mc, Project project, String name) {
		try {
			project.open(mc, name);
		} catch (IOException e) {
			Pilot.say(mc, "Could not load " + name + ": " + e.getMessage());
			return;
		}
		if (project.problem(mc) == null) {
			Blueprint plan = project.blueprint(mc);
			Pilot.say(mc, "Loaded " + project.file() + ". It still has its place from " + plan.corner.toShortString() + " to " + plan.far().toShortString() + ", turned " + project.turns() * 90
					+ " degrees. /builder start carries on there, /builder here moves it.");
			if (plan.leftDry() > 0) {
				Pilot.say(mc, Preview.dryNote(plan));
			}
		} else {
			Pilot.say(mc, "Loaded " + project.file() + ". Stand where the corner with the lowest x, y and z should go and type /builder here, then /builder preview.");
		}
		if (!project.schematic(mc).notes.isEmpty()) {
			Pilot.say(mc, "Not everything in this file can be built the way it was. The end of the preview says what is different.");
		}
	}

	private static void place(Minecraft mc, Project project, BlockPos corner) {
		if (project.schematic(mc) == null) {
			Pilot.say(mc, project.problem(mc));
			return;
		}
		project.place(mc, corner);
		String problem = project.problem(mc);
		Blueprint plan = project.blueprint(mc);
		Pilot.say(mc, problem != null ? problem : "It goes from " + plan.corner.toShortString() + " to " + plan.far().toShortString()
				+ ". Everything in there that is not part of it will be cleared. /builder show outlines it.");
		if (problem == null && plan.leftDry() > 0) {
			Pilot.say(mc, Preview.dryNote(plan));
		}
	}

	private static void fast(Minecraft mc, Project project, boolean on) {
		project.fast(on);
		Pilot.say(mc, on ? "Placing several blocks at once, without aiming at each one. A server with cheat protection may not like that." : "Placing blocks one by one, like a player.");
	}

	private static void boxes(Minecraft mc, Project project, boolean on) {
		project.boxes(on);
		Pilot.say(mc, on ? "I take building materials out of the shulker boxes you carry or keep in the chests, and pack empty ones for tall builds."
				: "I leave shulker boxes alone.");
	}

	private static void water(Minecraft mc, Project project, boolean on) {
		project.water(on);
		Pilot.say(mc, on ? "I pour the water of the build at the end." : "I leave the water of the build to you and build everything else dry.");
	}

	private static void stock(Minecraft mc, Project project, boolean on) {
		project.stock(on);
		Pilot.say(mc, on ? "I fetch what the whole build takes first, put it into the chests, and then build." : "I fetch materials for a few layers at a time while I build.");
	}

	private static void seed(Minecraft mc, Project project, long number) {
		project.seed(mc, number);
		Pilot.say(mc, "I have noted that. For what is not to be had around the build I fly to where the land has it, as long as I have an elytra.");
	}

	private static void workshop(Minecraft mc, Project project, boolean on) {
		project.workshop(on);
		Pilot.say(mc, on ? "On a wide site I first make what I can out of the things in the chests, and then build." : "I make things while I build, a few at a time.");
	}

	private static void helper(Minecraft mc, Project project, boolean on) {
		Helper.turn(mc, project, on);
		project.save(mc);
		Pilot.say(mc, on ? "I write what happens to logs/schematicpilot.log and take orders from config/schematicpilot-helper.txt: status, start, stop, skip, retry, down, boxes, fast, stock, workshop, mending and cheat. Nothing else."
				: "I write no log of my own and take no orders from a file.");
	}

	/** Looked at in every tick, so it can be changed in the middle of a build. */
	private static LiteralArgumentBuilder<FabricClientCommandSource> mending() {
		LiteralArgumentBuilder<FabricClientCommandSource> mending = simple("mending", (mc, project) -> Pilot.say(mc, mending(mc, project)));
		for (Mending.Mode mode : Mending.Mode.values()) {
			mending.then(simple(mode.id(), (mc, project) -> {
				project.mending(mode);
				project.save(mc);
				Pilot.say(mc, mending(mc, project));
			}));
		}
		return mending;
	}

	private static String mending(Minecraft mc, Project project) {
		String does = "I spare what has Mending, and when it gets low I repair it with experience from hostile monsters nearby. Before a long flight that my elytra is too worn for, I repair that first. /builder repair does everything now.";
		boolean carried = Mending.decides(mc.player, Mending.Mode.AUTO);
		return switch (project.mending()) {
			case AUTO -> "Mending tools is on automatic, and right now that means " + (carried ? "on: you carry tools or an elytra with Mending. " + does : "off: I see no tool and no elytra with Mending on you.");
			case ON -> "Mending tools is on. " + does;
			case OFF -> "Mending tools is off. I treat tools with Mending like all others.";
		};
	}

	private static LiteralArgumentBuilder<FabricClientCommandSource> cheat() {
		LiteralArgumentBuilder<FabricClientCommandSource> cheat = simple("cheat", (mc, project) -> {
			for (Tricks.Kind kind : Tricks.Kind.values()) {
				Pilot.say(mc, kind.id() + " is " + (project.tricks().contains(kind) ? "on" : "off") + ": " + kind.does);
			}
		});
		cheat.then(literal("all").then(simple("on", idle((mc, project) -> cheats(mc, project, true)))).then(simple("off", idle((mc, project) -> cheats(mc, project, false)))));
		for (Tricks.Kind kind : Tricks.Kind.values()) {
			LiteralArgumentBuilder<FabricClientCommandSource> one = literal(kind.id());
			for (boolean on : new boolean[] {true, false}) {
				one.then(simple(on ? "on" : "off", idle((mc, project) -> {
					project.trick(kind, on);
					Pilot.say(mc, on ? "From now on it " + kind.does + "." : kind.id() + " is off.");
				})));
			}
			cheat.then(one);
		}
		return cheat;
	}

	private static void cheats(Minecraft mc, Project project, boolean on) {
		for (Tricks.Kind kind : Tricks.Kind.values()) {
			project.trick(kind, on);
		}
		Pilot.say(mc, "All cheats are " + (on ? "on." : "off. /builder fast off also places blocks one by one."));
	}

	private static LiteralArgumentBuilder<FabricClientCommandSource> rotate() {
		LiteralArgumentBuilder<FabricClientCommandSource> rotate = literal("rotate");
		for (int i = 0; i < 4; i++) {
			int turns = i;
			rotate.then(simple(String.valueOf(i * 90), idle((mc, project) -> {
				project.turn(turns);
				Pilot.say(mc, "Turned to " + turns * 90 + " degrees clockwise. Its lowest corner stays where it is.");
			})));
		}
		return rotate;
	}

	private static LiteralArgumentBuilder<FabricClientCommandSource> blacklist() {
		SuggestionProvider<FabricClientCommandSource> items = names(c -> BuiltInRegistries.ITEM.keySet().stream().map(Identifier::getPath).toList());
		SuggestionProvider<FabricClientCommandSource> listed = names(c -> java.util.List.copyOf(Project.current(c.getClient()).blacklist()));
		return simple("blacklist", (mc, project) -> Pilot.say(mc, project.blacklist().isEmpty() ? "Nothing is on the blacklist. What only the End has and what animals give, but for the ink of squid, I never fetch either way."
				: "You bring these yourself: " + String.join(", ", project.blacklist())))
				.then(unfinished("add", "/builder blacklist add <item>").then(argument("item", StringArgumentType.word()).suggests(items).executes(c -> {
					String name = StringArgumentType.getString(c, "item");
					return run(c.getSource().getClient(), idle((mc, project) -> {
						if (!BuiltInRegistries.ITEM.containsKey(Identifier.withDefaultNamespace(name))) {
							Pilot.say(mc, "I don't know " + name + ".");
							return;
						}
						project.blacklist().add(name);
						Pilot.say(mc, name + " is on the blacklist now. I neither fetch nor make it. Put it into a chest or your bag.");
					}));
				})))
				.then(unfinished("remove", "/builder blacklist remove <item>").then(argument("item", StringArgumentType.word()).suggests(listed).executes(c -> {
					String name = StringArgumentType.getString(c, "item");
					return run(c.getSource().getClient(), idle((mc, project) -> Pilot.say(mc, project.blacklist().remove(name) ? name + " is off the blacklist." : name + " was not on the blacklist.")));
				})));
	}

	private static LiteralArgumentBuilder<FabricClientCommandSource> swap() {
		SuggestionProvider<FabricClientCommandSource> blocks = names(c -> BuiltInRegistries.BLOCK.keySet().stream().map(Identifier::getPath).toList());
		return unfinished("swap", SWAP).then(argument("from", StringArgumentType.word()).suggests(blocks).executes(c -> usage(c, SWAP))
				.then(argument("to", StringArgumentType.word()).suggests(blocks).executes(c -> run(c.getSource().getClient(), idle((mc, project) -> {
					String from = StringArgumentType.getString(c, "from").toLowerCase(java.util.Locale.ROOT);
					String to = StringArgumentType.getString(c, "to").toLowerCase(java.util.Locale.ROOT);
					for (String name : new String[] {from, to}) {
						if (!BuiltInRegistries.BLOCK.containsKey(Identifier.withDefaultNamespace(name))) {
							Pilot.say(mc, "There is no block called " + name + ".");
							return;
						}
					}
					String problem = from.equals(to) ? null : swapProblem(Rules.block(from), Rules.block(to));
					if (problem != null) {
						Pilot.say(mc, to + " cannot take the place of " + from + ": " + problem + ".");
						return;
					}
					project.swap(from, to);
					Pilot.say(mc, from.equals(to) ? from + " is used as it is again." : "Using " + to + " wherever the schematic has " + from + ".");
				})))));
	}

	/** Why a block cannot stand in for another one, or null when it can. */
	private static String swapProblem(Block from, Block to) {
		BlockState state = to.defaultBlockState();
		BlockState old = from.defaultBlockState();
		if (Rules.hasPartner(state) && (!Rules.hasPartner(old) || (Rules.value(old, "part") == null) != (Rules.value(state, "part") == null))) {
			return "it takes up two places in a way of its own";
		}
		return Rules.secondary(state) ? "it is only a part of another block" : Rules.cost(state).impossible();
	}

	private static LiteralArgumentBuilder<FabricClientCommandSource> chest() {
		return literal("chest")
				.then(simple("add", (mc, project) -> {
					BlockPos pos = lookedAt(mc);
					if (pos == null) {
						Pilot.say(mc, "Look at a chest, barrel or shulker box up close and type this again.");
						return;
					}
					BlockPos half = otherHalf(mc, pos);
					if (half != null && project.chests.containsKey(half)) {
						Pilot.say(mc, "I know this chest already. Both halves count as one.");
						return;
					}
					project.chests.put(pos, null);
					project.save(mc);
					Pilot.say(mc, "I may use the chest at " + pos.toShortString() + ". That makes " + project.chests.size() + ".");
				}))
				.then(simple("remove", (mc, project) -> {
					BlockPos pos = lookedAt(mc);
					if (pos != null && !project.chests.containsKey(pos) && otherHalf(mc, pos) != null) {
						pos = otherHalf(mc, pos);
					}
					boolean known = pos != null && project.chests.containsKey(pos);
					project.chests.remove(pos);
					project.save(mc);
					Pilot.say(mc, known ? "I will leave that chest alone." : "Look at a chest I was told about. /builder chest list shows them.");
				}))
				.then(simple("list", (mc, project) -> Pilot.say(mc, project.chests.isEmpty() ? "No chests yet. Look at one and type /builder chest add."
						: "Chests: " + String.join("; ", project.chests.entrySet().stream().map(e -> e.getKey().toShortString()
								+ (e.getValue() == null ? " (not opened yet)" : " (" + e.getValue().values().stream().mapToInt(i -> i).sum() + " items)")).toList()))))
				.then(simple("scan", (mc, project) -> {
					if (project.chests.isEmpty()) {
						Pilot.say(mc, "No chests yet. Look at one and type /builder chest add.");
					} else {
						Pilot.start(mc, pilot -> ChestTask.look(pilot, project, true));
					}
				}));
	}

	private static BlockPos otherHalf(Minecraft mc, BlockPos pos) {
		BlockState state = mc.level.getBlockState(pos);
		return state.getBlock() instanceof net.minecraft.world.level.block.ChestBlock && !"single".equals(Rules.value(state, "type"))
				? net.minecraft.world.level.block.ChestBlock.getConnectedBlockPos(pos, state) : null;
	}

	private static BlockPos lookedAt(Minecraft mc) {
		HitResult hit = mc.player.pick(mc.player.blockInteractionRange(), 1f, false);
		if (!(hit instanceof BlockHitResult block) || hit.getType() != HitResult.Type.BLOCK) {
			return null;
		}
		BlockState state = mc.level.getBlockState(block.getBlockPos());
		return ChestTask.holds(state) ? block.getBlockPos().immutable() : null;
	}

	static void start(Minecraft mc, Project project) {
		ErrandTask.Errand errand = ErrandTask.paused(mc);
		if (errand != null) {
			Recovery.reset();
			Pilot.start(mc, pilot -> new ErrandTask(pilot, errand));
			return;
		}
		String problem = project.problem(mc);
		if (problem != null) {
			Pilot.say(mc, problem);
			return;
		}
		if (project.away(mc) > (!project.tricks().contains(Tricks.Kind.FLY) || !Wings.carried(mc.player) ? MAX_AWAY : MAX_FLIGHT)) {
			Pilot.say(mc, "The site is " + (int) project.away(mc) + " blocks away. Go there first, or put it somewhere else with /builder here.");
			return;
		}
		project.save(mc);
		Recovery.reset();
		ErrandTask.reset();
		if (project.gone(mc)) {
			Pilot.say(mc, project.file() + ".litematic is no longer in the schematics folder. I still have it until the game closes. Put it back to carry on after that.");
		}
		Pilot.start(mc, pilot -> new BuildTask(pilot, project));
	}

	private static SuggestionProvider<FabricClientCommandSource> names(Function<FabricClientCommandSource, Collection<String>> options) {
		return (c, builder) -> {
			options.apply(c.getSource()).stream().filter(o -> o.toLowerCase().contains(builder.getRemainingLowerCase())).sorted().limit(200)
					.forEach(builder::suggest);
			return builder.buildFuture();
		};
	}
}