package com.killpredictor;

import java.util.Map;
import java.util.Set;
import org.junit.Test;
import static org.junit.Assert.assertTrue;

/** The Fractured Archive has no raid variable the plugin reads: every monster of it with an XP bonus must be on the raid list, or a DEAD could show in the raid. */
public class RaidListTest
{
	private static final int FIRST = 16640, LAST = 16691;

	@Test
	@SuppressWarnings("unchecked")
	public void everyArchiveMonsterWithABonusIsARaidMonster() throws Exception
	{
		java.lang.reflect.Field f = KillPredictorPlugin.class.getDeclaredField("RAID_IDS");
		f.setAccessible(true);
		Set<Integer> raid = (Set<Integer>) f.get(null);
		int n = 0;
		for (Map.Entry<Integer, Integer> e : BonusTable.BONUS.entrySet())
			if (e.getKey() >= FIRST && e.getKey() <= LAST) { n++; assertTrue("id " + e.getKey() + " is missing", raid.contains(e.getKey())); }
		assertTrue("the table holds Archive monsters", n >= 20);
	}
}
