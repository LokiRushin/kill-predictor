package com.killpredictor;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import org.junit.Test;

/** Party damage sharing: a teammate's hit in flight can make a mark; a late one, a lowered bar or a dropped splat cannot. */
public class PartyLedgerTest
{
	static final int KIND = 70001, IDX = 5, WORLD = 301, M7 = 7;

	static Brain brain()
	{
		Brain b = new Brain(new HashMap<>());
		b.loadTrusted("v3;" + KIND + "=1000;");
		b.loadHp("h1;" + KIND + "=1000:10:0:0:3000:3000:0:1000.0000;");
		return b;
	}

	/** Member M7 calibrated (my tick = theirs - 900), the NPC at IDX born at tick 10. */
	static PartyLedger ledger(List<String> out)
	{
		PartyLedger l = new PartyLedger(out::add);
		l.spawn(IDX, 10);
		for (int k = 0; k < 5; k++) l.hello(M7, 1, WORLD, 900 + 97 + 3 * k, WORLD, 97 + 3 * k + (k == 2 ? 0 : 1));
		return l;
	}

	static int hit(PartyLedger l, int lo, int hi, int dTheirs, int recv)
	{
		return l.hit(M7, 1, WORLD, KIND, IDX, KIND, lo, hi, dTheirs, dTheirs + Brain.PENDING_TICKS, WORLD, recv);
	}

	static void wound(Brain b, PartyLedger l, int amount, int tick)
	{
		b.tick(tick);
		b.splat(IDX, KIND, 50, 50, 17, amount, false, tick);
		if (l != null) l.splat(IDX, 17, amount, false, tick);
	}

	@Test
	public void cleanMarkScoredOk()
	{
		List<String> out = new ArrayList<>();
		PartyLedger l = ledger(out);
		Brain b = brain();
		wound(b, l, 30, 60);
		b.tick(113);
		assertEquals(PartyLedger.OK, hit(l, 20, 25, 1013, 113));
		assertEquals(20, l.team(IDX, 113));
		assertTrue(l.evaluate(IDX, b, 1, false, 113));
		assertTrue(l.showing(IDX));
		assertFalse("the solo rule is untouched", b.predictedDead(IDX));
		l.splat(IDX, 17, 22, false, 115);
		l.dead(IDX, 115);
		assertTrue(out.stream().anyMatch(s -> s.startsWith("PARTYMARK_RESULT rule=party") && s.contains("result=ok")));
	}

	@Test
	public void lateMessageBlocks()
	{
		List<String> out = new ArrayList<>();
		PartyLedger l = ledger(out);
		Brain b = brain();
		wound(b, null, 30, 20);
		b.tick(113);
		l.splat(IDX, 17, 9, false, 113);
		b.splat(IDX, KIND, 50, 50, 17, 9, false, 113);
		assertEquals(PartyLedger.LATE, hit(l, 8, 10, 1012, 113));
		hit(l, 11, 15, 1013, 114);
		b.tick(114);
		assertFalse(l.evaluate(IDX, b, 1, false, 114));
		assertTrue(l.lastGate(IDX).startsWith("late"));
	}

	@Test
	public void capTickVoids()
	{
		List<String> out = new ArrayList<>();
		PartyLedger l = ledger(out);
		Brain b = brain();
		wound(b, l, 30, 60);
		b.tick(113);
		hit(l, 20, 25, 1013, 113);
		for (int k = 0; k < PartyLedger.CAP; k++) l.splatSeen(114);
		assertEquals(0, l.team(IDX, 114));
		b.tick(114);
		assertFalse(l.evaluate(IDX, b, 1, false, 114));
	}

	@Test
	public void otherWorldIgnored()
	{
		PartyLedger l = ledger(new ArrayList<>());
		assertFalse(l.hit(M7, 1, WORLD + 1, KIND, IDX, KIND, 20, 25, 1013, 1021, WORLD, 113) == PartyLedger.OK);
		assertFalse(l.hit(M7, 1, WORLD, -1, IDX, KIND, 20, 25, 1013, 1021, WORLD, 113) == PartyLedger.OK);
	}
}
