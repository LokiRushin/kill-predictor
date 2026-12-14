package com.killpredictor;

import java.util.HashMap;
import java.util.Map;
import net.runelite.api.HitsplatID;

/** XP and health-bar arithmetic, and which hitsplats are damage. */
final class Hits
{
	private Hits() { }

	/** Hitpoints XP in tenths for d damage with bonus mod (thousandths, 1000 = none). */
	static int tenths(int d, int mod)
	{
		return (int) ((long) d * 40 * mod / 3000);
	}

	/** RuneLite's opponent-info bounds: {min, max} HP that fit the health bar, or null. */
	static int[] barBounds(int maxHp, int ratio, int scale)
	{
		if (ratio < 0 || scale <= 0) return null;
		if (ratio == 0) return new int[]{0, 0};
		if (maxHp <= 0 || ratio > scale) return null;          // review #4 (2026-12-13): validated, long arithmetic
		long min = 1, max;
		if (scale > 1)
		{
			if (ratio > 1) min = ((long) maxHp * (ratio - 1) + scale - 2) / (scale - 1);
			max = ((long) maxHp * ratio - 1) / (scale - 1);
			if (max > maxHp) max = maxHp;
		}
		else max = maxHp;
		if (min < 1 || max < min) return null;
		return new int[]{(int) min, (int) max};
	}

	static boolean isDamage(int type)
	{
		switch (type)
		{
			case HitsplatID.DAMAGE_ME: case HitsplatID.DAMAGE_OTHER: case HitsplatID.DAMAGE_ME_CYAN: case HitsplatID.DAMAGE_OTHER_CYAN:
			case HitsplatID.DAMAGE_ME_ORANGE: case HitsplatID.DAMAGE_OTHER_ORANGE: case HitsplatID.DAMAGE_ME_YELLOW:
			case HitsplatID.DAMAGE_OTHER_YELLOW: case HitsplatID.DAMAGE_ME_WHITE: case HitsplatID.DAMAGE_OTHER_WHITE:
			case HitsplatID.DAMAGE_MAX_ME: case HitsplatID.DAMAGE_MAX_ME_CYAN: case HitsplatID.DAMAGE_MAX_ME_ORANGE:
			case HitsplatID.DAMAGE_MAX_ME_YELLOW: case HitsplatID.DAMAGE_MAX_ME_WHITE:
			case HitsplatID.DISEASE: case HitsplatID.VENOM: case HitsplatID.POISON: case HitsplatID.BLEED:
			case HitsplatID.DOOM: case HitsplatID.BURN:
				return true;
			default:
				return false;
		}
	}

	/** A direct hit by me (red/max-hit splat). Poison and the like never carry XP, so they never match a hit. */
	static boolean isMyHitType(int type)
	{
		return type == HitsplatID.DAMAGE_ME || type == HitsplatID.DAMAGE_ME_CYAN || type == HitsplatID.DAMAGE_ME_ORANGE
				|| type == HitsplatID.DAMAGE_ME_YELLOW || type == HitsplatID.DAMAGE_ME_WHITE
				|| type >= HitsplatID.DAMAGE_MAX_ME && type <= HitsplatID.DAMAGE_MAX_ME_WHITE;
	}

	static Map<Integer, Integer> parse(String s)
	{
		Map<Integer, Integer> out = new HashMap<>();
		for (String e : s.split(";"))
		{
			int i = e.indexOf('=');
			try { if (i > 0) out.put(Integer.parseInt(e.substring(0, i).trim()), Integer.parseInt(e.substring(i + 1).trim())); }
			catch (NumberFormatException ignored) { }
		}
		return out;
	}
}
