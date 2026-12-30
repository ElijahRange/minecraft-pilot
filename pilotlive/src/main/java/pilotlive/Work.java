package pilotlive;

import java.util.Map;

import net.minecraft.client.Minecraft;

/**
 * The part of a mod that can be replaced. What goes from one version to the next is a class of Java or of the game, never one of the
 * mod's own: the other version has different ones of the same name.
 */
public interface Work {
	/** Registers with the host what a mod otherwise registers with the game. Runs beside the old version, so nothing else may happen here. */
	void begin(Host host);

	/** Whether it could be replaced in this moment without leaving anything half done. */
	boolean calm(Minecraft mc);

	/** Lets go of everything and says what is to go on. "busy" is true when a job is. */
	Map<String, Object> handOver(Minecraft mc);

	/** Goes on with that. Also called on an old version that comes back, which has to forget what has changed meanwhile. Throws if it can't. */
	void takeOver(Minecraft mc, Map<String, Object> job);

	/** Ends its threads. It is never used again. */
	void end();
}
