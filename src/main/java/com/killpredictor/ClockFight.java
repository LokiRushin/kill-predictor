package com.killpredictor;

import java.util.Arrays;

/** HealClock mode: one monster's fight as the clocks see it (its damage splats, its bar bounds) and its would-marks. */
final class ClockFight
{
	int spawn = Integer.MIN_VALUE;
	int n, no;
	int[] dt = new int[16], da = new int[16];
	int[] ot = new int[16], ok = new int[16], olo = new int[16], ohi = new int[16];
	int barFrom = -1, barTo, barLo, barHi, tempObs = -1;
	int prevRatio = -2;                                    // regen2: the last bar seen (live-bar detection, HealClock.bar)
	boolean liveBars;                                      // (item 10): this monster's bar moved with no splat
	final ClockMark[] marks = new ClockMark[HealClock.NR];
	HealClock.Chain chain;                                    // carry: this life's place in its index's chain (null: none)
	long key = Long.MIN_VALUE;
	int[] cur, hpNow;

	void addDmg(int t, int a)
	{
		if (n == dt.length) { dt = Arrays.copyOf(dt, 2 * n); da = Arrays.copyOf(da, 2 * n); }
		dt[n] = t; da[n++] = a;
		closeBar();
	}

	int splatsAt(int t)
	{
		int s = 0;
		for (int i = 0; i < n; i++) if (dt[i] == t) s++;
		return s;
	}

	int dmgAt(int t)
	{
		int s = 0;
		for (int i = 0; i < n; i++) if (dt[i] == t) s += da[i];
		return s;
	}

	boolean dmgBetween(int a, int b)
	{
		for (int i = 0; i < n; i++) if (dt[i] > a && dt[i] < b) return true;
		return false;
	}

	int lastTick()
	{
		int t = n > 0 ? dt[n - 1] : 0;
		for (int i = 0; i < no; i++) t = Math.max(t, ot[i]);
		return t;
	}

	/** Observations stay sorted by tick (LAND before END in a tick): a kill's decision tick may come late. */
	void addObs(int t, int kind, int lo, int hi)
	{
		if (no == ot.length) { ot = Arrays.copyOf(ot, 2 * no); ok = Arrays.copyOf(ok, 2 * no); olo = Arrays.copyOf(olo, 2 * no); ohi = Arrays.copyOf(ohi, 2 * no); }
		int i = no++;
		while (i > 0 && (ot[i - 1] > t || ot[i - 1] == t && ok[i - 1] > kind))
		{
			ot[i] = ot[i - 1]; ok[i] = ok[i - 1]; olo[i] = olo[i - 1]; ohi[i] = ohi[i - 1];
			i--;
		}
		ot[i] = t; ok[i] = kind; olo[i] = lo; ohi[i] = hi;
	}

	/** Bar bounds come as runs of equal bounds; the HP only rises inside a run, so its two ends say it all. */
	void addBar(int t, int lo, int hi)
	{
		if (barFrom >= 0 && lo == barLo && hi == barHi && t == barTo + 1) { barTo = t; return; }
		closeBar();
		barFrom = t; barTo = t; barLo = lo; barHi = hi;
	}

	void closeBar()
	{
		if (barFrom < 0) return;
		addObs(barFrom, HealClock.END, barLo, barHi);
		if (barTo != barFrom) addObs(barTo, HealClock.END, barLo, barHi);
		barFrom = -1;
	}

	/** For an evaluation mid-run: the open run counts too, then it is taken back out. */
	void closeBarTemp()
	{
		tempObs = no;
		if (barFrom < 0) return;
		int f = barFrom;
		closeBar();
		barFrom = f;
	}

	void reopenBar()
	{
		if (tempObs < 0) return;
		// the run's observations were the newest ticks, so they are the last entries
		no = tempObs;
		tempObs = -1;
	}
}
