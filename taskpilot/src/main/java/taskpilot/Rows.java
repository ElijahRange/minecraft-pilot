package taskpilot;

import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.function.Predicate;

import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;

/**
 * Rows through the layers that go together. Along a row there is always something in reach, and nothing stays behind that it
 * would have to come back for, so it never has to stop digging to walk. The next layers have their rows across or further to
 * the side. What was left lying falls down there, and it steps on a good part of that without going anywhere for it.
 */
final class Rows {
	/** Everything this wide is in reach from one row. */
	private static final int STRIP = 8;
	/** Where in its strip a row runs, for one time along and one time across each. */
	private static final int[] PLACES = {3, 5, 2, 4};
	/** The blocks beside a finished pit stand higher and are only in reach from closer up. */
	private static final int BESIDE_PIT = 2;
	/** Plans this much closer than what is in reach, because it never stands exactly in the middle of a block. */
	private static final double SLACK = 0.3;
	private static final int FORWARD = 4;
	private static final int ASIDE = 2;
	/** One block off the row is as bad as this many less along it. */
	private static final double SIDESTEP = 0.7;
	/** So many steps ahead are dug before anything else. */
	private static final int PATH = 2;

	final int top;
	final int low;
	private final Terrain terrain;
	private final boolean alongX;
	private final int first;
	private final int last;
	private final int side;
	private final int otherSide;
	/** One for each strip, across. */
	private final int[] rows;
	/** Cells it could not get to. */
	private final Set<BlockPos> avoided = new HashSet<>();
	private int strip = -1;
	private int way = 1;
	/** How far along the row the block is that would be left behind next. */
	private int rear;

	/** round: counts up with every one of these. railing: columns next to a finished pit. */
	Rows(Terrain terrain, int minX, int minZ, int maxX, int maxZ, int top, int low, int round, BiPredicate<Integer, Integer> railing) {
		this.terrain = terrain;
		this.top = top;
		this.low = low;
		this.alongX = round % 2 == 0;
		this.first = alongX ? minX : minZ;
		this.last = alongX ? maxX : maxZ;
		this.side = alongX ? minZ : minX;
		this.otherSide = alongX ? maxZ : maxX;
		int middle = (first + last) / 2;
		boolean pit = alongX ? railing.test(middle, side - 1) : railing.test(side - 1, middle);
		boolean otherPit = alongX ? railing.test(middle, otherSide + 1) : railing.test(otherSide + 1, middle);
		int place = PLACES[round / 2 % PLACES.length];
		this.rows = new int[(otherSide - side + STRIP) / STRIP];
		for (int i = 0; i < rows.length; i++) {
			int from = side + i * STRIP;
			int to = Math.min(otherSide, from + STRIP - 1);
			rows[i] = i == 0 && pit ? from + BESIDE_PIT : i == rows.length - 1 && otherPit ? to - BESIDE_PIT : Math.min(from + place, to);
		}
	}

	private int along(BlockPos pos) {
		return way * (alongX ? pos.getX() : pos.getZ());
	}

	private int across(BlockPos pos) {
		return alongX ? pos.getZ() : pos.getX();
	}

	private int strip(BlockPos pos) {
		return Math.clamp((across(pos) - side) / STRIP, 0, rows.length - 1);
	}

	private BlockPos cell(int along, int across, int y) {
		return alongX ? new BlockPos(way * along, y, across) : new BlockPos(across, y, way * along);
	}

	/** Part of the rows, and still to be dug. What stands higher is only taken along in passing. */
	private boolean open(BlockPos pos) {
		int along = alongX ? pos.getX() : pos.getZ();
		return pos.getY() <= top && along >= first && along <= last && across(pos) >= side && across(pos) <= otherSide
				&& !terrain.digger.asked(pos) && terrain.digger.can(pos) && !terrain.underfoot(pos);
	}

	/** The block that is left behind next in this strip, or where the closest other one begins. Null when nothing is left. */
	BlockPos next(List<BlockPos> due) {
		List<BlockPos> open = due.stream().filter(this::open).toList();
		if (open.isEmpty()) {
			return null;
		}
		BlockPos feet = terrain.feet();
		if (open.stream().noneMatch(pos -> strip(pos) == strip)) {
			strip = strip(open.stream().min(Comparator.comparingDouble(pos -> pos.distSqr(feet))).orElseThrow());
			way = 1;
			int from = open.stream().filter(pos -> strip(pos) == strip).mapToInt(this::along).min().orElseThrow();
			int to = open.stream().filter(pos -> strip(pos) == strip).mapToInt(this::along).max().orElseThrow();
			way = Math.abs(along(feet) - from) <= Math.abs(to - along(feet)) ? 1 : -1;
			Pilot.debug("row " + (alongX ? "z " : "x ") + rows[strip] + " of layers " + top + " to " + low + ", way " + way + " from " + feet);
		}
		BlockPos next = open.stream().filter(pos -> strip(pos) == strip)
				.min(Comparator.<BlockPos>comparingInt(this::along).thenComparingDouble(pos -> pos.distSqr(feet))).orElseThrow();
		rear = along(next);
		return next;
	}

	/** Best first: the way ahead, then whatever is left behind first, and the other strips only when there is nothing else. */
	void sort(List<BlockPos> near) {
		boolean above = terrain.feet().getY() > low;
		// Up on the layers it opens a place to go down first.
		int from = above ? rear : along(terrain.feet());
		near.sort(Comparator.<BlockPos, Boolean>comparing(pos -> terrain.liquid(pos.below()))
				.thenComparingInt(pos -> strip < 0 || strip(pos) != strip ? 2 : ahead(pos, from, above) ? 0 : 1)
				.thenComparingInt(this::along).thenComparingInt(pos -> -pos.getY()));
	}

	private boolean ahead(BlockPos pos, int from, boolean above) {
		int steps = along(pos) - from;
		return across(pos) == rows[strip] && steps > 0 && steps <= PATH && pos.getY() <= (above ? top : low + 1);
	}

	/** The furthest place along the row from where nothing gets left behind, or null when there is none yet. */
	BlockPos spot(BlockPos job, List<BlockPos> due, Predicate<BlockPos> region) {
		double range = terrain.digger.range() + Digger.START_REACH - SLACK;
		int from = along(job);
		List<BlockPos> behind = due.stream().filter(pos -> open(pos) && strip(pos) == strip && along(pos) <= from + FORWARD).toList();
		BlockPos best = null;
		double bestScore = -Double.MAX_VALUE;
		for (int along = from + FORWARD; along >= from - FORWARD; along--) {
			for (int across = rows[strip] - ASIDE; across <= rows[strip] + ASIDE; across++) {
				double score = along - SIDESTEP * Math.abs(across - rows[strip]);
				BlockPos cell = cell(along, across, low);
				if (score <= bestScore || avoided.contains(cell) || !region.test(cell) || !terrain.passable(cell) || !terrain.passable(cell.above()) || !terrain.floor(cell.below())) {
					continue;
				}
				Vec3 eye = PathSearch.eyeAt(cell);
				int here = along;
				if (Digger.distance(eye, job) <= range && behind.stream().allMatch(pos -> along(pos) > here || Digger.distance(eye, pos) <= range)) {
					best = cell;
					bestScore = score;
				}
			}
		}
		return best;
	}

	/** There is no way to this cell. */
	void avoid(BlockPos cell) {
		avoided.add(cell);
	}
}
