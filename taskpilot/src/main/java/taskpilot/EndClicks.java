package taskpilot;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;

/** Touches every slot once and then waits for the server. When it lags, it shows what was in there before the click once more. */
final class EndClicks {
	private final EndHands arm;
	private final Map<Integer, Integer> last = new HashMap<>();
	private int menu = -1;
	private int now;

	EndClicks(EndHands arm) {
		this.arm = arm;
	}

	/** Every tick, with the number of the menu that is open. */
	void tick(int menu) {
		now++;
		if (menu != this.menu) {
			this.menu = menu;
			last.clear();
		}
	}

	private boolean waiting(int slot) {
		return last.containsKey(slot) && now - last.get(slot) <= arm.answer();
	}

	Slot find(List<Slot> slots, Predicate<ItemStack> wanted) {
		return Boxes.find(slots.stream().filter(s -> !waiting(s.index)).toList(), wanted);
	}

	void clicked(Slot slot) {
		last.put(slot.index, now);
	}

	/** Whether what the menu shows now is true. */
	boolean answered() {
		return last.keySet().stream().noneMatch(this::waiting);
	}
}
