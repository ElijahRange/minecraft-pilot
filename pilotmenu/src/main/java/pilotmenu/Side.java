package pilotmenu;

/** The two mods. */
enum Side {
	PILOT("pilot", "taskpilot", "TaskPilot", "[TaskPilot] ", "key.taskpilot.stop", Look.PILOT),
	BUILDER("builder", "schematicpilot", "SchematicPilot", "[SchematicPilot] ", "key.schematicpilot.stop", Look.BUILDER);

	final String command;
	/** Of the mod, and of its package. */
	final String id;
	final String title;
	/** What its lines in the chat begin with. */
	final String mark;
	final String stopKey;
	final int color;

	Side(String command, String id, String title, String mark, String stopKey, int color) {
		this.command = command;
		this.id = id;
		this.title = title;
		this.mark = mark;
		this.stopKey = stopKey;
		this.color = color;
	}

	Side other() {
		return this == PILOT ? BUILDER : PILOT;
	}
}