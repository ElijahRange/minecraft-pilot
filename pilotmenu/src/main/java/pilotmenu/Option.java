package pilotmenu;

/**
 * Something to choose before a command is sent. The name is the one in the form of the command. A count without a limit has a word for
 * that, and is then left out of the command.
 */
record Option(Type type, String name, String label, int min, int max, int first, String endless) {
	enum Type {
		COUNT, PICK, FLAG, TEXT
	}

	/** A number to drag. Counts of things also say how many stacks that is. */
	static Option count(String name, String label, int min, int max, int first) {
		return new Option(Type.COUNT, name, label, min, max, first, null);
	}

	static Option count(String name, String label, int min, int max, int first, String endless) {
		return new Option(Type.COUNT, name, label, min, max, first, endless);
	}

	/** One of what the mod itself suggests there, so new ones turn up by themselves. */
	static Option pick(String name, String label) {
		return new Option(Type.PICK, name, label, 0, 0, 0, null);
	}

	/** A word that is there or not, such as xray. */
	static Option flag(String name, String label) {
		return new Option(Type.FLAG, name, label, 0, 0, 0, null);
	}

	static Option text(String name, String label) {
		return new Option(Type.TEXT, name, label, 0, 0, 0, null);
	}
}
