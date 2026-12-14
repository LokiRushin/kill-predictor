package com.killpredictor;

import java.util.Arrays;

/**
 * Finds an unknown XP bonus (1.000..2.000 in 0.025 steps) from (XP drop, real damage) pairs. Votes instead of
 * intersecting, so the odd sample spoiled by a thrall or recoil splat cannot push it to a bonus below the truth
 * (a lower bonus would read hits as bigger than they are). Picks the HIGHEST bonus that fits nearly every sample.
 */
final class Learner
{
	static final int N = 41, MIN_SAMPLES = 10, MAX_SAMPLES = 80, FIT_PCT = 80;
	final int[] fits = new int[N];
	int samples;

	static int mod(int i) { return 1000 + 25 * i; }

	/** Returns the learned bonus, or 0 while still unsure. */
	int add(int delta, int actual)
	{
		samples++;
		for (int i = 0; i < N; i++)
		{
			int p = Hits.tenths(actual, mod(i));
			if (p >= 10 * delta - 9 && p <= 10 * delta + 9) fits[i]++;   // any hidden tenth 0..9
		}
		if (samples < MIN_SAMPLES) return 0;
		int bestFit = 0;
		for (int i = 0; i < N; i++) bestFit = Math.max(bestFit, fits[i]);
		for (int i = N - 1; i >= 0; i--)
			if (fits[i] * 100 >= FIT_PCT * samples && fits[i] * 100 >= 95 * bestFit) return mod(i);
		if (samples >= MAX_SAMPLES) { Arrays.fill(fits, 0); samples = 0; }
		return 0;
	}
}
