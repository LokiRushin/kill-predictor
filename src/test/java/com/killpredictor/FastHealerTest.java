package com.killpredictor;

import java.util.List;
import org.junit.After;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * A Lesser demon heals every 20 ticks and the healing list says so. 1.0.1's strict proof assumes 100 ticks and gives its life up at the first heal ("recert"), and after a wrong guess the whole type:
 * neither may silence the rules that knew the 20 ticks from the start. (J33: 94 and 66 of 120 marked, J44: 98 and 77.)
 */
public class FastHealerTest
{
	private static final int PLAYERS = 40;

	@After
	public void realTimeAgain() { KillPredictorPlugin.WALL = SecondCopyFights.REAL; }

	@SuppressWarnings("unchecked")
	private static java.util.Set<Integer> outHealed(Brain b)
	{
		try
		{
			java.lang.reflect.Field f = Brain.class.getDeclaredField("outHealed");
			f.setAccessible(true);
			return (java.util.Set<Integer>) f.get(b);
		}
		catch (ReflectiveOperationException e) { return new java.util.HashSet<>(); }      // a build without it
	}

	private static int[] firstKills(boolean strictFailedBefore, boolean reason)
	{
		int marked = 0, early = 0;
		for (int seed = 1; seed <= PLAYERS; seed++)
		{
			SecondCopyFights f = new SecondCopyFights(2005, "Lesser demon", 82, 79, 20).start();
			if (strictFailedBefore)
			{
				f.plugin.more.brain.safeBad.add(2005);          // the strict core found no healing it allows (coreCommit does both)
				if (reason) outHealed(f.plugin.more.brain).add(2005);
			}
			f.kills(3, seed);
			List<String> s = f.shown;
			marked += s.stream().filter(x -> x.endsWith("right")).map(x -> x.split(" ")[1]).distinct().count();
			early += f.early();
			f.plugin.shutDown();
		}
		return new int[]{marked, early};
	}

	@Test
	public void aHealTheListForetoldDoesNotSilenceTheFight()
	{
		int[] r = firstKills(false, false);
		System.out.println("FASTHEALER plain " + r[0] + " " + r[1]);
		assertTrue("kills 1 to 3 marked: " + r[0] + " of " + 3 * PLAYERS, r[0] >= 96);
		assertEquals(0, r[1]);
	}

	@Test
	public void norDoesATypeTheStrictProofHasGivenUp()
	{
		int[] r = firstKills(true, true);
		System.out.println("FASTHEALER given up " + r[0] + " " + r[1]);
		assertTrue("kills 1 to 3 marked: " + r[0] + " of " + 3 * PLAYERS, r[0] >= 72);
		assertEquals(0, r[1]);
	}

	/** Given up for another reason, or in an earlier session: nobody knows why, so it stays as silent as before. */
	@Test
	public void withoutAReasonItStaysSilent()
	{
		int a = firstKills(true, false)[0], b = firstKills(true, true)[0];
		System.out.println("FASTHEALER no reason " + a + ", out of healing " + b);
		assertTrue(a + " < " + b, a < b);
	}

	private static Pending hit(int amount, boolean exact, boolean multi, int tick) { return new Pending(amount, 0, 0, exact, multi, tick); }

	private static boolean oneNow(int now, boolean showing, Pending... air) throws Exception
	{
		Model m = new Model(2005, 97, 97);
		m.pend.addAll(java.util.Arrays.asList(air));
		m.showing = showing;
		java.lang.reflect.Method x = Brain.class.getDeclaredMethod("oneNow", Model.class, int.class);
		x.setAccessible(true);
		return (boolean) x.invoke(null, m, now);
	}

	/**
	 * A hit whose splat never fitted its XP (stray XP, a two-hit weapon) stays in the books as if it still flew. Where the strict core has given up, it may not be counted along:
	 * exactly one hit, read exactly and made in this tick, may speak. (J44 added such hits up: KP-R63, two fresh simulated fights, seeds 1800019 and 1820006.)
	 */
	@Test
	public void onlyOneFreshHitMaySpeak() throws Exception
	{
		assertTrue(oneNow(50, false, hit(12, true, false, 50)));
		assertTrue("its DEAD stays up while it flies", oneNow(51, true, hit(12, true, false, 50)));
		assertFalse("an older hit alone", oneNow(50, false, hit(12, true, false, 46)));
		assertFalse("an older hit counted along", oneNow(50, false, hit(10, true, false, 46), hit(12, true, false, 50)));
		assertFalse("not read exactly", oneNow(50, false, hit(12, false, false, 50)));
		assertFalse("two hits in one attack", oneNow(50, false, hit(12, true, true, 50)));
		Pending taken = hit(12, true, false, 50);
		taken.left = 5;
		assertFalse("part of it has landed", oneNow(50, false, taken));
		assertFalse("nothing in the air", oneNow(50, false));
	}
}
