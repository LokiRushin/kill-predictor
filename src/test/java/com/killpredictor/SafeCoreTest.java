package com.killpredictor;

import java.util.HashMap;
import org.junit.Test;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * The proven core behind Safest, through the Brain as the plugin feeds it each tick (coreTick): my target for two ticks,
 * then one attack's Hitpoints and Strength XP. 1 damage on a full 1 HP monster is a sure kill; 5 on 5 is not (with the
 * hidden tenths unknown the Hitpoints XP alone also allows 4; the style XP only vetoes, never narrows); 5 on 9 is not.
 */
public class SafeCoreTest
{
	private static final int KIND = 4242;

	private static boolean fight(int max, int dmg)
	{
		Brain b = new Brain(new HashMap<>());
		b.trusted.put(KIND, 1000);                       // the kind's XP bonus checked (1.0)
		b.regenDefault = KillPredictorPlugin.REGEN_DEFAULT;
		Object npc = new Object();
		for (int t = 60; t <= 63; t++)
		{
			if (t == 62)
			{
				b.core.hpXp(Hits.tenths(dmg, 1000) / 10, npc);   // whole XP of the drop (the tenths start at 0)
				b.core.skillXp(1, 4 * dmg);                        // Strength: 4 per damage
			}
			b.coreSee(npc, 7, 9999, KIND, max, true, 30, 30, false);
			b.core.context(false, false, false, false, false, false, false, false, 0, 0);
			b.core.single(true);                               // a certified single-hit weapon (the plugin: singleCert)
			b.core.hud(-1, 0, 0, false);
			b.coreCommit(t, npc);
		}
		last = b.core.rejectWhy + " " + b.core.why(npc);
		return b.coreDead(7, null);
	}

	private static String last;

	/** Final check #5: the XP of a hit staged before the core registered the monster's life (first sight that tick) is not its attack. */
	@Test
	public void xpStagedBeforeRegistrationIsUnread()
	{
		Brain b = new Brain(new HashMap<>());
		b.trusted.put(KIND, 1000);
		b.regenDefault = KillPredictorPlugin.REGEN_DEFAULT;
		Object npc = new Object();
		for (int t = 60; t <= 63; t++)
		{
			if (t == 62) { b.core.hpXp(Hits.tenths(1, 1000) / 10, npc); b.core.skillXp(1, 4); }
			if (t >= 62) b.coreSee(npc, 7, 9999, KIND, 1, true, 30, 30, false);   // registered only after the XP
			b.core.context(false, false, false, false, false, false, false, false, 0, 0);
			b.core.single(true);
			b.core.hud(-1, 0, 0, false);
			b.coreCommit(t, npc);
		}
		assertFalse("1 on a 1 HP monster first seen after the XP: " + b.core.why(npc), b.coreDead(7, null));
		assertTrue("the same fight seen from the start is marked: " + last, fight(1, 1) || fail(last));
	}

	private static boolean fail(String why) { throw new AssertionError("not marked: " + why); }

	@Test
	public void singleHitCertificate()
	{
		assertTrue("whip", KillPredictorPlugin.singleCert(net.runelite.api.gameval.ItemID.ABYSSAL_WHIP, true));
		assertFalse("dark bow (two arrows)", KillPredictorPlugin.singleCert(net.runelite.api.gameval.ItemID.DARKBOW, false));
		assertFalse("unknown weapon at Safest", KillPredictorPlugin.singleCert(99999, true));
		assertTrue("unknown weapon at Balanced (off the lists)", KillPredictorPlugin.singleCert(99999, false));
	}

	/** The fight at a level, with the HP / Strength XP given (a calibrated bonus of 1.0). */
	private static Brain fightAt(int mode, int max, int hpXp, int str)
	{
		Brain b = new Brain(new HashMap<>());
		b.trusted.put(KIND, 1000);
		b.regenDefault = KillPredictorPlugin.REGEN_DEFAULT;
		b.healMode = mode;
		Object npc = new Object();
		for (int t = 60; t <= 63; t++)
		{
			if (t == 62) { b.core.hpXp(hpXp, npc); b.core.skillXp(1, str); }
			b.coreSee(npc, 7, 9999, KIND, max, true, 30, 30, false);
			b.core.context(false, false, false, false, false, false, false, false, 0, 0);
			b.core.single(true);
			b.core.hud(-1, 0, 0, false);
			b.coreCommit(t, npc);
		}
		return b;
	}

	@Test
	public void safestKeepsEveryPlausibleBonus()
	{
		// a trusted 1.0 when the true bonus is 1.2: 5 damage gives +8 HP XP and +24 Strength, exactly what 6 gives at 1.0
		assertFalse(fightAt(Brain.SAFEST, 6, 8, 24).coreDead(7, null));
		assertTrue(fightAt(Brain.BALANCED, 6, 8, 24).coreDead(7, null));
	}

	@Test
	public void aLevelChangeVoidsVerdictsAtOnce()
	{
		Brain b = fightAt(Brain.BALANCED, 6, 8, 24);
		assertTrue(b.coreDead(7, null));
		b.healMode = Brain.SAFEST;
		assertFalse("no mark between the switch and the next commit", b.coreDead(7, null));
		b = fightAt(Brain.BALANCED, 6, 8, 24);
		b.forget(KIND);
		assertFalse("trust withdrawn: the core's mark is gone", b.coreDead(7, null));
	}

	@Test
	public void partyMarksNeverAtSafestOrInRaids()
	{
		Brain b = new Brain(new HashMap<>());
		b.healMode = Brain.SAFEST;
		assertFalse(b.shown(5, true));
		b.healMode = Brain.BALANCED;
		b.raidOnlyCore = true;
		assertFalse(b.shown(5, true));
		b.raidOnlyCore = false;
		assertTrue(b.shown(5, true));
	}

	@Test
	public void aSureKillIsMarkedAndAnUnsureOneIsNot()
	{
		assertTrue("1 on a full 1 HP monster (1 Hitpoints XP: exactly 1 damage)", fight(1, 1) || fail(last));
		assertFalse("5 on a full 5 HP monster: the Hitpoints XP alone also allows 4 (the style XP only vetoes)", fight(5, 5));
		assertFalse("5 on a full 9 HP monster", fight(9, 5));
	}
}
