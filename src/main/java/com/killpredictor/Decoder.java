package com.killpredictor;

/** Turns whole-XP Hitpoints drops back into damage while tracking the hidden tenths. */
final class Decoder
{
	static final int ALL = 0x3FF, MAX_D = 250;
	int mask = ALL;                  // bit f set = the hidden tenths may be f
	int seq;                         // which drop the options below belong to
	final int[] optD = new int[32], optMask = new int[32];
	int optN;

	int[] decode(int delta, int mod) { return decode(delta, mod, 0); }

	/**
	 * {lowest, highest} damage that fits, or null (impossible: reset). slack = how many tenths the game may have
	 * floored away: it floors the XP of each splat, so a 3-splat scythe drop can be up to 2 tenths short.
	 */
	int[] decode(int delta, int mod, int slack)
	{
		seq++;
		optN = 0;
		int newMask = 0, lo = Integer.MAX_VALUE, hi = -1;
		for (int d = 1; d <= MAX_D; d++)
		{
			int p = Hits.tenths(d, mod);
			if (p - slack > 10 * delta + 9) break;
			int m = 0;
			for (int g = Math.max(0, p - slack); g <= p; g++)
				for (int f = 0; f < 10; f++)
					if ((mask >> f & 1) != 0 && (f + g) / 10 == delta) m |= 1 << ((f + g) % 10);
			if (m == 0) continue;
			if (optN < optD.length) { optD[optN] = d; optMask[optN] = m; optN++; }
			newMask |= m; lo = Math.min(lo, d); hi = Math.max(hi, d);
		}
		if (hi < 0) { mask = ALL; return null; }
		mask = newMask;
		return new int[]{lo, hi};
	}

	/** A splat showed the real damage of drop number s: keep only the tenths that fit it. */
	void confirm(int s, int actual)
	{
		if (s != seq) return;
		for (int i = 0; i < optN; i++)
			if (optD[i] == actual) { mask = optMask[i]; return; }
	}

	void reset() { mask = ALL; seq++; optN = 0; }
}
