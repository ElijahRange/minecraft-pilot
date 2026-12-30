package schematicpilot;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;

/** Where in the world things come from and what it takes to get them, as counted in land of every kind. The table is made by census/sources.mjs. */
final class Sources {
	private static final Set<String> CAVES = Set.of("lush_caves", "dripstone_caves", "sulfur_caves", "deep_dark", "ice_caves");
	/** Fewer than this many out of a million lying in the open are not worth looking for up there. */
	private static final double SEEN = 1;
	private static final int SURFACE = 58;

	/**
	 * each: how many a block gives. state: what it has to be like, or empty. much: how many there are in a million blocks, or in the
	 * whole of a structure. open: which part of them is in sight.
	 */
	record Source(String item, String block, String tool, double each, String state, boolean nether, String kind, String place, int much, double open, int low, int high) {
		/** Only part of something that was built there. */
		boolean built() {
			return kind.equals("built");
		}

		/** Lies or grows where one can walk up to it. */
		boolean surface() {
			return !built() && !CAVES.contains(place) && much * open >= SEEN && high >= SURFACE;
		}

		/** The only animal it goes for. much is what those in a thousand chunks give. */
		boolean squid() {
			return block.equals("squid");
		}

		/** On the bottom of the sea, where it doesn't go. Kelp grows up to the surface. */
		boolean wet() {
			return !squid() && place.endsWith("ocean") && !block.endsWith("ice") && !block.startsWith("snow") && !block.startsWith("kelp");
		}

		/** The Warden comes for whoever makes a noise there. */
		boolean deadly() {
			return place.equals("deep_dark") || block.startsWith("sculk");
		}

		/** Ticks for one, by how far apart they are. */
		double effort() {
			if (squid()) {
				return 15 + 14000.0 / Math.max(1, much);
			}
			double near = Math.max(0.3, much * each * (surface() ? open : 1));
			return surface() ? 6 + 150 / Math.sqrt(near) : 20 + 900 / Math.cbrt(near);
		}

		boolean fits(BlockState there) {
			if (!Terrain.id(there).equals(block)) {
				return false;
			}
			for (String part : state.isEmpty() ? new String[0] : state.split(",")) {
				int is = part.indexOf('=');
				for (Property<?> property : there.getProperties()) {
					if (property.getName().equals(part.substring(0, is)) && !there.getValue(property).toString().equalsIgnoreCase(part.substring(is + 1))) {
						return false;
					}
				}
			}
			return true;
		}
	}

	private static final Map<String, List<Source>> all = new HashMap<>();
	private static final Set<String> ground = new HashSet<>();

	static {
		for (String line : lines("/sources.tsv")) {
			String[] p = line.split("\t");
			all.computeIfAbsent(p[0], k -> new ArrayList<>()).add(new Source(p[0], p[1], p[2].equals("-") ? "" : p[2], Double.parseDouble(p[3]), p[4].equals("-") ? "" : p[4], p[5].equals("the_nether"),
					p[6], p[7], Integer.parseInt(p[8]), Double.parseDouble(p[9]), Integer.parseInt(p[10]), Integer.parseInt(p[11])));
		}
		ground.addAll(lines("/natural.txt"));
	}

	private Sources() {
	}

	private static List<String> lines(String name) {
		try (BufferedReader in = new BufferedReader(new InputStreamReader(Sources.class.getResourceAsStream(name), StandardCharsets.UTF_8))) {
			return in.lines().filter(l -> !l.isBlank() && !l.startsWith("#")).toList();
		} catch (IOException | RuntimeException e) {
			Pilot.debug("could not read " + name + ": " + e);
			return List.of();
		}
	}

	/** Only to be had where the Warden is. */
	static boolean deadly(String item) {
		return !of(item).isEmpty() && of(item).stream().allMatch(s -> s.deadly() || s.built());
	}

	static List<Source> of(String item) {
		return all.getOrDefault(item, List.of());
	}

	static Set<String> items() {
		return all.keySet();
	}

	/** The land itself makes this kind of block somewhere in this dimension. */
	static boolean natural(Level level, String block) {
		return ground.contains(level.dimension().identifier().getPath() + " " + block);
	}

	static Block block(String id) {
		return BuiltInRegistries.BLOCK.getValue(Identifier.withDefaultNamespace(id));
	}

	/** How the name of a tool ends that gets something out of it, or nothing when any will do. Snow takes a shovel. */
	static String kind(String block) {
		return level(block) >= 0 ? "_pickaxe" : digsWithShovel(block) && block(block).defaultBlockState().requiresCorrectToolForDrops() ? "_shovel" : "";
	}

	static boolean digsWithHoe(String block) {
		return block(block).defaultBlockState().is(net.minecraft.tags.BlockTags.MINEABLE_WITH_HOE);
	}

	static boolean digsWithShovel(String block) {
		return block(block).defaultBlockState().is(BlockTags.MINEABLE_WITH_SHOVEL);
	}

	/** The pickaxe it takes to get anything out of it, 0 for wood or gold, or -1 when it takes none. */
	static int level(String block) {
		BlockState state = block(block).defaultBlockState();
		return !state.requiresCorrectToolForDrops() || !state.is(BlockTags.MINEABLE_WITH_PICKAXE) ? -1
				: state.is(BlockTags.NEEDS_DIAMOND_TOOL) ? 3 : state.is(BlockTags.NEEDS_IRON_TOOL) ? 2 : state.is(BlockTags.NEEDS_STONE_TOOL) ? 1 : 0;
	}
}