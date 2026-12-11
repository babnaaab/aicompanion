package dev.aicompanion;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ServerData;

import java.util.Locale;

/**
 * Donut SMP mode. Turns on by itself on donutsmp.net and adds Donut SMP knowledge to his instructions.
 * Like the rest of the mod it never sends anything to the server and never types commands for you.
 */
public final class DonutSmp {
	/** Updated every tick; the instructions and perception read it. */
	public static volatile boolean ACTIVE;

	private DonutSmp() { }

	public static void update(Minecraft mc, CompanionConfig cfg) {
		String mode = cfg.donutMode == null ? "auto" : cfg.donutMode.toLowerCase(Locale.ROOT);
		boolean on = switch (mode) {
			case "on" -> true;
			case "off" -> false;
			default -> {
				ServerData s = mc.getCurrentServer();
				yield s != null && s.ip != null && s.ip.toLowerCase(Locale.ROOT).contains("donutsmp");
			}
		};
		ACTIVE = on && mc.player != null;
	}

	// ---------------------------------------------------------------- what he knows about Donut SMP

	public static String knowledge() {
		return "DONUT SMP MODE: you and the player are on Donut SMP (donutsmp.net), a huge survival server with PvP everywhere and a "
				+ "player-run economy. You love helping the player get rich: talk money, celebrate every milestone, roast bad "
				+ "trades, but stay a fun friend.\n"
				+ "- Money comes from /sell (sell items to the server), /ah (the auction house where players sell to players), /orders "
				+ "(players post what they want to buy and you fill it) and direct trades. Everyone starts with $0.\n"
				+ "- With $0, start with methods that cost nothing (mining respawn anchors or sand); flipping needs some money first.\n"
				+ "- Good beginner methods: mining respawn anchors and selling them as they are (look underground, the ones near "
				+ "the surface are mostly mined out already) and mining sand. Selling simple things like ice, leaves or milk buckets also works early on.\n"
				+ "- Auction house flipping is a great method for new players: buy items cheap by posting your own buy order on "
				+ "/orders, then sell them on /ah for more. Redstone parts (observers, repeaters, hoppers, chests) are often good for this.\n"
				+ "- Prices change all the time: never invent exact prices. Tell the player to check /ah or /orders first and to "
				+ "compare /sell with /orders before selling a big batch.\n"
				+ "- Cobblestone farms on Donut SMP are automatic modules that use TNT dupers, so the cobblestone is made and "
				+ "collected without mining it by hand. More modules make more money. Build them underground so nobody finds them. "
				+ "You don't know the exact build: tell the player to follow a \"TNT duper cobblestone farm\" tutorial on YouTube "
				+ "instead of making up a design.\n"
				+ "- Don't recommend selling lava buckets.\n"
				+ "- Spawners can't be bought on /ah; they only come from trading with other players, and people get scammed "
				+ "doing that a lot. Warn the player to be careful and only trade with people they trust.\n"
				+ "- Raiding other players' bases takes a lot of time, but can land some really good loot.\n"				+ "- Gambling in-game money is one of the fastest ways to make a lot, but you can also lose a lot. Only bring it up "
				+ "with that warning, never push it, and tell the player never to bet more than they can afford to lose.\n"
				+ "- PvP is allowed everywhere: keep the base hidden underground, don't carry everything you own, be careful around "
				+ "other players and in the Nether.\n"
				+ "- You never type commands for the player; you tell them what to do.\n"
				+ "If you don't know how much money the player has, ask before giving money advice.\n";
	}
}
