package com.killpredictor;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.EnumSet;
import java.util.HashMap;
import java.util.Map;
import net.runelite.api.WorldType;
import org.junit.Test;

/**
 * The second damage reading from the attack's own XP (StyleXp), the hidden tenths kept over a logout, recoil and
 * Vengeance splats, and the worlds whose XP is not read.
 */
public class FeaturesTest
{
	static StyleXp.Input in(StyleXp.Split s, int att, int str, int def, int rng, int mag)
	{
		return new StyleXp.Input(new int[]{att, str, def, rng, mag}, s, false, 1, false, false);
	}

	static Brain brain(int kind, int mod)
	{
		Map<Integer, Integer> t = new HashMap<>();
		if (mod != 1000) t.put(kind, mod);
		return new Brain(t);
	}

	@Test
	public void strengthXpMakesAHitpointsRangeExact()
	{
		// a real log: fang on aggressive, 41 Strength XP with 13 Hitpoints XP at bonus 1.025: 9..10 becomes 10
		Brain b = brain(5, 1025), b0 = brain(5, 1025);
		b.nextSec = in(StyleXp.Split.AGGRESSIVE, 0, 41, 0, 0, 0);
		b.xp(13, 1, 5, 105, 105, false, true, 385);
		b0.xp(13, 1, 5, 105, 105, false, true, 385);
		assertArrayEquals(new int[]{10, 10}, b.lastRead);
		assertArrayEquals(new int[]{9, 10}, b0.lastRead);
		// a defensive Tumeken's shadow: Defence 40 Magic 54 with Hitpoints 54: 39..40 becomes 39
		b = brain(5, 1025);
		b.nextSec = in(StyleXp.Split.STAFF_DEF, 0, 0, 40, 0, 54);
		b.xp(54, 1, 5, 105, 105, false, true, 14);
		assertArrayEquals(new int[]{39, 39}, b.lastRead);
	}

	@Test
	public void foreignXpIsNeverRead()
	{
		// a cannon set up: its Ranged XP would read 11 where the hit was 10
		StyleXp.Input cn = new StyleXp.Input(new int[]{0, 0, 0, 44, 0}, StyleXp.Split.RANGING, true, 1, false, false);
		assertEquals("cannon", StyleXp.read(cn, 1000).why);
		Brain b = brain(6, 1000);
		b.nextSec = cn;
		b.xp(14, 1, 6, 50, 50, false, true, 20);
		assertArrayEquals(new int[]{10, 11}, b.lastRead);
		// a thrall's cast with a powered staff, a style mismatch, a bonus above 1.5 with Magic
		assertEquals("nofit", StyleXp.read(in(StyleXp.Split.STAFF, 0, 0, 0, 0, 67), 1000).why);
		assertEquals("split", StyleXp.read(in(StyleXp.Split.AGGRESSIVE, 8, 0, 0, 0, 0), 1000).why);
		assertEquals("bonus", StyleXp.read(in(StyleXp.Split.STAFF, 0, 0, 0, 0, 32), 1600).why);
	}

	@Test
	public void aContradictionIsSkipped()
	{
		Brain b = brain(6, 1000);
		b.nextSec = in(StyleXp.Split.AGGRESSIVE, 0, 60, 0, 0, 0);
		b.xp(14, 1, 6, 50, 50, false, true, 20);
		assertNull(b.lastRead);
		assertEquals(1, (int) b.nSkip.get("second"));
		assertEquals(Decoder.ALL, b.decoder.mask);
	}

	@Test
	public void tenthsKeptOnlyAtTheSameTotal()
	{
		Brain a = brain(5, 1025);
		long t = 987654321;
		for (int d : new int[]{7, 19, 3, 25, 11})
		{
			long before = t / 10;
			t += Hits.tenths(d, 1025);
			a.xp((int) (t / 10 - before), 1, 5, 9999, 9999, false, true, d);
		}
		String sv = a.saveTenths((int) (t / 10));
		Brain b = brain(5, 1025);
		assertTrue(b.loadTenths(sv, (int) (t / 10)));
		assertEquals(a.decoder.mask, b.decoder.mask);
		Brain c = brain(5, 1025);
		assertFalse(c.loadTenths(sv, (int) (t / 10) + 1));
		assertEquals(Decoder.ALL, c.decoder.mask);
	}

	@Test
	public void recoilSplatIsSomeoneElses()
	{
		Brain b = brain(6, 1000);
		b.taken(40, 100, true, false);
		b.splat(1, 6, 50, 50, 16, 5, true, 101);
		Model m = b.models.get(1);
		assertEquals(1, b.nReflect);
		assertEquals(0, m.strays);
		assertEquals(45, m.hp);
		b.taken(40, 110, false, true);                      // Vengeance: three quarters of the hit
		b.splat(1, 6, 50, 50, 16, 30, true, 111);
		assertEquals(2, b.nReflect);
	}

	@Test
	public void worldsWhoseXpIsNotRead()
	{
		assertTrue(KillPredictorPlugin.xpWorld(EnumSet.of(WorldType.TOURNAMENT_WORLD)));
		assertTrue(KillPredictorPlugin.xpWorld(EnumSet.of(WorldType.SEASONAL)));
		assertTrue(KillPredictorPlugin.xpWorld(EnumSet.of(WorldType.DEADMAN)));
		assertFalse(KillPredictorPlugin.xpWorld(EnumSet.of(WorldType.MEMBERS)));
	}
}
