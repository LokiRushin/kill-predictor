package com.killpredictor;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.BufferedReader;
import java.io.StringReader;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import org.junit.Test;

/** The XP decoding, the bonus table, and what happens after a wrong DEAD (recovery, never a lockout). */
public class BrainTest
{
	static final int K = 1000920;

	@Test
	public void decoderNeverReadsMoreThanTheRealDamage()
	{
		for (int mod : new int[]{1000, 1025, 1175, 1350})
			for (int hits : new int[]{1, 3})
			{
				Random r = new Random(mod * 31L + hits);
				Decoder dec = new Decoder();
				long tenths = r.nextInt(5_000_000);
				int n = 0, exact = 0;
				for (int i = 0; i < 20000; i++)
				{
					int total = 0, gained = 0;
					for (int h = 0; h < hits; h++) { int d = r.nextInt(r.nextBoolean() ? 25 : 70); total += d; gained += Hits.tenths(d, mod); }
					if (gained == 0) continue;
					long before = tenths / 10;
					tenths += gained;
					int[] lh = dec.decode((int) (tenths / 10 - before), mod, hits > 1 ? 3 : 0);
					if (lh == null) continue;
					n++;
					if (lh[0] == lh[1]) exact++;
					assertTrue("bonus " + mod + " hits " + hits + ": read " + lh[0] + ".." + lh[1] + " for " + total, lh[0] <= total && total <= lh[1]);
					dec.confirm(dec.seq, total);
				}
				assertTrue(n > 15000 && exact > n / 2);
			}
	}

	@Test
	public void bonusTableLoadsFromTheResource() throws Exception
	{
		assertTrue(BonusTable.BONUS.size() > 1000);
		assertTrue(BonusTable.BONUS.values().stream().allMatch(v -> v >= 0 && v < 5000));
		Map<Integer, Integer> m = BonusTable.parse(new BufferedReader(new StringReader("# comment\n12=1025\nbad\n13=x\n 14 = 0 \n")));
		assertEquals(Map.of(12, 1025, 14, 0), m);
	}

	static Brain regenBrain(int mode)
	{
		Brain c = new Brain(new HashMap<>());
		c.countedSafest = true;               // 2026-12-13: these check the counted rules (Safest is the proven core now)
		c.healMode = mode;
		c.clock = new HealClock(c);
		c.trusted.put(K, 1000);
		c.hp(K).high = 1;                     // it has been seen regaining HP: the strict rule wants the worst case
		return c;
	}

	static Model twoHits(Brain c, int idx, int t)
	{
		c.tick(t);
		c.decoder.mask = 1;
		for (Decoder dd : c.alts) dd.mask = 1;
		c.down.mask = 1;
		c.lastMod = 1000;
		c.lastKind = K;
		c.xp(20, idx, K, 30, 30, false, true, t);           // two hits of 15 in the air on a 30 HP monster
		c.xp(20, idx, K, 30, 30, false, true, t);
		return c.models.get(idx);
	}

	static void provenWouldMark(Model m, int t)
	{
		m.sf = new ClockFight();
		ClockMark k = new ClockMark();
		k.last = m.pend.peekLast();
		k.tick = t;
		k.hyp = new int[0];
		m.sf.marks[HealClock.OWN] = k;
	}

	static void survives(Brain c, int idx, int t)
	{
		c.tick(t);
		c.splat(idx, K, 30, 30, 16, 15, true, t);
		c.splat(idx, K, 30, 30, 16, 15, true, t);
		c.bar(idx, 1, 30);                                   // still alive: it regained HP while the hits flew
	}

	static void oneHitKill(Brain c, int idx, int t)
	{
		c.tick(t);
		c.decoder.mask = 1;
		for (Decoder dd : c.alts) dd.mask = 1;
		c.down.mask = 1;
		c.lastMod = 1000;
		c.lastKind = K;
		c.xp(40, idx, K, 30, 30, false, true, t);            // one 30 on a 30 HP monster: sure whatever it regains
	}

	@Test
	public void fastEarlyStepsDownToBalancedAndComesBack()
	{
		Brain c = regenBrain(Brain.FAST);
		Model m = twoHits(c, 1, 10);
		assertTrue(m != null && !c.hpSafe(m) && c.predictedDead(1) && m.markBy == Brain.FAST);
		c.clock.ownScore.put(K, new int[]{9, 0, 9});
		survives(c, 1, 12);
		assertEquals(1, c.nEarly);
		assertEquals(Brain.BALANCED, c.modeFor(K));
		assertTrue("trust is kept", c.trusted.containsKey(K));
		assertFalse("the timer must prove itself again", c.clock.proven(K));
		c.remove(1);
		Model m2 = twoHits(c, 2, 20);
		assertFalse("the same situation is not marked any more", c.predictedDead(2));
		assertNotNull("HP still shows", c.models.get(2));
		c.clock.ownScore.get(K)[0] = HealClock.BALANCED_PROOF;
		provenWouldMark(m2, 20);
		c.tick(20);
		assertTrue("marks come back once the timer re-proved, no restart", c.predictedDead(2) && m2.markBy == Brain.BALANCED);
		// a second wrong mark on the same type: the timer is discarded and needs twice the proof
		survives(c, 2, 22);
		int[] sc = c.clock.ownScore.get(K);
		assertTrue(c.nEarly == 2 && sc[1] == 1 && sc[0] == 0 && c.modeFor(K) == Brain.BALANCED);
		sc[0] = HealClock.BALANCED_PROOF;
		assertFalse(c.clock.proven(K));
		sc[0] = 2 * HealClock.BALANCED_PROOF;
		assertTrue(c.clock.proven(K));
		// saved and loaded
		Brain c2 = new Brain(new HashMap<>());
		c2.loadRecovery(c.saveRecovery());
		c2.clock = new HealClock(c2);
		c2.clock.loadOwn(c.clock.saveOwn());
		c2.healMode = Brain.FAST;
		assertTrue(c2.modeFor(K) == Brain.BALANCED && c2.clock.proven(K));
		assertEquals(c.saveRecovery(), c2.saveRecovery());
		assertEquals(c.clock.saveOwn(), c2.clock.saveOwn());
		Brain c3 = new Brain(new HashMap<>());
		c3.loadRecovery("r1;5=x:1;6=1:-1;7=9:0;" + K + "=1:3;");
		assertTrue("corrupt saved entries are skipped", c3.recovery.size() == 1 && c3.recovery.get(K).clean == 3);
		// forgiven after a long clean run
		c.recovery.get(K).clean = Brain.FORGIVE - 1;
		c.remove(2);
		oneHitKill(c, 3, 30);
		assertTrue(c.predictedDead(3) && c.models.get(3).markRule == Brain.LOOSE_HP);   // 2026-12-13: the sure one-hit rule (counted)
		c.tick(32);
		c.splat(3, K, 30, 30, 16, 30, true, 32);
		c.bar(3, 0, 30);
		assertTrue(c.nEarly == 2 && c.recovery.get(K) == null && c.modeFor(K) == Brain.FAST);
	}

	@Test
	public void balancedEarlyDiscardsTheTimerButSafestMarksStay()
	{
		Brain c = regenBrain(Brain.BALANCED);
		c.clock.ownScore.put(K, new int[]{HealClock.BALANCED_PROOF, 0, 3});
		Model m = twoHits(c, 1, 10);
		assertFalse(c.predictedDead(1));
		provenWouldMark(m, 10);
		c.tick(10);
		assertTrue(c.predictedDead(1) && m.markBy == Brain.BALANCED);
		survives(c, 1, 12);
		int[] sc = c.clock.ownScore.get(K);
		assertTrue(c.nEarly == 1 && sc[0] == 0 && sc[1] == 1 && !c.clock.proven(K));
		assertTrue(c.trusted.containsKey(K) && c.modeFor(K) == Brain.BALANCED);
		c.remove(1);
		oneHitKill(c, 2, 20);
		assertTrue("Safest marks keep showing meanwhile", c.predictedDead(2));
	}

	@Test
	public void safestEarlyDropsTrustAndRechecks()
	{
		Brain c = regenBrain(Brain.SAFEST);
		HpInfo h = c.hp(K);                  // seen long enough without regaining HP: two hits in the air are sure
		h.high = 0;
		h.quiet = Brain.QUIET_SURE;          // 2026-12-06 regen2: QUIET_TICKS alone still allows a regen per 100 ticks
		h.p1 = 100;                          // ... and only within its longest regen-free kill
		h.quietKills = Brain.QUIET_KILLS;
		h.quietS = Brain.QUIET_SURE_S;       // 2026-12-08 fixes item 5: sure = the product rule over regen-free kills
		Model m = twoHits(c, 1, 10);
		assertTrue(c.predictedDead(1) && m.markBy == Brain.SAFEST);
		survives(c, 1, 12);
		assertEquals(1, c.nEarly);
		assertFalse("trust dropped: the type is checked again", c.trusted.containsKey(K));
		assertTrue(c.recovery.isEmpty());
		c.remove(1);
		twoHits(c, 2, 20);
		assertNotNull("HP text still shows", c.models.get(2));
		assertFalse(c.predictedDead(2));
	}

	@Test
	public void safestNeverUsesTheTimer()
	{
		Brain c = regenBrain(Brain.SAFEST);
		c.clock.ownScore.put(K, new int[]{99, 0, 99});
		Model m = twoHits(c, 1, 10);
		provenWouldMark(m, 10);
		c.tick(10);
		assertFalse(c.predictedDead(1));
		assertNull(c.clockFault);
	}

	/** My thrall's splat (0-3) in its due window is labelled: HP down, no stray; a wrong label never marks DEAD. */
	@Test
	public void thrallSplatInItsWindowIsLabelled()
	{
		Brain c = regenBrain(Brain.FAST);
		c.decoder.mask = 1;
		for (Decoder dd : c.alts) dd.mask = 1;
		c.down.mask = 1;
		c.lastMod = 1000;
		c.lastKind = K;
		c.tick(10);
		c.xp(20, 1, K, 16, 16, false, true, 10);              // my 15 in the air on a 16 HP monster
		c.thrallAttack(1, 10, 12);
		c.tick(11);
		c.splat(1, K, 16, 16, 16, 2, true, 11);
		Model m = c.models.get(1);
		assertTrue(c.nThrall == 1 && m.strays == 0 && m.hp == 14);
		for (int t = 12; t < 20; t++) { c.tick(t); assertFalse("the 2 may have been my 15 read wrong", c.predictedDead(1)); }
	}
}
