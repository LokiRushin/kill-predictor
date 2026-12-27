package com.killpredictor;

import java.util.HashMap;
import java.util.Map;
import net.runelite.client.events.ConfigChanged;
import org.junit.After;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/** A type that outlived an early DEAD gets none any more: after a restart, under another settings profile, whichever early rule was wrong. */
public class StopListTest
{
	private static final String KEY = "plus.earlyoff";

	/** The second copy marks its first kill, the first copy does not. */
	private static SecondCopyFights giants() { return new SecondCopyFights(2090, "Moss giant", 42, 60, 100); }

	@After
	public void realTimeAgain() { KillPredictorPlugin.WALL = SecondCopyFights.REAL; }

	/** A DEAD of the clock stories that the monster outlived, as the Brain is told of it. */
	private static void wrongStory(Brain b, int raw) throws Exception
	{
		Model m = new Model(1, raw, 60);
		m.raw = raw;
		m.addStory = true;
		java.lang.reflect.Method w = Brain.class.getDeclaredMethod("addedWrong", Model.class, int.class);
		w.setAccessible(true);
		w.invoke(b, m, 10);
	}

	/** Ticks with a DEAD only the second copy gives, in twelve new clients of four fights each that start from this saved data. */
	private static int early(Map<String, String> disk)
	{
		int[] n = {0};
		for (int seed = 1; seed <= 12; seed++)
		{
			SecondCopyFights f = giants();
			f.saved.putAll(disk);
			f.start();
			f.everyTick = () -> {
				int idx = f.now.getIndex();
				if (!f.now.isDead() && f.plugin.view().containsKey(idx) && f.plugin.shownDead(idx) && !f.plugin.brain.predictedDead(idx)) n[0]++;
			};
			f.kills(4, seed);
		}
		return n[0];
	}

	private static ConfigChanged changed(String key, String value)
	{
		ConfigChanged e = new ConfigChanged();
		e.setGroup(KillPredictorPlugin.GROUP);
		e.setKey(key);
		e.setNewValue(value);
		return e;
	}

	@Test
	public void aWrongStoryIsStillKnownAfterARestart() throws Exception
	{
		SecondCopyFights f = giants().start();
		wrongStory(f.plugin.more.brain, 2090);
		f.kills(1, 1);                                          // the end of the tick writes it
		assertTrue(f.saved.get(KEY), f.saved.get(KEY).contains("~2090;"));
		Map<String, String> disk = new HashMap<>(f.saved);
		assertEquals("no early rule speaks for it again", 0, early(disk));
		disk.remove(KEY);
		assertTrue("without the stop the same fights have early DEADs", early(disk) > 0);
	}

	@Test
	public void anotherProfileKeepsItsStops() throws Exception
	{
		SecondCopyFights f = giants();
		f.saved.put(KEY, Brain.SAVED_E1 + "1;");                // profile A
		f.saved.put("plus.begun", "1");
		f.start();
		wrongStory(f.plugin.more.brain, 2);
		f.kills(1, 1);
		assertEquals(Brain.SAVED_E1 + "1;~2;", f.saved.get(KEY));
		f.saved.put(KEY, Brain.SAVED_E1 + "3;-4;");             // profile B is loaded under the running plugin
		f.plugin.onConfigChanged(changed(KEY, f.saved.get(KEY)));
		assertTrue(f.plugin.more.brain.earlyOff.contains(3) && f.plugin.more.brain.clockOff.contains(4));
		wrongStory(f.plugin.more.brain, 5);
		f.kills(1, 2);
		for (String id : new String[]{"1;", "~2;", "3;", "-4;", "~5;"}) assertTrue(id + " in " + f.saved.get(KEY), f.saved.get(KEY).contains(id));
	}

	@Test
	public void aProfileChangeNobodyTellsOfLosesNothing() throws Exception
	{
		SecondCopyFights f = giants().start();
		f.saved.put(KEY, Brain.SAVED_E1 + "3;");
		wrongStory(f.plugin.more.brain, 5);
		f.kills(1, 1);
		assertTrue(f.saved.get(KEY), f.saved.get(KEY).contains("3;") && f.saved.get(KEY).contains("~5;"));
	}

	@Test
	public void forgottenStaysForgotten() throws Exception
	{
		SecondCopyFights f = giants().start();
		wrongStory(f.plugin.more.brain, 2090);
		wrongStory(f.plugin.more.brain, 7);
		f.kills(1, 1);
		assertNotNull(f.saved.get(KEY));
		java.lang.reflect.Method forget = KillPredictorPlugin.class.getDeclaredMethod("forget", int.class, int.class);
		forget.setAccessible(true);
		forget.invoke(f.plugin.more, f.kind(), 2090);
		f.plugin.onConfigChanged(changed(KEY, f.saved.get(KEY)));
		f.kills(2, 2);
		assertFalse(f.plugin.more.brain.misled.contains(2090));
		assertFalse(f.saved.get(KEY), f.saved.get(KEY).contains("2090"));
		assertTrue(f.saved.get(KEY).contains("~7;"));
	}

	@Test
	public void aNewProfileKeepsTheStopsAtItsFirstStart() throws Exception
	{
		SecondCopyFights f = giants().start();
		f.saved.clear();                                        // a new profile: nothing of the second copy in it yet
		f.saved.put("trusted", "v3;777=1000;");
		f.saved.put("earlyoff", Brain.SAVED_E1);
		wrongStory(f.plugin.more.brain, 2090);
		f.kills(1, 1);
		assertTrue(f.saved.get(KEY), f.saved.get(KEY).contains("~2090;"));
		assertFalse("the second copy never started here", f.saved.containsKey("plus.begun"));
		SecondCopyFights g = giants();
		g.saved.putAll(f.saved);
		g.start();
		assertTrue(g.saved.get(KEY), g.saved.get(KEY).contains("~2090;"));
		assertTrue(g.plugin.more.brain.misled.contains(2090));
	}
}
