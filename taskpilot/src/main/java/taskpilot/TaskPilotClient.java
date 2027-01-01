package taskpilot;

import static net.fabricmc.fabric.api.client.command.v2.ClientCommands.argument;
import static net.fabricmc.fabric.api.client.command.v2.ClientCommands.literal;

import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.suggestion.SuggestionProvider;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

import pilotlive.Host;
import pilotlive.Live;
import pilotlive.Work;

/** Hooks into the game only in {@link #begin}, so that another version can take over while it runs. */
public class TaskPilotClient implements ClientModInitializer, Work {
	/** What twelve shulker boxes hold. */
	private static final int MAX_LOGS = 20736;
	private static final String[] HELP = {
			"/pilot wood [logs] - chop trees and replant them. Packs the logs into the shulker boxes you carry",
			"/pilot calcite [count] - dig out the calcite around you, best in an ice cave, and pack it into the shulker boxes you carry. Without a count until all is full",
			"/pilot obsidian [count] - dig the obsidian pillars on the End's main island and pack the obsidian into the shulker boxes you carry. Without a count it goes on until everything is full",
			"/pilot sand [count] - dig sand in a desert and pack it into the shulker boxes you carry. Without a count it goes on until everything is full",
			"/pilot farm [width] [length] [crop] - build a farm around you (3 to 9 wide)",
			"/pilot mine <ore> [count] - dig down and mine an ore",
			"/pilot mine <ore> [count] xray - dig straight to ore hidden in the loaded chunks. Only where x-ray is allowed",
			"/pilot mine netherite [count] [xray] - mine ancient debris in the Nether, with a diamond or netherite pickaxe",
			"/pilot portal - go back to the portal nearest to where you started mining in the Nether, along the way you came",
			"/pilot up - dig straight up to the surface from wherever you are, around lava. /pilot surface does the same",
			"/pilot chunk - see what clearing this whole chunk would take",
			"/pilot chunk start [lowest y] - clear the chunk you are standing in",
			"/pilot chunks <wide> <deep> - see what clearing several chunks would take, ahead and to your right",
			"/pilot area <x1> <z1> <x2> <z2> [start] [lowest y] - see or clear every chunk between two corners",
			EndCommand.HELP,
			EnchantTask.HELP,
			"/pilot enchant extras on or off - also want Thorns III on armor and Knockback II on the sword",
			"/pilot harvest - pick ripe crops nearby and replant them",
			"/pilot status, /pilot stop - check or stop the task",
			"/pilot pack on or off - pack what is dug into the shulker boxes you carry. Clearing chunks also takes boxes from the chests by the bed, and empties the full ones into them",
			"/pilot fastbreak on or off - dig faster when you mine by hand. The N key switches it too",
			"/pilot afk on or off - stay online when you are idle: a quick sneak on the spot every four minutes, so that a Realm doesn't throw you out",
			"/pilot cheat - see the cheats it uses. /pilot cheat <name> on or off switches one",
	};

	@Override
	public void onInitializeClient() {
		Live.run("taskpilot", this);
	}

	@Override
	public void begin(Host host) {
		Pilot.host = host;
		KeyMapping stopKey = host.key("key.taskpilot.stop", InputConstants.KEY_K);
		KeyMapping breakKey = host.key("key.taskpilot.fastbreak", InputConstants.KEY_N);
		host.startTick(mc -> {
			while (stopKey.consumeClick()) {
				Pilot.stop("Stopped.");
			}
			while (breakKey.consumeClick()) {
				ByHand.toggle(mc);
			}
			Pilot.onTick(mc);
			ByHand.begin(mc);
		});
		host.endTick(mc -> {
			ByHand.end();
			Pilot.afterTick(mc);
			Awake.tick(mc);
		});
		host.commands(TaskPilotClient::commands);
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
	public void takeOver(Minecraft mc, Map<String, Object> left) {
		ByHand.again();
		Awake.again();
		Pilot.takeOver(mc, left);
	}

	@Override
	public void end() {
		Pilot.host = null;
		EndMap.end();
	}

	private static LiteralArgumentBuilder<FabricClientCommandSource> commands() {
		return literal("pilot")
				.executes(TaskPilotClient::help)
				.then(literal("help").executes(TaskPilotClient::help))
				.then(literal("stop").executes(c -> {
					if (!Pilot.stop("Stopped.")) {
						c.getSource().sendFeedback(Component.literal("[TaskPilot] Nothing is running."));
					}
					return 1;
				}))
				.then(literal("status").executes(c -> {
					c.getSource().sendFeedback(Component.literal("[TaskPilot] " + Pilot.status()));
					return 1;
				}))
				.then(literal("wood")
						.executes(c -> run(c, p -> new WoodTask(p, 32, true)))
						.then(argument("logs", IntegerArgumentType.integer(1, MAX_LOGS))
								.executes(c -> run(c, p -> new WoodTask(p, number(c, "logs"), true)))))
				.then(literal("calcite")
						.executes(c -> run(c, p -> new CalciteTask(p, Integer.MAX_VALUE)))
						.then(argument("count", IntegerArgumentType.integer(1, MAX_LOGS))
								.executes(c -> run(c, p -> new CalciteTask(p, number(c, "count"))))))
				.then(literal("sand")
						.executes(c -> run(c, p -> new SandTask(p, SandTask.ALL)))
						.then(argument("count", IntegerArgumentType.integer(1, MAX_LOGS))
								.executes(c -> run(c, p -> new SandTask(p, number(c, "count"))))))
				.then(literal("obsidian")
						.executes(c -> run(c, p -> new ObsidianTask(p, Integer.MAX_VALUE)))
						.then(argument("count", IntegerArgumentType.integer(1, MAX_LOGS))
								.executes(c -> run(c, p -> new ObsidianTask(p, number(c, "count"))))))
				.then(literal("portal").executes(c -> run(c, PortalTask::new)))
				.then(literal("up").executes(c -> run(c, SurfaceTask::new)))
				.then(literal("surface").executes(c -> run(c, SurfaceTask::new)))
				.then(literal("chunk")
						.executes(c -> {
							return preview(c, p -> AreaTask.here(p, null));
						})
						.then(literal("start")
								.executes(c -> run(c, p -> AreaTask.here(p, null)))
								.then(argument("lowest", IntegerArgumentType.integer(-2032, 2031))
										.executes(c -> run(c, p -> AreaTask.here(p, number(c, "lowest")))))))
				.then(literal("chunks").executes(c -> unfinished(c, "/pilot chunks"))
						.then(argument("wide", IntegerArgumentType.integer(1, AreaTask.MAX_CHUNKS)).executes(c -> unfinished(c, "/pilot chunks"))
								.then(argument("deep", IntegerArgumentType.integer(1, AreaTask.MAX_CHUNKS))
										.executes(c -> preview(c, p -> AreaTask.facing(p, number(c, "wide"), number(c, "deep")))))))
				.then(literal("area").executes(c -> unfinished(c, "/pilot area"))
						.then(coordinate("x1").then(coordinate("z1").then(coordinate("x2").then(coordinate("z2")
								.executes(c -> preview(c, p -> area(c, p, null)))
								.then(literal("start")
										.executes(c -> run(c, p -> area(c, p, null)))
										.then(argument("lowest", IntegerArgumentType.integer(-2032, 2031))
												.executes(c -> run(c, p -> area(c, p, number(c, "lowest")))))))))))
				.then(choice("fastbreak", ByHand::text, ByHand::choose))
				.then(choice("afk", Awake::text, Awake::choose))
				.then(pack())
				.then(literal("enchant")
						.executes(c -> {
							Pilot.show(c.getSource().getClient(), EnchantTask::preview);
							return 1;
						})
						.then(literal("start").executes(c -> run(c, EnchantTask::new)))
						.then(choice("extras", Gear::extrasText, Gear::extras)))
				.then(EndCommand.tree())
				.then(cheat())
				.then(literal("harvest").executes(c -> run(c, HarvestTask::new)))
				.then(literal("farm")
						.executes(c -> run(c, p -> new FarmTask(p, 9, 9, "wheat")))
						.then(argument("width", IntegerArgumentType.integer(3, 9)).executes(c -> unfinished(c, "/pilot farm"))
								.then(argument("length", IntegerArgumentType.integer(3, 9))
										.executes(c -> run(c, p -> new FarmTask(p, number(c, "width"), number(c, "length"), "wheat")))
										.then(argument("crop", StringArgumentType.word())
												.suggests(names(FarmTask.SEEDS.keySet()))
												.executes(TaskPilotClient::farm)))))
				.then(literal("mine").executes(c -> unfinished(c, "/pilot mine"))
						.then(argument("ore", StringArgumentType.word())
								.suggests(names(MineTask.HEIGHTS.keySet()))
								.executes(c -> mine(c, 16, false))
								.then(literal("xray").executes(c -> mine(c, 16, true)))
								.then(argument("count", IntegerArgumentType.integer(1, 2304))
										.executes(c -> mine(c, number(c, "count"), false))
										.then(literal("xray").executes(c -> mine(c, number(c, "count"), true))))));
	}

	/** Something that is on or off and counts at once. */
	private static LiteralArgumentBuilder<FabricClientCommandSource> choice(String name, Supplier<String> text, Predicate<Boolean> choose) {
		LiteralArgumentBuilder<FabricClientCommandSource> choice = literal(name).executes(c -> {
			c.getSource().sendFeedback(Component.literal("[TaskPilot] " + text.get() + "."));
			return 1;
		});
		for (boolean on : new boolean[] {true, false}) {
			choice.then(literal(on ? "on" : "off").executes(c -> {
				boolean saved = choose.test(on);
				c.getSource().sendFeedback(Component.literal("[TaskPilot] " + text.get() + (saved ? "." : ", but I couldn't save that. The game log says why.")));
				return 1;
			}));
		}
		return choice;
	}

	private static LiteralArgumentBuilder<FabricClientCommandSource> pack() {
		LiteralArgumentBuilder<FabricClientCommandSource> pack = literal("pack").executes(c -> {
			c.getSource().sendFeedback(Component.literal("[TaskPilot] Packing into shulker boxes is " + (Packer.on() ? "on." : "off.")));
			return 1;
		});
		for (boolean on : new boolean[] {true, false}) {
			pack.then(literal(on ? "on" : "off").executes(c -> {
				String text = "Packing into shulker boxes is " + (on ? "on" : "off") + (Pilot.running() ? " from the next start." : ".");
				c.getSource().sendFeedback(Component.literal("[TaskPilot] " + (Packer.choose(on) ? text : "I couldn't save that. The game log says why.")));
				return 1;
			}));
		}
		return pack;
	}

	private static LiteralArgumentBuilder<FabricClientCommandSource> cheat() {
		LiteralArgumentBuilder<FabricClientCommandSource> cheat = literal("cheat");
		cheat.executes(c -> {
			Set<Tricks.Kind> chosen = Tricks.chosen();
			for (Tricks.Kind kind : Tricks.Kind.values()) {
				c.getSource().sendFeedback(Component.literal("[TaskPilot] " + kind.id() + " is " + (chosen.contains(kind) ? "on" : "off") + ": " + kind.does));
			}
			return 1;
		});
		for (Tricks.Kind kind : Tricks.Kind.values()) {
			LiteralArgumentBuilder<FabricClientCommandSource> one = literal(kind.id()).executes(c -> unfinished(c, "/pilot cheat"));
			for (boolean on : new boolean[] {true, false}) {
				one.then(literal(on ? "on" : "off").executes(c -> {
					String text = kind.id() + " is " + (on ? "on" : "off") + (Pilot.running() ? " from the next start." : ".");
					c.getSource().sendFeedback(Component.literal("[TaskPilot] " + (Tricks.choose(kind, on) ? text : "I couldn't save that. The game log says why.")));
					return 1;
				}));
			}
			cheat.then(one);
		}
		return cheat;
	}

	private static SuggestionProvider<FabricClientCommandSource> names(Set<String> options) {
		return (c, builder) -> {
			options.stream().filter(o -> o.startsWith(builder.getRemainingLowerCase())).sorted().forEach(builder::suggest);
			return builder.buildFuture();
		};
	}

	private static int number(CommandContext<FabricClientCommandSource> c, String name) {
		return IntegerArgumentType.getInteger(c, name);
	}

	private static int help(CommandContext<FabricClientCommandSource> c) {
		for (String line : HELP) {
			c.getSource().sendFeedback(Component.literal(line));
		}
		return 1;
	}

	/**
	 * Every word and number has to run something. The game passes on a command that stops halfway to the server, and throws an
	 * exception on the way.
	 */
	private static int unfinished(CommandContext<FabricClientCommandSource> c, String start) {
		c.getSource().sendError(Component.literal("There is something missing. The whole command:"));
		for (String line : HELP) {
			if (line.startsWith(start + " ")) {
				c.getSource().sendError(Component.literal(line));
			}
		}
		return 0;
	}

	private static int farm(CommandContext<FabricClientCommandSource> c) {
		String crop = StringArgumentType.getString(c, "crop");
		if (!FarmTask.SEEDS.containsKey(crop)) {
			c.getSource().sendError(Component.literal("Unknown crop. Try: " + String.join(", ", FarmTask.SEEDS.keySet())));
			return 0;
		}
		return run(c, p -> new FarmTask(p, number(c, "width"), number(c, "length"), crop));
	}

	private static int mine(CommandContext<FabricClientCommandSource> c, int count, boolean xray) {
		String name = StringArgumentType.getString(c, "ore");
		String ore = Set.of("ancient_debris", "debris").contains(name) ? MineTask.NETHERITE : name;
		if (!MineTask.HEIGHTS.containsKey(ore)) {
			c.getSource().sendError(Component.literal("Unknown ore. Try: " + String.join(", ", MineTask.HEIGHTS.keySet())));
			return 0;
		}
		return run(c, p -> new MineTask(p, ore, count, xray));
	}

	private static com.mojang.brigadier.builder.RequiredArgumentBuilder<FabricClientCommandSource, Integer> coordinate(String name) {
		return argument(name, IntegerArgumentType.integer(-30000000, 30000000)).executes(c -> unfinished(c, "/pilot area"));
	}

	private static AreaTask area(CommandContext<FabricClientCommandSource> c, Pilot pilot, Integer lowest) {
		return AreaTask.between(pilot, number(c, "x1"), number(c, "z1"), number(c, "x2"), number(c, "z2"), lowest);
	}

	private static int preview(CommandContext<FabricClientCommandSource> c, Function<Pilot, AreaTask> area) {
		Pilot.preview(c.getSource().getClient(), area);
		return 1;
	}

	private static int run(CommandContext<FabricClientCommandSource> c, Function<Pilot, Task> task) {
		Pilot.start(c.getSource().getClient(), task);
		return 1;
	}
}
