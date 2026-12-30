package pilotmenu;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.mojang.blaze3d.platform.InputConstants;

import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.narration.NarratedElementType;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Util;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

/** The window: the bar with the tabs, the list of pages, the status at the bottom, and whatever asks a question in front of it all. */
final class MenuScreen extends Screen {
	/** Something in front of the page that wants an answer first. */
	interface Dialog {
		int width();

		int height();

		void draw(int x, int y, int w, int h);

		default void enter() {
		}
	}

	private static final int HEAD = 26;
	private static final int FOOT = 25;
	private static final int BANNER = 15;
	private static final long HEARD_FOR = 6000;

	final Ui ui = new Ui(this);
	final Memory memory = Memory.get();
	final Settings settings = new Settings(this);
	final JobPage jobs = new JobPage(this);
	final PilotPages pilot = new PilotPages(this);
	final BuilderPages builder = new BuilderPages(this);
	final MainPages main = new MainPages(this);
	Page page;
	private Dialog dialog;
	private long dialogSince;
	private final long opened = Util.getMillis();
	/** What was said up to here has been read. */
	private long saidBefore = Answers.now();
	private String search = "";
	private EditBox searchBox;

	MenuScreen() {
		super(Component.translatable("key.pilotmenu.open"));
		Page last = Page.HOME;
		for (Page p : Page.values()) {
			last = p.name().equals(memory.page) ? p : last;
		}
		page = last;
		// Whoever opens it while a bot works wants to know about that first.
		if (Bots.state(Side.PILOT).busy() || Bots.state(Side.BUILDER).busy()) {
			page = Page.HOME;
		}
	}

	Minecraft mc() {
		return Minecraft.getInstance();
	}

	// ---- Going somewhere ----

	void open(Page to) {
		if (page != to) {
			page = to;
			memory.page = to.name();
			ui.jump("page", 0);
			ui.scrollTo("page:" + to, 0);
			setFocused(null);
		}
		clearSearch();
	}

	private void clearSearch() {
		search = "";
		if (searchBox != null) {
			searchBox.setValue("");
		}
	}

	void ask(Dialog dialog) {
		this.dialog = dialog;
		dialogSince = Util.getMillis();
		setFocused(null);
		ui.jump("dialog", 0);
	}

	void answered() {
		saidBefore = Answers.now();
		dialog = null;
		setFocused(null);
	}

	Dialog dialog() {
		return dialog;
	}

	@Override
	public boolean isPauseScreen() {
		// In a world of one's own the game would stand still, and with it what the mods answer.
		return false;
	}

	@Override
	public void removed() {
		memory.save();
		Pictures.clear();
	}

	// ---- Sending commands ----

	/** What the entry does with these values, after the questions it takes. */
	void use(Entry entry, Map<String, String> values) {
		String command = Commands.fill(entry.form(), values);
		switch (entry.kind()) {
			case JOB -> start(entry.side(), title(entry, values), picture(entry, values), command, entry.form());
			case LOOK -> {
				onClose();
				run(command);
			}
			case ASK -> {
				Runnable answer = () -> ask(new Answer(this, entry.title(), entry.side(), command));
				// Nobody knows what a command does that is not in the list. It may be a job.
				if (entry.page() == Page.OTHER) {
					alone(entry.side(), "Stop and go on", answer);
				} else {
					answer.run();
				}
			}
			case SET, SWITCH -> run(command);
		}
	}

	boolean run(String command) {
		boolean done = Commands.run(command);
		Bots.stale();
		return done;
	}

	private static String title(Entry entry, Map<String, String> values) {
		Option pick = entry.pick();
		String title = pick != null && values.get(pick.name()) != null && entry.page() == Page.MINE ? "Mine " + Words.title(values.get(pick.name())).toLowerCase(Locale.ROOT) : entry.title();
		String count = values.get("count") != null ? values.get("count") : values.get("logs");
		return count == null ? title : title + ", " + count;
	}

	private static Item picture(Entry entry, Map<String, String> values) {
		Option pick = entry.pick();
		return pick != null && values.get(pick.name()) != null ? Words.item(values.get(pick.name())) : entry.icon();
	}

	/** Only one of the bots may press keys at a time, and neither works while a window is open. */
	void start(Side side, String title, Item icon, String command, String form) {
		alone(side, "Stop and start", () -> startNow(side, title, icon, command, form));
	}

	/** Asks before it stops whatever is running, and does it at once when nothing is. */
	private void alone(Side side, String yes, Runnable then) {
		List<Side> busy = new ArrayList<>();
		for (Side one : Side.values()) {
			if (Bots.state(one).busy()) {
				busy.add(one);
			}
		}
		if (busy.isEmpty()) {
			then.run();
			return;
		}
		String who = busy.size() > 1 ? "Both bots are" : busy.getFirst() == Side.PILOT ? "The pilot is" : "The builder is";
		ask(new Confirm(this, who + " still working", List.of(Bots.state(busy.getFirst()).status(), "Only one can work at a time. Stop " + (busy.size() > 1 ? "both" : "it") + " and start this instead?"),
				yes, side.color, null, () -> {
					busy.forEach(one -> run(one.command + " stop"));
					then.run();
				}));
	}

	private void startNow(Side side, String title, Item icon, String command, String form) {
		memory.remember(new Memory.Done(side.name(), title, net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(icon).toString(), command, form));
		onClose();
		run(command);
	}

	void stop(Side side) {
		run(side.command + " stop");
	}

	// ---- Drawing ----

	private int panelX;
	private int panelY;
	private int panelW;
	private int panelH;

	/** How much bigger than the game's own menus. Only on big screens with a small GUI scale, where it would be tiny otherwise. */
	private int zoom() {
		return Math.max(1, (Math.min(width / 640, height / 360) + 1) / 2);
	}

	@Override
	public void extractBackground(GuiGraphicsExtractor g) {
		extractBlurredBackground(g);
	}

	/** A mistake in here must not take the game down while a bot is at work, so it only costs the menu. Test games want to know. */
	private boolean safely(java.util.function.BooleanSupplier what) {
		try {
			return what.getAsBoolean();
		} catch (RuntimeException | LinkageError e) {
			if (System.getProperty("taskpilot.test") != null) {
				throw e;
			}
			e.printStackTrace(System.out);
			PilotMenuClient.failed(e);
			mc().execute(() -> {
				if (mc().gui.screen() == this) {
					onClose();
				}
				if (mc().player != null) {
					mc().player.sendSystemMessage(Component.literal("[PilotMenu] Something in the menu went wrong, so it closed: " + e + ". The commands still work."));
				}
			});
			return true;
		}
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor g) {
		safely(() -> {
			try {
				frame(g);
			} finally {
				ui.tidy();
			}
			return true;
		});
	}

	private void frame(GuiGraphicsExtractor g) {
		int zoom = zoom();
		int w = width / zoom;
		int h = height / zoom;
		ui.push(g);
		g.pose().scale(zoom, zoom);
		ui.begin(g, w, h, zoom, (double) g.mouseX() / zoom, (double) g.mouseY() / zoom);
		float in = Math.min(1, (Util.getMillis() - opened) / 140f);
		ui.shown = in;
		ui.fill(0, 0, w, h, Look.DIM);
		int margin = w >= 500 && h >= 300 ? 12 : w >= 400 ? 6 : 4;
		panelW = Math.min(w - 2 * margin, 520);
		panelH = Math.min(h - 2 * margin, 324);
		panelX = (w - panelW) / 2;
		panelY = (h - panelH) / 2 + Math.round((1 - in) * (1 - in) * 10);
		panel();
		if (later != null) {
			g.nextStratum();
			later.run();
			later = null;
		}
		ui.shown = 1;
		if (dialog != null) {
			dialog(w, h);
		}
		ui.end();
	}

	private void panel() {
		int x = panelX;
		int y = panelY;
		int w = panelW;
		int h = panelH;
		ui.round(x - 1, y - 1, w + 2, h + 3, Look.EDGE);
		ui.round(x, y, w, h, Look.PANEL);
		head(x, y, w);
		boolean home = page == Page.HOME && search.isBlank();
		boolean paused = Bots.state(Side.PILOT).running() || Bots.state(Side.BUILDER).running();
		int top = y + HEAD;
		int bottom = y + h - (home ? 0 : FOOT);
		if (paused) {
			banner(x, top, w);
			top += BANNER;
		}
		if (!home) {
			foot(x, bottom, w);
		}
		said(x, y + h - FOOT, w);
		if (!search.isBlank()) {
			main.found(search, x + 8, top + 6, w - 16, bottom - top - 8);
			return;
		}
		// Where the names would take the room that map and choices need beside each other, the icons have to do.
		int nav = page == Page.HOME ? 0 : w >= 424 ? 98 : 28;
		if (nav > 0) {
			nav(x, top, nav, bottom - top);
		}
		// A page slides in a little, so that one sees that something has changed.
		float in = ui.ease("page", 1, 16);
		ui.shown = Math.min(ui.shown, 0.25f + 0.75f * in);
		int px = x + nav + 8;
		int py = top + 8 + Math.round((1 - in) * 5);
		int pw = w - nav - 16;
		int ph = bottom - top - 14;
		if (page.side == Side.PILOT) {
			pilot.draw(page, px, py, pw, ph);
		} else if (page.side == Side.BUILDER) {
			builder.draw(page, px, py, pw, ph);
		} else {
			main.draw(page, px, py, pw, ph);
		}
	}

	private record Tab(String title, String brief, Page first, int color) {
	}

	private static final List<Tab> TABS = List.of(new Tab("Home", "Home", Page.HOME, Look.PLAIN), new Tab("TaskPilot", "Pilot", Page.GATHER, Look.PILOT),
			new Tab("SchematicPilot", "Builder", Page.BUILD, Look.BUILDER), new Tab("More", "More", Page.OTHER, Look.PLAIN));

	private void head(int x, int y, int w) {
		ui.fill(x + 1, y, w - 2, 1, Look.BAR);
		ui.fill(x, y + 1, w, HEAD - 2, Look.BAR);
		ui.fill(x, y + HEAD - 1, w, 1, Look.LINE);
		boolean wide = w >= 440;
		int at = x + 4;
		for (Tab tab : TABS) {
			boolean mine = page.together().contains(tab.first()) && search.isBlank();
			boolean on = tab.first().side == null || Bots.there(tab.first().side);
			String title = wide ? tab.title() : tab.brief();
			String id = "tab:" + tab.brief();
			int tw = ui.font.width(title) + (wide ? 18 : 10);
			float glow = ui.ease(id, on && ui.over(id));
			float open = ui.ease(id + ":open", mine);
			ui.fill(at, y + 3, tw, HEAD - 4, Look.alpha(tab.color(), 0.12f * Math.max(glow, open)));
			int line = Math.round((tw - 8) * open);
			ui.fill(at + (tw - line) / 2, y + HEAD - 2, line, 2, tab.color());
			ui.centered(title, at, y + 9, tw, !on ? Look.FAINT : Look.mix(Look.mix(Look.SOFT, Look.TEXT, glow), tab.color(), open));
			ui.area(id, at, y + 1, tw, HEAD - 2, title, on ? null : tab.title() + " is not installed.", on ? () -> open(remembered(tab)) : null, null, null);
			at += tw + 1;
		}
		ui.button("close", x + w - 21, y + 5, 16, 16, "x", Look.BUTTON, true, "Close (Esc)", this::onClose);
		int room = x + w - 26 - at - 8;
		if (room >= 60) {
			int sw = Math.min(room, 130);
			searchBox = ui.field("search", x + w - 26 - sw, y + 5, sw, 16, "Search", 40);
			search = searchBox.getValue().strip();
		}
	}

	/** Back to the page of that tab that was open last. */
	private final Map<Page, Page> lately = new java.util.HashMap<>();

	private Page remembered(Tab tab) {
		return lately.getOrDefault(tab.first(), tab.first());
	}

	private void nav(int x, int y, int w, int h) {
		ui.fill(x, y, w, h, 0x33000000);
		ui.fill(x + w - 1, y, 1, h, Look.LINE);
		List<Page> pages = page.together();
		lately.put(pages.getFirst(), page);
		int color = page.side == null ? Look.PLAIN : page.side.color;
		int each = Math.min(26, (h - 6) / pages.size());
		int at = y + 5;
		for (Page one : pages) {
			String id = "nav:" + one;
			float open = ui.ease(id + ":open", one == page);
			float glow = ui.ease(id, ui.over(id));
			ui.round(x + 3, at, w - 7, each - 2, Look.alpha(Look.mix(Look.TEXT, color, open), Math.max(0.07f * glow, 0.18f * open)));
			ui.fill(x + 3, at + 3, 2, Math.round((each - 8) * open), color);
			ui.item(one.icon.getDefaultInstance(), x + (w > 40 ? 8 : (w - 17) / 2), at + (each - 18) / 2, 1);
			if (w > 40) {
				ui.text(ui.fit(one.title, w - 36), x + 28, at + (each - 10) / 2, Look.mix(Look.SOFT, Look.TEXT, Math.max(glow, open)));
			}
			ui.area(id, x + 3, at, w - 7, each - 2, one.title, w > 40 ? null : one.title, () -> open(one), null, null);
			at += each;
		}
	}

	private void banner(int x, int y, int w) {
		ui.fill(x, y, w, BANNER, 0xFF4A3A17);
		ui.fill(x, y + BANNER - 1, w, 1, 0xFF6B5421);
		float blink = 0.6f + 0.4f * (float) Math.sin(Util.getMillis() / 300.0);
		ui.fill(x + 7, y + 4, 2, 6, Look.alpha(Look.WARN, blink));
		ui.fill(x + 11, y + 4, 2, 6, Look.alpha(Look.WARN, blink));
		String text = w > 420 ? "The bot is paused while this is open, and nobody defends you." : "Bot paused, nobody defends you.";
		ui.text(ui.fit(text, w - 100), x + 18, y + 3, Look.WARN);
		ui.button("resume", x + w - 70, y + 1, 64, 12, "Carry on", 0xFF6B5421, true, "Closes the menu", this::onClose);
	}

	private void foot(int x, int y, int w) {
		ui.fill(x, y, w, 1, Look.LINE);
		ui.fill(x, y + 1, w, FOOT - 2, Look.BAR);
		ui.fill(x + 1, y + FOOT - 1, w - 2, 1, Look.BAR);
		int body = w >= 380 ? 92 : 0;
		int each = (w - 8 - body) / 2;
		int at = x + 4;
		for (Side side : Side.values()) {
			Bots.State state = Bots.state(side);
			ui.fill(at + 2, y + 8, 4, 9, state.busy() ? side.color : Look.alpha(side.color, 0.35f));
			int stop = state.busy() ? 42 : 0;
			ui.text(ui.fit(side == Side.PILOT ? "Pilot" : "Builder", 44), at + 10, y + 4, state.busy() ? Look.TEXT : Look.SOFT);
			ui.text(ui.fit(state.status(), each - 14 - stop), at + 10, y + 14, state.busy() ? Look.SOFT : Look.FAINT);
			if (state.busy()) {
				if (state.part() >= 0) {
					ui.bar(at + 52, y + 7, Math.max(10, each - 60 - stop), 3, state.part(), side.color);
				}
				ui.button("stop:" + side, at + each - 42, y + 4, 38, 17, "Stop", Look.STOP, true, "Stops it (" + key(side.stopKey) + ")", () -> stop(side));
			}
			at += each;
		}
		if (body > 0 && mc().player != null) {
			main.body(x + w - body, y + 5);
		}
	}

	/** The last thing one of the mods said since the menu was opened. */
	private void said(int x, int bottom, int w) {
		Answers.Line line = Answers.last();
		boolean fresh = line != null && line.number() > saidBefore && Util.getMillis() - line.at() < HEARD_FOR && dialog == null;
		float there = ui.ease("said", fresh);
		if (there < 0.02f || line == null) {
			return;
		}
		// In place of the status at the bottom, so that it covers no button. While a bot works its stop button stays free.
		boolean first = Bots.state(Side.PILOT).busy();
		boolean second = Bots.state(Side.BUILDER).busy();
		if (first && second) {
			return;
		}
		int left = x + (first ? w / 2 : 0);
		int tw = first || second ? w / 2 - 2 : w;
		List<String> lines = ui.wrap(line.text(), tw - 20);
		later = () -> {
			float before = ui.shown;
			ui.shown = there;
			ui.fill(left, bottom + 1, tw, FOOT - 2, 0xFF2F3A46);
			ui.fill(left, bottom + 1, 3, FOOT - 2, Look.GOOD);
			int most = Math.min(2, lines.size());
			for (int i = 0; i < most; i++) {
				ui.text(i == most - 1 && lines.size() > most ? ui.fit(lines.get(i) + "...........", tw - 20) : lines.get(i), left + 11, bottom + (most == 1 ? 9 : 4) + i * 10, Look.TEXT);
			}
			ui.shown = before;
		};
	}

	private Runnable later;

	private void dialog(int w, int h) {
		float in = ui.ease("dialog", 1, 18);
		ui.cover();
		ui.fill(0, 0, w, h, Look.alpha(0xB0080A0D, in));
		ui.area("behind", 0, 0, w, h, "", null, null, null, amount -> {
		});
		int dw = Math.min(dialog.width(), w - 8);
		int dh = Math.min(dialog.height(), h - 8);
		int x = (w - dw) / 2;
		int y = (h - dh) / 2 + Math.round((1 - in) * 6);
		ui.shown = in;
		ui.round(x - 1, y - 1, dw + 2, dh + 3, Look.EDGE);
		ui.round(x, y, dw, dh, Look.PANEL | 0xFF000000);
		ui.ring(x, y, dw, dh, Look.LINE);
		dialog.draw(x + 10, y + 10, dw - 20, dh - 20);
		ui.shown = 1;
	}

	// ---- Mouse and keys ----

	/** Takes over a text field, so that the keys go into it. */
	EditBox adopt(EditBox box, String hint, int most) {
		box.setBordered(false);
		box.setMaxLength(most);
		box.setHint(Component.literal(hint).withColor(Look.FAINT & 0xFFFFFF));
		return addWidget(box);
	}

	@Override
	public boolean mouseClicked(MouseButtonEvent event, boolean twice) {
		return event.isLeftMouse() && safely(() -> ui.press(event.x() / zoom(), event.y() / zoom()));
	}

	@Override
	public boolean mouseDragged(MouseButtonEvent event, double dx, double dy) {
		return safely(() -> ui.drag(event.x() / zoom(), event.y() / zoom()));
	}

	@Override
	public boolean mouseReleased(MouseButtonEvent event) {
		return ui.release();
	}

	@Override
	public boolean mouseScrolled(double x, double y, double across, double amount) {
		return safely(() -> ui.wheel(x / zoom(), y / zoom(), amount));
	}

	@Override
	public boolean charTyped(CharacterEvent event) {
		return getFocused() instanceof EditBox box && box.charTyped(event);
	}

	@Override
	public boolean keyPressed(KeyEvent event) {
		return safely(() -> pressed(event));
	}

	private boolean pressed(KeyEvent event) {
		if (event.isEscape()) {
			if (dialog != null) {
				answered();
			} else if (!search.isBlank()) {
				clearSearch();
				setFocused(null);
			} else {
				onClose();
			}
			return true;
		}
		if (event.isCycleFocus()) {
			ui.step(event.hasShiftDown() ? -1 : 1);
			return true;
		}
		if (getFocused() instanceof EditBox box) {
			if (event.isSelection() && event.key() != InputConstants.KEY_SPACE) {
				if (dialog != null) {
					dialog.enter();
				} else if (box == searchBox && !search.isBlank()) {
					main.firstFound();
				} else {
					setFocused(null);
				}
				return true;
			}
			// Whatever the field doesn't take must not reach the keys below, or typing a word would stop a bot.
			box.keyPressed(event);
			return true;
		}
		if (PilotMenuClient.open.matches(event)) {
			onClose();
			return true;
		}
		for (Side side : Side.values()) {
			KeyMapping stop = KeyMapping.get(side.stopKey);
			if (stop != null && stop.matches(event) && Bots.state(side).busy()) {
				stop(side);
				return true;
			}
		}
		// They are numbered in the order they have on the keyboard, with the 0 at the end.
		int digit = event.key() == InputConstants.KEY_0 ? 0 : event.key() - InputConstants.KEY_1 + 1;
		if ((event.key() == InputConstants.KEY_0 || digit >= 1 && digit <= 9) && ui.digit(digit) || event.key() == InputConstants.KEY_BACKSPACE && ui.digit(-1)) {
			return true;
		}
		if (event.isLeft() || event.isRight()) {
			if (!ui.nudge(event.isLeft() ? -1 : 1)) {
				ui.step(event.isLeft() ? -1 : 1);
			}
			return true;
		}
		if (event.isUp() || event.isDown()) {
			ui.step(event.isUp() ? -1 : 1);
			return true;
		}
		if (event.isSelection()) {
			if (!ui.enter() && dialog != null && event.key() != InputConstants.KEY_SPACE) {
				dialog.enter();
			}
			return true;
		}
		if (event.key() == InputConstants.KEY_F && event.hasControlDownWithQuirk()) {
			ui.focusField("search");
			return true;
		}
		return false;
	}

	/** What can be clicked beyond the edge of the window. There should be nothing. */
	List<String> outside() {
		return ui.hits().stream().filter(h -> !h.id().equals("behind") && (h.x() < panelX || h.y() < panelY || h.x() + h.w() > panelX + panelW || h.y() + h.h() > panelY + panelH)).map(Ui.Hit::id).toList();
	}

	/** Which key something is on, as it says in the options. */
	static String key(String name) {
		KeyMapping key = KeyMapping.get(name);
		return key == null || key.isUnbound() ? "no key" : key.getTranslatedKeyMessage().getString().toUpperCase(Locale.ROOT);
	}

	@Override
	protected void updateNarrationState(NarrationElementOutput out) {
		out.add(NarratedElementType.TITLE, getTitle());
		Ui.Hit hit = ui.current();
		if (hit != null) {
			out.add(NarratedElementType.USAGE, Component.literal(hit.label() + (hit.tip() == null ? "" : ". " + hit.tip())));
		}
	}

	ItemStack stack(Item item) {
		return item.getDefaultInstance();
	}

	/** A question with a way back. */
	static final class Confirm implements Dialog {
		interface Extra {
			void draw(int x, int y, int w, int h);
		}

		private final MenuScreen screen;
		private final String title;
		private final List<String> lines;
		private final String yes;
		private final int color;
		private final Extra extra;
		private final Runnable then;

		Confirm(MenuScreen screen, String title, List<String> lines, String yes, int color, Extra extra, Runnable then) {
			this.screen = screen;
			this.title = title;
			this.lines = lines;
			this.yes = yes;
			this.color = color;
			this.extra = extra;
			this.then = then;
		}

		private int textWidth() {
			return width() - 20 - (extra == null ? 0 : 124);
		}

		@Override
		public int width() {
			return extra == null ? 270 : 370;
		}

		@Override
		public int height() {
			int text = lines.stream().mapToInt(l -> screen.ui.wrap(l, textWidth()).size() * 10 + 5).sum();
			return 20 + 18 + Math.max(text, extra == null ? 0 : 116) + 26;
		}

		@Override
		public void draw(int x, int y, int w, int h) {
			Ui ui = screen.ui;
			ui.bold(ui.fit(title, w - 10), x, y, Look.TEXT);
			int tx = x;
			int tw = w;
			if (extra != null && w > 260) {
				extra.draw(x, y + 18, 114, 114);
				tx += 124;
				tw -= 124;
			}
			int at = y + 18;
			for (String line : lines) {
				at += ui.paragraph(line, tx, at, tw, line == lines.getFirst() ? Look.TEXT : Look.SOFT, 8) + 5;
			}
			int bw = Math.min(130, (w - 6) / 2);
			ui.button("no", x + w - 2 * bw - 6, y + h - 20, bw, 20, "Go back", Look.BUTTON, true, null, screen::answered);
			ui.button("yes", x + w - bw, y + h - 20, bw, 20, yes, color, true, null, this::enter);
		}

		@Override
		public void enter() {
			// A click that was meant for what was there before must not answer the question.
			if (Util.getMillis() - screen.dialogSince < 250) {
				return;
			}
			screen.answered();
			then.run();
		}
	}
}
