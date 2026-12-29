package schematicpilot;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.BaseRailBlock;
import net.minecraft.world.item.PlaceOnFluidBlockItem;
import net.minecraft.world.level.block.AbstractCandleBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.block.CeilingHangingSignBlock;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.CopperBulbBlock;
import net.minecraft.world.level.block.CoralBlock;
import net.minecraft.world.level.block.CoralFanBlock;
import net.minecraft.world.level.block.CoralPlantBlock;
import net.minecraft.world.level.block.CoralWallFanBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.FlowerPotBlock;
import net.minecraft.world.level.block.HugeMushroomBlock;
import net.minecraft.world.level.block.LeverBlock;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.LiquidBlockContainer;
import net.minecraft.world.level.block.MossyCarpetBlock;
import net.minecraft.world.level.block.MultifaceBlock;
import net.minecraft.world.level.block.SignBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.VineBlock;
import net.minecraft.world.level.block.WeatheringCopper;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.Property;

/** Knows what each block is made from, how it is put together, and which details matter when comparing. */
final class Rules {
	/** Details the player decides when placing. Everything else follows from the surroundings or changes by itself. */
	private static final Set<String> PLACED = Set.of("facing", "axis", "half", "hinge", "face", "rotation", "orientation", "type",
			"part", "hanging", "attachment", "vertical_direction");
	/** Details that build up by using the same item again. */
	private static final Set<String> COUNTS = Set.of("layers", "candles", "pickles", "eggs", "flower_amount", "segment_amount");
	/** Details set afterwards by right-clicking. */
	private static final Set<String> CLICKED = Set.of("delay", "mode", "note", "inverted", "open", "powered", "lit", "charges", "copper_golem_pose", "level");
	private static final Set<String> FACES = Set.of("north", "south", "east", "west", "up", "down");
	/** A growing plant turns its older parts into a separate "plant" block by itself. */
	private static final Map<String, String> SAME_PLANT = Map.of("kelp_plant", "kelp", "cave_vines_plant", "cave_vines", "twisting_vines_plant",
			"twisting_vines", "weeping_vines_plant", "weeping_vines", "bamboo_sapling", "bamboo", "attached_melon_stem", "melon_stem",
			"attached_pumpkin_stem", "pumpkin_stem", "big_dripleaf_stem", "big_dripleaf");
	/** Blocks that exist as items only in creative mode, or that nothing in survival gives you. */
	private static final Set<String> IMPOSSIBLE = Set.of("bedrock", "barrier", "light", "command_block", "chain_command_block",
			"repeating_command_block", "structure_block", "jigsaw", "test_block", "test_instance_block", "spawner", "trial_spawner", "vault",
			"end_portal_frame", "reinforced_deepslate", "budding_amethyst", "petrified_oak_slab", "suspicious_sand", "suspicious_gravel",
			"frogspawn", "frosted_ice", "fire", "soul_fire", "nether_portal", "end_portal", "end_gateway", "bubble_column", "chorus_plant");

	private static final String BY_HAND = "it has to be lit by hand with flint and steel";
	/** Blocks that no item places, although there is a way to get them. */
	private static final Map<String, String> NOT_PLACED = Map.of("fire", BY_HAND, "soul_fire", BY_HAND, "nether_portal", BY_HAND, "tall_seagrass",
			"it only grows from seagrass with bone meal");

	private Rules() {
	}

	/** What one block takes from the inventory. impossible is a reason, or null when it can be placed. */
	record Cost(Map<Item, Integer> items, Set<String> tools, String impossible) { }

	/** Right-clicking a block with something to change it. never: which way the player must not look, or null. */
	record Use(Predicate<ItemStack> item, String itemName, boolean topOnly, boolean sneak, Direction never) {
		Use(Predicate<ItemStack> item, String itemName, boolean topOnly, boolean sneak) {
			this(item, itemName, topOnly, sneak, null);
		}
	}

	static String id(BlockState state) {
		return Terrain.id(state);
	}

	static Item item(String id) {
		return BuiltInRegistries.ITEM.getValue(net.minecraft.resources.Identifier.withDefaultNamespace(id));
	}

	static Block block(String id) {
		return BuiltInRegistries.BLOCK.getValue(net.minecraft.resources.Identifier.withDefaultNamespace(id));
	}

	static String name(Item item) {
		return BuiltInRegistries.ITEM.getKey(item).getPath();
	}

	/** The log with its bark still on, for one without. Null for everything else. */
	static Item unstripped(Item item) {
		String name = name(item);
		Item log = name.startsWith("stripped_") ? item(name.substring("stripped_".length())) : Items.AIR;
		return log == Items.AIR ? null : log;
	}

	/** What a stripped log takes when it goes up with its bark on and is stripped where it stands. */
	static Cost barked(BlockState want) {
		Cost cost = cost(want);
		Map<Item, Integer> items = new LinkedHashMap<>();
		cost.items().forEach((item, count) -> items.put(unstripped(item) == null ? item : unstripped(item), count));
		return new Cost(items, Set.of("axe"), cost.impossible());
	}

	private static String plant(String id) {
		return SAME_PLANT.getOrDefault(id, id);
	}

	static boolean sameBlock(BlockState a, BlockState b) {
		return a.getBlock() == b.getBlock() || plant(id(a)).equals(plant(id(b)));
	}

	/** Copper turns green by itself. What was placed right stays right, however old it gets. */
	static boolean aged(BlockState have, BlockState want) {
		Block block = want.getBlock();
		while (block instanceof WeatheringCopper) {
			block = WeatheringCopper.getNext(block).orElse(null);
			if (block == have.getBlock()) {
				return true;
			}
		}
		return false;
	}

	static boolean source(BlockState state) {
		return liquid(state) && state.getFluidState().isSource();
	}

	/** Water turns into a bubble column by itself above soul sand and magma. */
	static boolean liquid(BlockState state) {
		return state.getBlock() instanceof LiquidBlock || state.is(Blocks.BUBBLE_COLUMN);
	}

	/** A piston's arm, or something it is moving right now. */
	static boolean moving(BlockState state) {
		return state.is(Blocks.PISTON_HEAD) || state.is(Blocks.MOVING_PISTON);
	}

	static boolean flowing(BlockState state) {
		return state.getBlock() instanceof LiquidBlock && !state.getFluidState().isSource();
	}

	private static boolean waterlogged(BlockState state) {
		return state.getValueOrElse(BlockStateProperties.WATERLOGGED, false);
	}

	/** The other half of a door, bed or tall plant, or a piston's arm. It appears by itself. */
	static boolean secondary(BlockState state) {
		String id = id(state);
		if (id.equals("piston_head") || id.equals("moving_piston")) {
			return true;
		}
		return "upper".equals(value(state, "half")) || "head".equals(value(state, "part"));
	}

	/** Where the half is that brings this one along, or null when this is not such a half. */
	static Direction partner(BlockState state) {
		if (!secondary(state)) {
			return null;
		}
		return "upper".equals(value(state, "half")) ? Direction.DOWN : Direction.byName(value(state, "facing")).getOpposite();
	}

	private static final List<String> ON_WALLS = List.of("ladder", "tripwire_hook", "wall_torch", "wall_sign", "wall_banner");

	/** The side a button, lever, ladder or sign hangs on. Null for what does not hang. */
	static Direction hold(BlockState state) {
		String face = value(state, "face");
		if ("floor".equals(face) || "ceiling".equals(face)) {
			return "floor".equals(face) ? Direction.DOWN : Direction.UP;
		}
		return "wall".equals(face) || ON_WALLS.stream().anyMatch(id(state)::endsWith) ? Direction.byName(value(state, "facing")).getOpposite() : null;
	}

	/** Whether placing the first block makes the second one, its other half, appear. */
	static boolean brings(BlockState first, BlockState second) {
		if (first == null || id(second).equals("moving_piston")) {
			return false;
		}
		return id(second).equals("piston_head") ? id(first).endsWith("piston") : first.getBlock() == second.getBlock() && hasPartner(first);
	}

	/** The half of a door, bed or tall plant that is placed, and brings the other one with it. */
	static boolean hasPartner(BlockState state) {
		return "lower".equals(value(state, "half")) || "foot".equals(value(state, "part"));
	}

	static String value(BlockState state, String name) {
		Property<?> property = state.getBlock().getStateDefinition().getProperty(name);
		return property == null ? null : value(state, property);
	}

	private static <T extends Comparable<T>> String value(BlockState state, Property<T> property) {
		return property.getName(state.getValue(property));
	}

	private static boolean faces(BlockState state) {
		return state.getBlock() instanceof VineBlock || state.getBlock() instanceof MultifaceBlock;
	}

	/** Whether the player sets this detail by clicking the finished block. */
	private static boolean clicked(BlockState state, String property) {
		if (!CLICKED.contains(property)) {
			return false;
		}
		return switch (property) {
			case "powered" -> state.getBlock() instanceof LeverBlock;
			case "open" -> !id(state).equals("iron_door") && !id(state).equals("iron_trapdoor") && !id(state).equals("barrel");
			case "mode" -> id(state).equals("comparator");
			case "lit" -> state.getBlock() instanceof AbstractCandleBlock || state.getBlock() instanceof CampfireBlock;
			case "level" -> id(state).equals("water_cauldron");
			default -> true;
		};
	}

	/** Whether the player decides this detail when placing, and it is not the way it should be. */
	private static boolean misplaced(BlockState have, BlockState want, Property<?> property) {
		String name = property.getName();
		if (name.equals("thickness")) {
			return merged(have) != merged(want);
		}
		return (placed(want, name) || COUNTS.contains(name) || (faces(want) && FACES.contains(name)))
				&& !have.getValue(property).equals(want.getValue(property));
	}

	private static boolean placed(BlockState state, String name) {
		return PLACED.contains(name) || name.equals("attached") && state.getBlock() instanceof CeilingHangingSignBlock;
	}

	/** Two tips of dripstone that meet join, unless the player sneaks. */
	private static boolean merged(BlockState state) {
		return "tip_merge".equals(value(state, "thickness"));
	}

	/** Redstone dust on its own is a cross or a dot, and a click changes one into the other. */
	private static boolean toggled(BlockState have, BlockState want) {
		return want.is(Blocks.REDSTONE_WIRE) && have.is(Blocks.REDSTONE_WIRE) && (arms(have) == 0 && arms(want) == 4 || arms(have) == 4 && arms(want) == 0);
	}

	private static int arms(BlockState wire) {
		int arms = 0;
		for (String side : new String[] {"north", "south", "east", "west"}) {
			arms += value(wire, side).equals("none") ? 0 : 1;
		}
		return arms;
	}

	/** The position this block joins up with: the other half of a double chest, or the tip of dripstone it meets. */
	static BlockPos partner(BlockPos pos, BlockState want) {
		if (want.getBlock() instanceof ChestBlock && !"single".equals(value(want, "type"))) {
			return ChestBlock.getConnectedBlockPos(pos, want);
		}
		return merged(want) ? pos.relative(want.getValue(BlockStateProperties.VERTICAL_DIRECTION)) : null;
	}

	/** Coral that dies unless there is water in it or beside it. */
	static boolean needsWater(BlockState want) {
		return want.getBlock() instanceof CoralBlock || want.getBlock() instanceof CoralPlantBlock || want.getBlock() instanceof CoralFanBlock
				|| want.getBlock() instanceof CoralWallFanBlock;
	}

	/** Goes on top of water, where there is nothing else to click. */
	static boolean floats(Item item) {
		return item instanceof PlaceOnFluidBlockItem;
	}

	/** Something that is not as drawn although the right block is there, and that this mod does not set. Null when there is nothing. */
	static String detail(BlockState have, BlockState want) {
		if (have.getBlock() != want.getBlock()) {
			return null;
		}
		for (Property<?> property : want.getProperties()) {
			String name = property.getName();
			boolean seen = switch (name) {
				case "shape" -> Rails.is(want);
				case "open" -> !clicked(want, name) && !id(want).equals("barrel");
				case "lit" -> want.getBlock() instanceof CopperBulbBlock;
				case "extended", "bites" -> true;
				case "level" -> id(want).equals("powder_snow_cauldron") || id(want).equals("composter");
				case "waterlogged" -> waterlogged(have);
				default -> FACES.contains(name) && (want.getBlock() instanceof HugeMushroomBlock || want.getBlock() instanceof MossyCarpetBlock);
			};
			if (seen && !have.getValue(property).equals(want.getValue(property))) {
				return name;
			}
		}
		return null;
	}

	/** Whether this position is finished. */
	static boolean same(BlockState have, BlockState want) {
		if (want.isAir()) {
			return have.isAir() || flowing(have);
		}
		if (want.getBlock() instanceof LiquidBlock) {
			// Flowing water and lava arrive by themselves once the source is there.
			return flowing(want) ? have.isAir() || liquid(have) : source(have) && have.is(Blocks.LAVA) == want.is(Blocks.LAVA);
		}
		if (id(want).equals("dirt") && id(have).equals("grass_block")) {
			return true;
		}
		if (aged(have, want)) {
			return same(want.getBlock().withPropertiesOf(have), want);
		}
		if (!sameBlock(have, want)) {
			return false;
		}
		if (waterlogged(want) && !waterlogged(have)) {
			return false;
		}
		if (have.getBlock() != want.getBlock()) {
			return sameFront(have, want);
		}
		if (toggled(have, want)) {
			return false;
		}
		for (Property<?> property : want.getProperties()) {
			if (misplaced(have, want, property) || clicked(want, property.getName()) && !have.getValue(property).equals(want.getValue(property))) {
				return false;
			}
		}
		return true;
	}

	private static boolean sameFront(BlockState a, BlockState b) {
		String front = value(a, "facing");
		return front == null || value(b, "facing") == null || front.equals(value(b, "facing"));
	}

	/** Everything the player decides when placing is right, so only water or clicking is left to do. */
	static boolean placedRight(BlockState have, BlockState want) {
		if (have.getBlock() != want.getBlock()) {
			return false;
		}
		for (Property<?> property : want.getProperties()) {
			if (misplaced(have, want, property)) {
				return false;
			}
		}
		return true;
	}

	/** Something is there already that more of the same item can complete, such as one of two slabs. */
	static boolean partial(BlockState have, BlockState want) {
		return have.getBlock() == want.getBlock() && !placedRight(have, want) && progress(null, have, want, false);
	}

	/**
	 * Whether placing would get closer to the goal.
	 *
	 * @param have what is there now, or null when it does not matter
	 * @param loneChest a double chest whose other half is not there yet may start as a single one, and so may dripstone tips that meet
	 */
	static boolean progress(BlockState have, BlockState result, BlockState goal, boolean loneChest) {
		if (!sameBlock(result, goal)) {
			return false;
		}
		if (result.getBlock() != goal.getBlock()) {
			return sameFront(result, goal);
		}
		boolean adding = have != null && have.getBlock() == goal.getBlock();
		if (adding && result.equals(have)) {
			return false;
		}
		boolean anyFace = !faces(goal);
		for (Property<?> property : goal.getProperties()) {
			String name = property.getName();
			String got = value(result, property);
			String wanted = value(goal, property);
			if (COUNTS.contains(name)) {
				if (Integer.parseInt(got) > Integer.parseInt(wanted) || (adding && Integer.parseInt(got) <= Integer.parseInt(value(have, property)))) {
					return false;
				}
			} else if (faces(goal) && FACES.contains(name)) {
				if (got.equals("true") && !wanted.equals("true")) {
					return false;
				}
				anyFace |= got.equals("true");
			} else if (goal.getBlock() instanceof SlabBlock && name.equals("type")) {
				if (!got.equals(wanted) && (adding || !wanted.equals("double"))) {
					return false;
				}
			} else if (goal.getBlock() instanceof ChestBlock && name.equals("type")) {
				if (!got.equals(wanted) && !(loneChest && got.equals("single"))) {
					return false;
				}
			} else if (Rails.is(goal) && name.equals("shape")) {
				if (!Rails.curve(Rails.shape(goal)) && Rails.straight(Rails.shape(goal)) != Rails.straight(Rails.shape(result))) {
					return false;
				}
			} else if (name.equals("thickness")) {
				if (merged(result) != merged(goal) && !(loneChest && merged(goal))) {
					return false;
				}
			} else if (placed(goal, name) && !got.equals(wanted)) {
				return false;
			}
		}
		return anyFace;
	}

	/** The server needs to know exactly where the player looks before these are placed. */
	static boolean directional(BlockState state) {
		for (Property<?> property : state.getProperties()) {
			if (PLACED.contains(property.getName())) {
				return true;
			}
		}
		return false;
	}

	/** The block to put down first, when the finished one is made in place, such as farmland from dirt. */
	static BlockState base(BlockState want, Predicate<Item> carried) {
		String id = id(want);
		if (id.equals("farmland") || id.equals("dirt_path")) {
			return Blocks.DIRT.defaultBlockState();
		}
		if (want.getBlock() instanceof FlowerPotBlock pot && pot.getPotted() != Blocks.AIR) {
			return Blocks.FLOWER_POT.defaultBlockState();
		}
		if (id.endsWith("_cauldron")) {
			return Blocks.CAULDRON.defaultBlockState();
		}
		if (id.endsWith("candle_cake")) {
			return Blocks.CAKE.defaultBlockState();
		}
		if (id.equals("big_dripleaf_stem")) {
			return Blocks.BIG_DRIPLEAF.withPropertiesOf(want);
		}
		if (id.startsWith("stripped_") && !carried.test(want.getBlock().asItem())) {
			return block(id.substring("stripped_".length())).withPropertiesOf(want);
		}
		return want;
	}

	/** The right-click that turns what is there into what is wanted, or null when there is none. */
	static Use use(BlockState have, BlockState want) {
		String from = id(have);
		String to = id(want);
		boolean soil = from.equals("dirt") || from.equals("grass_block");
		if (to.equals("farmland") && (soil || from.equals("dirt_path"))) {
			return new Use(s -> Bag.id(s).endsWith("_hoe") && Bag.sound(s), "a hoe", true, false);
		}
		if (to.equals("dirt_path") && soil) {
			return new Use(s -> Bag.id(s).endsWith("_shovel") && Bag.sound(s), "a shovel", true, false);
		}
		if (to.equals("stripped_" + from)) {
			return new Use(Bag::strips, "an axe", false, false);
		}
		if (from.equals("flower_pot") && want.getBlock() instanceof FlowerPotBlock pot) {
			return with(pot.getPotted().asItem(), false);
		}
		if (from.equals("cake") && to.endsWith("candle_cake")) {
			return with(item(to.replace("_cake", "")), false);
		}
		if (from.equals("cauldron") && to.endsWith("_cauldron")) {
			return with(item(to.replace("_cauldron", "_bucket")), false);
		}
		if (from.equals("water_cauldron") && to.equals(from)) {
			int more = level(want) - level(have);
			return more == 0 ? null : with(more > 0 ? Items.WATER_BUCKET : Items.GLASS_BOTTLE, false);
		}
		if (!placedRight(have, want)) {
			return null;
		}
		if (toggled(have, want)) {
			return new Use(HARMLESS, null, false, false);
		}
		if (waterlogged(want) && !waterlogged(have)) {
			// Sneaking would pour the water beside the block, and without sneaking a door or chest just opens.
			return waterFirst(want) ? null : with(Items.WATER_BUCKET, false);
		}
		for (Property<?> property : want.getProperties()) {
			if (clicked(want, property.getName()) && !have.getValue(property).equals(want.getValue(property))) {
				return click(have, want, property.getName());
			}
		}
		return null;
	}

	/** An axe turns a copper golem's statue back into a golem, and a head would end up on top of a note block. */
	private static final Predicate<ItemStack> HARMLESS = s -> !Bag.id(s).endsWith("_axe") && !s.is(ItemTags.NOTE_BLOCK_TOP_INSTRUMENTS);

	private static Use click(BlockState have, BlockState want, String property) {
		boolean on = "true".equals(value(want, property));
		return switch (property) {
			case "lit" -> on ? new Use(s -> s.is(Items.FLINT_AND_STEEL), "flint and steel", false, false)
					: want.getBlock() instanceof CampfireBlock ? new Use(s -> Bag.id(s).endsWith("_shovel") && Bag.sound(s), "a shovel", false, false) : null;
			case "charges" -> Integer.parseInt(value(have, property)) > Integer.parseInt(value(want, property)) ? null : with(Items.GLOWSTONE, false);
			// Opened from the front, a gate turns round to open away from the player.
			case "open" -> new Use(HARMLESS, null, false, false, on && want.getBlock() instanceof FenceGateBlock ? want.getValue(FenceGateBlock.FACING).getOpposite() : null);
			default -> new Use(HARMLESS, null, false, false);
		};
	}

	private static int level(BlockState state) {
		return state.getValueOrElse(BlockStateProperties.LEVEL_CAULDRON, 0);
	}

	/** Whether this is a tool as Cost names them. */
	static boolean isTool(ItemStack stack, String tool) {
		return Bag.id(stack).equals(tool) || Bag.id(stack).endsWith("_" + tool);
	}

	/** The simplest tool of a kind. */
	static Item tool(String tool) {
		return item(tool.equals("flint_and_steel") ? tool : "wooden_" + tool);
	}

	private static Use with(Item item, boolean sneak) {
		return new Use(s -> s.is(item), name(item), false, sneak);
	}

	/** What concrete powder turns into in water. */
	static Block concrete(BlockState powder) {
		return block(id(powder).replace("_powder", ""));
	}

	/** Only goes on top of something, but stays where it is when that is taken away. So it can hang in the air in a finished build. */
	static boolean hovers(BlockState want) {
		return want.getBlock() instanceof net.minecraft.world.level.block.CandleBlock;
	}

	/** Running water sweeps this away. */
	static boolean washes(BlockState state) {
		return !state.isAir() && !(state.getBlock() instanceof LiquidBlock) && !(state.getBlock() instanceof LiquidBlockContainer) && !(state.getBlock() instanceof SignBlock)
				&& !id(state).equals("sugar_cane") && !id(state).endsWith("_portal") && state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).isEmpty();
	}

	/** Water has to be out of the way before this goes in, or it is lost or soaks up the water and leaks. */
	static boolean keepDry(BlockState want) {
		return washes(want) || want.hasProperty(BlockStateProperties.WATERLOGGED) && !waterlogged(want);
	}

	/** Has to be put into water that is already there. Kelp and seagrass are in water without saying so, and a leaf hides its stem from a bucket. */
	static boolean waterFirst(BlockState want) {
		return waterlogged(want) && (Placer.reacts(want) || needsWater(want) || id(want).contains("dripleaf"))
				|| !liquid(want) && !want.hasProperty(BlockStateProperties.WATERLOGGED) && want.getFluidState().isSource();
	}

	static boolean water(BlockState want) {
		return !want.is(Blocks.LAVA) && source(want);
	}

	/** The same without its water, for a player who pours that himself. What only lives in water goes with it. */
	static BlockState dried(BlockState want) {
		if (liquid(want) ? !want.is(Blocks.LAVA) : want.is(Blocks.LILY_PAD) || needsWater(want) || !want.hasProperty(BlockStateProperties.WATERLOGGED) && want.getFluidState().isSource()) {
			return Blocks.AIR.defaultBlockState();
		}
		return waterlogged(want) ? want.setValue(BlockStateProperties.WATERLOGGED, false) : want;
	}

	/** Every item that goes into one block, and tools it needs that are not used up. */
	static Cost cost(BlockState want) {
		Map<Item, Integer> items = new LinkedHashMap<>();
		String id = id(want);
		if (want.isAir() || secondary(want) || flowing(want)) {
			return new Cost(items, Set.of(), null);
		}
		if (source(want)) {
			items.put(want.is(Blocks.LAVA) ? Items.LAVA_BUCKET : Items.WATER_BUCKET, 1);
			return new Cost(items, Set.of(), null);
		}
		if (NOT_PLACED.containsKey(id)) {
			return new Cost(items, Set.of(), NOT_PLACED.get(id));
		}
		if (IMPOSSIBLE.contains(id) || id.startsWith("infested_")) {
			return new Cost(items, Set.of(), "it does not exist as an item in survival");
		}
		if (id.equals("mangrove_propagule") && "true".equals(value(want, "hanging"))) {
			return new Cost(items, Set.of(), "it only grows from mangrove leaves with bone meal");
		}
		if (waterlogged(want) || waterFirst(want)) {
			items.put(Items.WATER_BUCKET, 1);
		}
		if (id.equals("water_cauldron") && level(want) < 3) {
			items.put(Items.GLASS_BOTTLE, 3 - level(want));
		}
		if (id.equals("respawn_anchor") && !value(want, "charges").equals("0")) {
			items.put(Items.GLOWSTONE, Integer.parseInt(value(want, "charges")));
		}
		Set<String> tools = clicked(want, "lit") && "true".equals(value(want, "lit")) != want.getBlock() instanceof CampfireBlock
				? Set.of(want.getBlock() instanceof CampfireBlock ? "shovel" : "flint_and_steel") : Set.of();
		BlockState base = base(want, i -> true);
		if (base != want) {
			items.put(base.getBlock().asItem(), 1);
			Use use = use(base, want);
			if (id.equals("farmland")) {
				return new Cost(items, Set.of("hoe"), null);
			}
			if (id.equals("dirt_path")) {
				return new Cost(items, Set.of("shovel"), null);
			}
			if (use != null && use.itemName != null) {
				items.merge(item(use.itemName), 1, Integer::sum);
			}
			return new Cost(items, tools, null);
		}
		Item item = placeItem(want);
		if (item == Items.AIR) {
			return new Cost(items, Set.of(), "there is no item that places it");
		}
		items.merge(item, amount(want), Integer::sum);
		return new Cost(items, tools, null);
	}

	static Item placeItem(BlockState state) {
		String id = id(state);
		if (id.equals("cave_vines") || id.equals("cave_vines_plant")) {
			return Items.GLOW_BERRIES;
		}
		if (SAME_PLANT.containsKey(id)) {
			return block(plant(id)).asItem();
		}
		if (id.equals("tall_seagrass") || id.equals("pale_moss_carpet") && "false".equals(value(state, "bottom"))) {
			return Items.AIR;
		}
		return state.getBlock().asItem();
	}

	/** How many of its item a block takes in total. */
	static int amount(BlockState state) {
		if (state.getBlock() instanceof SlabBlock) {
			return "double".equals(value(state, "type")) ? 2 : 1;
		}
		int amount = 0;
		for (Property<?> property : state.getProperties()) {
			if (COUNTS.contains(property.getName())) {
				return Integer.parseInt(value(state, property));
			}
			if (faces(state) && FACES.contains(property.getName()) && value(state, property).equals("true")) {
				amount++;
			}
		}
		return Math.max(1, amount);
	}

	/** Main blocks first, then doors that would close off the way in, then things that switch redstone on, then water and lava. */
	static int group(BlockState want) {
		String id = id(want);
		if (want.getBlock() instanceof LiquidBlock || waterFirst(want)) {
			return 3;
		}
		// What goes off comes after everything that could set it off, and what a step sets off comes last.
		if (id.equals("tnt")) {
			return 4;
		}
		if (id.endsWith("_pressure_plate") || id.equals("tripwire") || id.endsWith("sculk_sensor")) {
			return 5;
		}
		if (needsWater(want)) {
			return 4;
		}
		if (id.equals("redstone_torch") || id.equals("redstone_wall_torch") || id.equals("redstone_block") || id.equals("lever")) {
			return 2;
		}
		return want.getBlock() instanceof DoorBlock || want.getBlock() instanceof FenceGateBlock ? 1 : 0;
	}

	/** Swaps one block for another and keeps the details they share, such as which way stairs face. */
	static java.util.function.UnaryOperator<BlockState> swapper(Map<String, String> swaps) {
		Map<Block, Block> blocks = new HashMap<>();
		swaps.forEach((from, to) -> blocks.put(block(from), block(to)));
		return state -> {
			Block other = blocks.get(state.getBlock());
			return other == null ? state : other.withPropertiesOf(state);
		};
	}
}