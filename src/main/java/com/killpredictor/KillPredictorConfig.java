package com.killpredictor;

import java.awt.Color;
import net.runelite.client.config.Alpha;
import net.runelite.client.config.Config;
import net.runelite.client.config.ConfigGroup;
import net.runelite.client.config.ConfigItem;
import net.runelite.client.config.ConfigSection;
import net.runelite.client.config.Range;

/**
 * The settings panel. Saved keys keep their first names (deadColour, highlightColour, ...) so saved values carry over;
 * only the names shown follow RuneLite's "color" spelling.
 */
@ConfigGroup(KillPredictorPlugin.GROUP)
public interface KillPredictorConfig extends Config
{
	@ConfigSection(name = "HP text", description = "The HP shown above a monster you hit.", position = 0)
	String hpSection = "hpSection";
	@ConfigSection(name = "Dead marker", description = "How a predicted kill is shown.", position = 10)
	String deadSection = "deadSection";
	@ConfigSection(name = "Where it works", description = "Where kills are predicted.", position = 20, closedByDefault = true)
	String whereSection = "whereSection";
	@ConfigSection(name = "Learning", description = "What the plugin learns from your hits.", position = 30, closedByDefault = true)
	String learnSection = "learnSection";
	@ConfigSection(name = "Troubleshooting", description = "Help for tracing a wrong mark.", position = 40, closedByDefault = true)
	String troubleSection = "troubleSection";
	@ConfigSection(name = "Party", description = "Sharing predicted hits with a RuneLite party.", position = 25, closedByDefault = true)
	String partySection = "partySection";

	enum HpText
	{
		OFF("Off"), NUMBER("Number"), PERCENT("Percent"), BOTH("Number and percent");
		private final String n;
		HpText(String n) { this.n = n; }
		@Override public String toString() { return n; }
	}

	enum TextFont
	{
		DEFAULT("RuneLite default"), SMALL("Small"), BOLD("Bold");
		private final String n;
		TextFont(String n) { this.n = n; }
		@Override public String toString() { return n; }
	}

	enum DeadStyle
	{
		OUTLINE("Highlight"), TEXT("Text"), BOTH("Highlight and text");   // OUTLINE keeps its name for saved settings
		private final String n;
		DeadStyle(String n) { this.n = n; }
		@Override public String toString() { return n; }
	}

	/** How sure a DEAD mark on a monster that regains HP must be (Brain.healMode). */
	enum HealMarks
	{
		SAFEST("Safest"), BALANCED("Balanced"), FAST("Fast");
		private final String n;
		HealMarks(String n) { this.n = n; }
		@Override public String toString() { return n; }
	}

	@ConfigItem(keyName = "hpText", name = "Show HP", position = 1, section = hpSection,
		description = "An estimate of the monster's HP, read from the Hitpoints XP your hits already gave, above its head.")
	default HpText hpText() { return HpText.NUMBER; }

	@ConfigItem(keyName = "font", name = "Font", position = 2, section = hpSection,
		description = "Font of the text above the monster.")
	default TextFont font() { return TextFont.DEFAULT; }

	@Range(min = 0, max = 100)
	@ConfigItem(keyName = "textHeight", name = "Text height", position = 3, section = hpSection,
		description = "How far above the monster the text sits. Raise it if it overlaps another plugin.")
	default int textHeight() { return 40; }

	@ConfigItem(keyName = "hpColor", name = "HP color", position = 4, section = hpSection,
		description = "Text color when no hit of yours is in the air.")
	default Color hpColor() { return Color.WHITE; }

	@ConfigItem(keyName = "pendingColor", name = "Pending color", position = 5, section = hpSection,
		description = "Text color while a hit of yours has not landed.")
	default Color pendingColor() { return Color.YELLOW; }

	@ConfigItem(keyName = "showProgress", name = "Show calibration progress", position = 6, section = hpSection,
		description = "While a monster type is being checked, show the word calibrating after the HP. ? means a hit did not match and the type is being re-checked.")
	default boolean showProgress() { return true; }

	@ConfigItem(keyName = "markDead", name = "Mark predicted kills", position = 11, section = deadSection,
		description = "Mark a monster when the XP already received estimates that your hits have killed it. An estimate: see the level below.")
	default boolean markDead() { return true; }

	@ConfigItem(keyName = "healMarks", name = "Kill marks on healing monsters", position = 12, section = deadSection,
		description = "Safest: only kills certain under the plugin's stated assumptions (see README), very rare; Balanced: also uses rules learned for that"
			+ " monster type, measured in simulation and rarely wrong; Fast: ignores healing it has not seen, measured wrong"
			+ " about 1-2 times in 100 fights on monsters that heal.")
	default HealMarks healMarks() { return HealMarks.BALANCED; }

	@ConfigItem(keyName = "deadStyle", name = "Marker style", position = 13, section = deadSection,
		description = "How a predicted kill is shown.")
	default DeadStyle deadStyle() { return DeadStyle.BOTH; }

	@Alpha
	@ConfigItem(keyName = "highlightColour", name = "Highlight color", position = 14, section = deadSection,
		description = "Fill drawn over a predicted kill.")
	default Color highlightColour() { return new Color(0x62, 0xAE, 0xFD, 0x40); }

	@Range(min = 0, max = 4)
	@ConfigItem(keyName = "outlineWidth", name = "Outline width", position = 15, section = deadSection,
		description = "Outline around a predicted kill. 0 turns it off.")
	default int outlineWidth() { return 2; }

	@ConfigItem(keyName = "deadColour", name = "Dead text color", position = 16, section = deadSection,
		description = "Color of the DEAD text.")
	default Color deadColour() { return Color.WHITE; }

	@ConfigItem(keyName = "flashDead", name = "Flash", position = 17, section = deadSection,
		description = "Pulse the marker about 2.5 times a second.")
	default boolean flashDead() { return false; }

	@Range(min = 0, max = 30)
	@ConfigItem(keyName = "markFade", name = "Marker fade", position = 18, section = deadSection,
		description = "Fade the marker out evenly over this many seconds after the kill is marked. 0 keeps it until the monster dies.")
	default int markFade() { return 0; }

	@ConfigItem(keyName = "menuTint", name = "Tint menu name", position = 19, section = deadSection,
		description = "Show a marked monster's name in the right-click menu in the Dead text color; no option is moved or removed.")
	default boolean menuTint() { return false; }

	@ConfigItem(keyName = "inRaids", name = "Predict inside raids", position = 21, section = whereSection,
		description = "On: the HP estimate also shows in Chambers, Theatre and Tombs. Detected raids never get DEAD or party marks.")
	default boolean inRaids() { return false; }

	@ConfigItem(keyName = "partyShare", name = "Share hits with party", position = 26, section = partySection,
		description = "In a RuneLite party, send your predicted hits to members who also run Kill Predictor and read theirs.")
	default boolean partyShare() { return false; }

	@ConfigItem(keyName = "partyMarks", name = "Show party kill marks (experimental)", position = 27, section = partySection,
		description = "Also mark estimated kills that count your party's shared hits (never at Safest or in raids). Off: only written to the detail log.")
	default boolean partyMarks() { return false; }

	@ConfigItem(keyName = "learnBonus", name = "Learn unlisted monsters", position = 31, section = learnSection,
		description = "Work out the XP bonus of monsters missing from the built-in table from your real hits.")
	default boolean learnBonus() { return true; }

	@ConfigItem(keyName = "shiftForget", name = "Shift right-click Forget", position = 32, section = learnSection,
		description = "Hold Shift and right-click a monster to forget what was learned about its type.")
	default boolean shiftForget() { return true; }

	@ConfigItem(keyName = "forgetAll", name = "Reset learned data", position = 33, section = learnSection,
		warning = "Forget what Kill Predictor has checked and learned for every monster type? DEAD marks then start over:"
			+ " each type needs its checking hits again.",
		description = "Forget the checks and learned bonuses of every monster type. Unticks itself.")
	default boolean forgetAll() { return false; }

	@ConfigItem(keyName = "detailLog", name = "Detail log", position = 41, section = troubleSection,
		description = "Write every XP drop, hit and check to the client log, to trace a ? or a wrong mark.")
	default boolean detailLog() { return false; }
}
