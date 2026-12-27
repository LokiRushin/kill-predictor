package com.killpredictor;

import org.junit.After;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** h-review2: the list says 20 ticks, the monster heals faster. The first kill proves the list wrong (clockOff). In the second one the list must have no voice any more. J33 passes, J46 shows DEAD on a living monster. */
public class RefutedListOneTest
{
	@After
	public void realTimeAgain() { KillPredictorPlugin.WALL = SecondCopyFights.REAL; }

	@Test
	public void aRefutedListHasNoVoiceInTheNextKill()
	{
		long early = 0;
		int[][] cases = {{8, 1095}, {8, 1291}, {8, 1018}, {10, 1012}, {10, 1121}, {12, 1445}, {12, 1138}};
		for (int[] c : cases)
		{
			SecondCopyFights f = new SecondCopyFights(2005, "Lesser demon", 82, 79, c[0]).start();
			boolean[] off = {false};
			f.everyTick = () -> { if (f.now.getIndex() == 10 && f.plugin.more.brain.clockOff.contains(2005)) off[0] = true; };
			f.kills(2, c[1]);
			System.out.println("R2 heals every " + c[0] + " seed " + c[1] + ": list refuted in kill 1 " + off[0] + ", shown " + f.shown);
			assertTrue(off[0]);
			early += f.early();
			f.plugin.shutDown();
		}
		assertEquals("DEAD on a monster that lives on", 0, early);
	}
}
