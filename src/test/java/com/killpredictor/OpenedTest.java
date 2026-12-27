package com.killpredictor;

import java.util.List;
import java.util.TreeMap;
import org.junit.After;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.when;

/** h-review2: why does the strict core give a listed fast healer up, and what does the exception make of it? */
public class OpenedTest
{
	@After
	public void realTimeAgain() { KillPredictorPlugin.WALL = SecondCopyFights.REAL; }

	private static boolean has(Brain b)
	{
		try { java.lang.reflect.Field f = Brain.class.getDeclaredField("outHealed"); f.setAccessible(true); return ((java.util.Set<?>) f.get(b)).contains(2005); }
		catch (ReflectiveOperationException e) { return false; }
	}

	/** more: the real maximum less RuneLite's 79. {players, right, early, given up with the reason, given up} */
	private static int[] run(int more, int period, int players, int kills)
	{
		int[] o = new int[5];
		for (int seed = 1; seed <= players; seed++)
		{
			SecondCopyFights f = new SecondCopyFights(2005, "Lesser demon", 82, 79 + more, period);
			when(f.health.getHealth(anyInt())).thenReturn(79);
			f.start();
			f.kills(kills, seed);
			o[0]++;
			o[1] += f.shown.stream().filter(x -> x.endsWith("right")).map(x -> x.split(" ")[1]).distinct().count();
			o[2] += f.shown.stream().filter(x -> x.endsWith("early")).map(x -> x.split(" ")[1]).distinct().count();
			if (has(f.plugin.more.brain)) o[3]++;
			if (f.plugin.more.brain.safeBad.contains(2005)) o[4]++;
			f.plugin.shutDown();
		}
		return o;
	}

	@Test
	public void aWrongMaximumIsNoReason()
	{
		int reason = 0;
		for (int more : new int[]{0, 1, 2, 3, 5, 8})
		{
			int[] r = run(more, 20, 25, 8);
			System.out.println("R2 max+" + more + " heal 20: players " + r[0] + " right " + r[1] + " early " + r[2] + " outHealed " + r[3] + " safeBad " + r[4]);
			if (more >= 3) reason += r[3];
		}
		assertEquals("types given up for a wrong maximum and excused as if they had healed", 0, reason);
	}

	/** A DEAD of the strict core that was wrong: PROTOCOL J44 (2) says it never opens the type. */
	@Test
	public void aWrongDeadOfTheCoreIsNoReason()
	{
		int wrong = 0, opened = 0;
		for (int seed = 1; seed <= 60; seed++)
		{
			SecondCopyFights f = new SecondCopyFights(2005, "Lesser demon", 82, 79, 20).start();
			Brain b = f.plugin.more.brain;
			boolean[] core = {false}, seen = {false}, opens = {false};
			Object[] who = {null};
			f.everyTick = () -> {
				if (seen[0]) return;
				boolean gone = f.now.isDead();
				// the core said DEAD at the end of the last tick(s) and has just given the living monster's type up
				if (core[0] && !gone && who[0] == f.now && b.safeBad.contains(2005)) { seen[0] = true; opens[0] = has(b); }
				if (who[0] != f.now) { core[0] = false; who[0] = f.now; }
				core[0] = b.core.dead(f.now);
			};
			f.kills(14, seed);
			if (seen[0]) { wrong++; if (opens[0]) opened++; }
			f.plugin.shutDown();
		}
		System.out.println("R2 wrong DEAD of the core: " + wrong + ", type opened all the same: " + opened);
		assertTrue("the case came up", wrong > 0);
		assertEquals(0, opened);
	}
}
