package taskpilot;

import java.util.IdentityHashMap;
import java.util.Map;
import java.util.regex.Pattern;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.state.BlockState;

/** Natural blocks that mining has to leave alone because of what is next to them. */
final class Keepout {
	/** Things that people build with, which also covers mineshafts, strongholds and other structures. */
	private static final Pattern BUILT = Pattern.compile("planks|brick|stairs|slab|_wall|fence|door|glass|wool|concrete|_carpet|torch|lantern|rail$"
			+ "|_bed$|_table|ladder|sign$|banner|polished|chiseled|cut_|smooth_(?!basalt)|piston|lever|button|pressure_plate|repeater|comparator"
			+ "|redstone_(wire|lamp|block)|(?<!raw_)(iron|gold|diamond|emerald|lapis|coal|netherite|quartz|copper)_block|copper_(grate|bulb)|tile|scaffolding|farmland"
			+ "|dirt_path|candle|bookshelf");

	private final Terrain terrain;
	private final Map<Block, Boolean> built = new IdentityHashMap<>();

	Keepout(Terrain terrain) {
		this.terrain = terrain;
	}

	/** Sand or gravel resting on this block would come down with it, and could let out water or lava from higher up. */
	boolean holdsUpLiquid(BlockPos pos) {
		for (BlockPos up = pos.above(); terrain.state(up).getBlock() instanceof FallingBlock; up = up.above()) {
			if (terrain.liquid(up.above()) || terrain.liquid(up.north()) || terrain.liquid(up.south()) || terrain.liquid(up.east())
					|| terrain.liquid(up.west())) {
				return true;
			}
		}
		return false;
	}

	static boolean built(BlockState state) {
		return state.hasBlockEntity() || BUILT.matcher(Terrain.id(state)).find();
	}

	/** Digging this out would open up, or scratch the outside of, something that was built. */
	boolean touchesBuilding(BlockPos pos) {
		for (Direction side : Direction.values()) {
			BlockPos next = pos.relative(side);
			BlockState state = terrain.state(next);
			if (!state.isAir() && (state.hasBlockEntity() || built.computeIfAbsent(state.getBlock(), b -> BUILT.matcher(Terrain.id(state)).find()))
					&& !terrain.placed.contains(next)) {
				return true;
			}
		}
		return false;
	}
}