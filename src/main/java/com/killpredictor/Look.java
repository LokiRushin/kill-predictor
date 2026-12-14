package com.killpredictor;

import java.awt.Color;
import java.awt.Font;
import net.runelite.client.ui.FontManager;

/**
 * What one frame draws, from the settings alone (tests check it without a client). Built when a setting changes
 * (the overlay caches it); the flash pulse is computed from the cached values (at), never from the config.
 */
final class Look
{
	Font font;                         // null: RuneLite's own overlay font (not set)
	int height;
	Color hp, pending, fill, outline, dead;
	float stroke;
	boolean drawFill, drawText;
	// what the flash pulse is computed from (cached with the rest, so a pulsing frame reads no setting)
	boolean flash, textOnly;
	Color baseFill, baseDead;

	static final long FLASH_MS = 400;

	static Look of(KillPredictorConfig c, long millis)
	{
		Look l = new Look();
		KillPredictorConfig.TextFont f = c.font();
		l.font = f == KillPredictorConfig.TextFont.BOLD ? FontManager.getRunescapeBoldFont()
			: f == KillPredictorConfig.TextFont.SMALL ? FontManager.getRunescapeSmallFont() : null;
		l.height = Math.max(0, Math.min(100, c.textHeight()));
		l.hp = c.hpColor();
		l.pending = c.pendingColor();
		KillPredictorConfig.DeadStyle st = c.deadStyle();
		l.drawFill = st != KillPredictorConfig.DeadStyle.TEXT;
		l.drawText = st != KillPredictorConfig.DeadStyle.OUTLINE;
		Color hl = c.highlightColour(), dc = c.deadColour();
		l.flash = c.flashDead(); l.textOnly = st == KillPredictorConfig.DeadStyle.TEXT; l.baseFill = hl; l.baseDead = dc;
		l.stroke = Math.max(0, Math.min(4, c.outlineWidth()));
		double ol = 1;                     // outline strength (pulses with the flash, never below 35%)
		if (c.flashDead())
		{
			// Smooth pulse, ~2.5 a second (kept under 3 a second, the usual flashing-light comfort limit).
			// The highlight swings from clear to strong; DEAD text shown alone dips but stays readable.
			double p = 0.5 - 0.5 * Math.cos(2 * Math.PI * (millis % FLASH_MS) / FLASH_MS);
			int peak = Math.min(0xC0, Math.max(0xA0, hl.getAlpha() * 3));
			hl = new Color(hl.getRed(), hl.getGreen(), hl.getBlue(), (int) Math.round(peak * p));
			if (st == KillPredictorConfig.DeadStyle.TEXT)
				dc = new Color(dc.getRed(), dc.getGreen(), dc.getBlue(), (int) Math.round(dc.getAlpha() * (0.35 + 0.65 * p)));
			ol = 0.35 + 0.65 * p;
		}
		l.fill = hl;
		Color base = c.highlightColour();
		l.outline = new Color(base.getRed(), base.getGreen(), base.getBlue(), (int) Math.round(255 * ol));
		l.dead = dc;
		return l;
	}

	/** This look at a moment of the flash pulse (the same colours as of(config, millis)), from cached values only. */
	Look at(long millis)
	{
		if (!flash) return this;
		Look l = new Look();
		l.font = font; l.height = height; l.hp = hp; l.pending = pending; l.stroke = stroke; l.drawFill = drawFill; l.drawText = drawText;
		l.flash = flash; l.textOnly = textOnly; l.baseFill = baseFill; l.baseDead = baseDead;
		double p = 0.5 - 0.5 * Math.cos(2 * Math.PI * (millis % FLASH_MS) / FLASH_MS);
		int peak = Math.min(0xC0, Math.max(0xA0, baseFill.getAlpha() * 3));
		l.fill = new Color(baseFill.getRed(), baseFill.getGreen(), baseFill.getBlue(), (int) Math.round(peak * p));
		l.dead = textOnly ? new Color(baseDead.getRed(), baseDead.getGreen(), baseDead.getBlue(), (int) Math.round(baseDead.getAlpha() * (0.35 + 0.65 * p))) : baseDead;
		l.outline = new Color(baseFill.getRed(), baseFill.getGreen(), baseFill.getBlue(), (int) Math.round(255 * (0.35 + 0.65 * p)));
		return l;
	}
}
