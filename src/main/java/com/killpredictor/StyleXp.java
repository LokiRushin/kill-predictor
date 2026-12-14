package com.killpredictor;

/**
 * (features, item 1): a second reading of the same hit from the attack's own combat-skill XP. Each skill
 * keeps hidden tenths of its own, so a skill that earned t tenths shows t/10 or t/10 + 1 whole XP; a melee or ranged
 * hit earns 4 XP per damage in one skill (steps far wider than the Hitpoints tenths blur), so this reading is often
 * exact where the Hitpoints reading is a range. Rates in tenths per damage, times the monster's XP bonus, one floor
 * per skill (priorart2/FINDINGS.md; "real" = seen in the owner's logs, "wiki" = the OSRS Wiki only):
 *   one skill (accurate / aggressive / defensive melee, accurate / rapid ranged) 40, real;
 *   controlled 40/3 each in Attack, Strength and Defence, wiki; longrange 20 + 20 in Ranged and Defence, wiki;
 *   powered staff accurate 20 Magic, real; powered staff defensive 40/3 Magic + 10 Defence, real (75 hits);
 *   defensive casting 10 Defence (Magic adds the spell's own XP, never read), wiki; salamanders (Scorch 40
 *   Strength, Flare 40 Ranged, Blaze 20 Magic), wiki.
 * Gates, all required (else no reading: the Hitpoints reading alone, as before): the skills that moved this tick are
 * exactly the split of the style the style varp shows (checked per skill: a thrall cast's Magic or a cannon's Ranged
 * outside the split blocks it), each skill fits some damage on its own and they share one; exactly one Hitpoints
 * drop that tick; no cannon set up when Ranged is read; Magic only for the listed powered staves and salamanders, and
 * only with an XP bonus of at most 1.5; no skill at or crossing 200M; not a multi-hit weapon (several splats). The
 * plugin's other silences (specials, area attacks, thralls, league / Deadman / tournament worlds) come first. The
 * Brain intersects it with the Hitpoints reading (see Brain.second). Kill Shot (2hBuilds, BSD-2) reads the combat
 * XP too; its summed test and Magic rules were not taken (it reads no Magic with Defence: the owner's main style).
 */
final class StyleXp
{
	static final int ATT = 0, STR = 1, DEF = 2, RNG = 3, MAG = 4, MAX_MAGIC_BONUS = 1500;
	static final String[] NAMES = {"Att", "Str", "Def", "Ran", "Mag"};
	// listed powered staves (charged and uncharged ids, runelite-api gameval ItemID): tridents of the seas / swamp
	// (and (e)), Sanguinesti staff (and holy), Tumeken's shadow, Warped sceptre, Eye of ayak. Not listed (unresolved,
	// so Magic stays unread): Thammaron's / Accursed sceptre, bone / starter staves, Dawnbringer, Gauntlet staves.
	static final int[] POWERED_STAVES = {11905, 11907, 11908, 12899, 12900, 22288, 22290, 22292, 22294, 22323, 22481, 25731, 25733,
		27275, 27277, 28585, 28583, 31113, 31115};
	// salamanders and the swamp lizard (Tecu / mountain salamander 28834 unresolved: not listed)
	static final int[] SALAMANDERS = {10146, 10147, 10148, 10149};

	/** One attack style's XP: the skills that move and, per read skill, tenths per damage = num / den (times the bonus). */
	enum Split
	{
		ACCURATE(false, new int[]{ATT}, new int[][]{{ATT, 40, 1}}),
		AGGRESSIVE(false, new int[]{STR}, new int[][]{{STR, 40, 1}}),
		DEFENSIVE(false, new int[]{DEF}, new int[][]{{DEF, 40, 1}}),
		CONTROLLED(true, new int[]{ATT, STR, DEF}, new int[][]{{ATT, 40, 3}, {STR, 40, 3}, {DEF, 40, 3}}),
		RANGING(false, new int[]{RNG}, new int[][]{{RNG, 40, 1}}),
		LONGRANGE(true, new int[]{RNG, DEF}, new int[][]{{RNG, 20, 1}, {DEF, 20, 1}}),
		STAFF(false, new int[]{MAG}, new int[][]{{MAG, 20, 1}}),
		STAFF_DEF(false, new int[]{MAG, DEF}, new int[][]{{MAG, 40, 3}, {DEF, 10, 1}}),
		DEFCAST(true, new int[]{MAG, DEF}, new int[][]{{DEF, 10, 1}}),
		SCORCH(true, new int[]{STR}, new int[][]{{STR, 40, 1}}),
		FLARE(true, new int[]{RNG}, new int[][]{{RNG, 40, 1}}),
		BLAZE(true, new int[]{MAG}, new int[][]{{MAG, 20, 1}});

		final boolean wiki; final int[] moved; final int[][] reads;
		Split(boolean wiki, int[] moved, int[][] reads) { this.wiki = wiki; this.moved = moved; this.reads = reads; }

		boolean readsMagic() { for (int[] r : reads) if (r[0] == MAG) return true; return false; }
		boolean reads(int skill) { for (int[] r : reads) if (r[0] == skill) return true; return false; }
		boolean moves(int skill) { for (int s : moved) if (s == skill) return true; return false; }
	}

	/**
	 * The split of the style in use. styleIdx: the style varp (VarPlayerID.COM_MODE; 4 = autocast); name: the cache's
	 * name of that style slot for this weapon type (RuneLite's Attack Styles plugin reads it the same way: enum 3908,
	 * struct param 1407), null when unknown; defCast: defensive autocast (VarbitID.AUTOCAST_DEFMODE). Listed staves and
	 * salamanders go by item id and slot (their cache names do not tell their XP). null = no reading.
	 */
	static Split split(int weapon, int styleIdx, String name, boolean defCast)
	{
		if (in(POWERED_STAVES, weapon)) return styleIdx == 0 || styleIdx == 1 ? Split.STAFF : styleIdx == 3 ? Split.STAFF_DEF : null;
		if (in(SALAMANDERS, weapon)) return styleIdx == 0 ? Split.SCORCH : styleIdx == 1 ? Split.FLARE : styleIdx == 2 ? Split.BLAZE : null;
		if (weapon == 28834) return null;                              // Tecu (mountain) salamander: its rates are not known
		if (styleIdx == 4) return defCast ? Split.DEFCAST : null;      // a spell's own XP: Magic is never read
		if (name == null) return null;
		switch (name.trim().toUpperCase())
		{
			case "ACCURATE": return Split.ACCURATE;
			case "AGGRESSIVE": return Split.AGGRESSIVE;
			case "DEFENSIVE": return Split.DEFENSIVE;
			case "CONTROLLED": return Split.CONTROLLED;
			case "RANGING": return Split.RANGING;
			case "LONGRANGE": return Split.LONGRANGE;
			default: return null;                                      // casting, other, unknown
		}
	}

	private static boolean in(int[] ids, int id)
	{
		for (int x : ids) if (x == id) return true;
		return false;
	}

	/** Tenths a skill earns for d damage at num/den tenths per damage and bonus mod (one floor). */
	static int tenthsOf(int d, int num, int den, int mod)
	{
		return (int) ((long) d * num * mod / (den * 1000L));
	}

	/** Can a skill that earned t tenths show delta whole XP (its own hidden tenths 0..9)? */
	static boolean fits(int delta, int t)
	{
		return delta == t / 10 || t % 10 != 0 && delta == t / 10 + 1;
	}

	/** What the plugin saw this tick, for one Hitpoints drop (the Brain adds the bonus: Brain.nextSec). */
	static final class Input
	{
		final int[] deltas; final Split split; final boolean cannon, maxed, multiHit; final int hpDrops;
		Input(int[] deltas, Split split, boolean cannon, int hpDrops, boolean maxed, boolean multiHit)
		{
			this.deltas = deltas; this.split = split; this.cannon = cannon; this.hpDrops = hpDrops; this.maxed = maxed; this.multiHit = multiHit;
		}
	}

	/** The reading: ok[d] = d damage fits every read skill (null = no reading, why says which gate). */
	static final class Reading
	{
		boolean[] ok; int lo = Integer.MAX_VALUE, hi = -1, n; boolean wiki; String why; Split split;
		boolean allows(int d) { return ok != null && d >= 0 && d < ok.length && ok[d]; }
	}

	static Reading read(Input in, int mod)
	{
		Reading r = new Reading();
		r.split = in.split;
		r.why = gate(in, mod);
		if (r.why != null) return r;
		r.wiki = in.split.wiki;
		boolean[] ok = new boolean[Decoder.MAX_D + 1];
		for (int d = 1; d <= Decoder.MAX_D; d++)
		{
			boolean all = true;
			for (int[] rd : in.split.reads) if (!fits(in.deltas[rd[0]], tenthsOf(d, rd[1], rd[2], mod))) { all = false; break; }
			if (!all) continue;
			ok[d] = true; r.n++; r.lo = Math.min(r.lo, d); r.hi = Math.max(r.hi, d);
		}
		if (r.n == 0) { r.why = "nofit"; return r; }
		r.ok = ok;
		return r;
	}

	/** null = every gate passed (see the class comment), else the first that did not. */
	static String gate(Input in, int mod)
	{
		Split s = in.split;
		if (s == null) return "style";
		if (in.multiHit) return "multi";
		if (in.hpDrops != 1) return "drops";
		if (in.maxed) return "200m";
		if (in.deltas == null || in.deltas.length != 5) return "none";
		for (int k = 0; k < 5; k++) if ((in.deltas[k] > 0) != s.moves(k)) return "split";
		if (s.reads(RNG) && in.cannon) return "cannon";
		if (s.readsMagic() && mod > MAX_MAGIC_BONUS) return "bonus";
		return null;
	}
}
