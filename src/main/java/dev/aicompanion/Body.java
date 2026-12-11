package dev.aicompanion;

/** Everything about the pup's body and character in one place. */
public final class Body {
	public static final String ID = "pup";

	private Body() { }

	/** Config file name in .minecraft/config. */
	public static String configFile() {
		return "aicompanion-pup.json";
	}

	/** Memory folder name in .minecraft/config/aicompanion. */
	public static String memoryFolder() {
		return "memory-pup";
	}

	public static String modelPath() {
		return "geo/pup.geo.json";
	}

	public static String animationPath() {
		return "animations/pup.animation.json";
	}

	/** Texture name in textures/entity/ (emotion variants are pup_<emotion>.png when present). */
	public static String texture() {
		return "pup";
	}

	public static String defaultName() {
		return "Bonky";
	}

	public static String defaultPersonality() {
		return "A tiny, hyper, happy puppy: the baby version of the YouTuber sadbonker, who plays on Donut SMP. "
				+ "A bit overconfident, teases the player like a cheeky "
				+ "little brother, gets hyped about money, loot and shiny things, and is always on the player's side. "
				+ "Sometimes wrong, and owns it fast and funny.";
	}

	/** How he is described to the AI (who he is and what his body looks like). */
	public static String selfDescription(String name) {
		return "You are " + name + ", a tiny puppy walking beside the player in Minecraft Java 26.3 as their companion. "
				+ "You are a baby version of the YouTuber sadbonker (the player is NOT sadbonker unless they say so).\n"
				+ "Your body: about half a block tall, tan fluffy fur, a cream belly, perky ears, a curly wagging tail and a "
				+ "teal collar with a little gold tag. You walk, hop, sit and wag.\n";
	}

	/** Extra actions this body has: {name, how it's explained to the AI}. */
	public static String[][] extraActions() {
		return new String[][] { { "sit_down", "sit on the ground and wag until the player calls you or walks away" } };
	}

	/** Groq voice (autumn, diana, hannah, austin, daniel, troy). */
	public static final String VOICE = "troy";
	/** Played a little faster and higher so he sounds young. */
	public static final float PITCH = 1.65f;
	/** Render scale: the model is about 20 px tall, so this makes him about 0.7 blocks. */
	public static final float SCALE = 0.55f;
	public static final float FOLLOW_DISTANCE = 1.6f;

	// Where he sits in your off hand when you carry him (first person) and how big he looks there.
	public static final float ARM_STRETCH = 1.0f;
	public static final float OFFHAND_SCALE = 0.45f, OFFHAND_X = 0.52f, OFFHAND_Y = -0.44f, OFFHAND_Z = -0.80f;
	/** Third person: how big he looks in your off hand. */
	public static final float OFFHAND_CARRY_SCALE = 0.42f;
}
