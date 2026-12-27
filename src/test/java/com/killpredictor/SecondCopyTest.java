package com.killpredictor;

import com.google.inject.Guice;
import com.google.inject.Injector;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;
import javax.inject.Inject;
import net.runelite.api.Client;
import net.runelite.api.KeyCode;
import net.runelite.api.Menu;
import net.runelite.api.MenuAction;
import net.runelite.api.MenuEntry;
import net.runelite.api.Point;
import net.runelite.api.Skill;
import net.runelite.api.events.GameTick;
import net.runelite.api.events.MenuEntryAdded;
import net.runelite.api.events.StatChanged;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.eventbus.EventBus;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.events.ConfigChanged;
import net.runelite.client.game.NPCManager;
import net.runelite.client.game.NpcUtil;
import net.runelite.client.party.PartyService;
import net.runelite.client.party.WSClient;
import net.runelite.client.ui.overlay.OverlayManager;
import org.junit.After;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The second copy, which holds the early DEAD rules at Balanced: how it starts and stops, what reaches it, and that nothing it does can harm the first one. */
public class SecondCopyTest
{
	/** Injected fields the second copy goes without. Each one is used only by the first copy (see secondCopyIsNeverOnTheEventBus... and startUp). */
	private static final Set<String> LEFT_OUT = Set.of("overlayManager", "configManager", "overlay", "partyService", "wsClient");

	/** 60 HP, 1 HP back every 100 ticks, its XP bonus is one of the measured ones: the second copy marks its first kill, the first copy does not. */
	private static SecondCopyFights giants() { return new SecondCopyFights(2090, "Moss giant", 42, 60, 100); }

	/** 1 HP back every 20 ticks, its XP bonus was proven before: both copies mark it, not always the same ticks. */
	private static SecondCopyFights demons()
	{
		SecondCopyFights f = new SecondCopyFights(2025, "Greater demon", 92, 87, 20);
		f.saved.put("trusted", "v3;" + f.kind() + "=1000;");
		return f;
	}

	@After
	public void realTimeAgain() { KillPredictorPlugin.WALL = SecondCopyFights.REAL; }

	private static ConfigChanged setting(String key, String value)
	{
		ConfigChanged e = new ConfigChanged();
		e.setGroup(KillPredictorPlugin.GROUP);
		e.setKey(key);
		e.setNewValue(value);
		return e;
	}

	private static void level(SecondCopyFights f, KillPredictorConfig.HealMarks to)
	{
		doReturn(to).when(f.config).healMarks();
		f.plugin.onConfigChanged(setting("healMarks", to.name()));
	}

	@Test
	public void startsOnceAndAlwaysAtBalanced()
	{
		SecondCopyFights f = giants();
		doReturn(KillPredictorConfig.HealMarks.FAST).when(f.config).healMarks();
		f.start();
		KillPredictorPlugin more = f.plugin.more;
		assertNotNull(more);
		assertTrue(more.brain.plus);
		assertFalse(f.plugin.brain.plus);
		assertNull("no third copy", more.more);
		assertEquals(Brain.BALANCED, more.brain.healMode);
		assertEquals(Brain.FAST, f.plugin.brain.healMode);
		assertNull(more.party);
		assertNull(more.link);
		verify(f.overlays, times(1)).add(any());
		f.kills(2, 1);
		assertSame("the same one all the time", more, f.plugin.more);
	}

	@Test
	public void theOldSavedDataIsTakenOverOnce()
	{
		SecondCopyFights f = giants();
		f.saved.put("trusted", "v3;777=1000;");
		f.saved.put("progress", "v3;");
		f.start();
		assertEquals("1", f.saved.get("plus.begun"));
		assertEquals("v3;777=1000;", f.saved.get("plus.trusted"));
		assertTrue(f.plugin.more.brain.trusted.containsKey(777));
		f.plugin.shutDown();
		f.saved.put("trusted", "v3;778=1000;");              // what the first copy learns later stays its own
		f.start();
		assertTrue(f.plugin.brain.trusted.containsKey(778));
		assertFalse(f.plugin.more.brain.trusted.containsKey(778));
		assertTrue(f.plugin.more.brain.trusted.containsKey(777));
		// and the other way round: nothing of the second copy is written under the first one's keys
		f.plugin.more.brain.trusted.put(779, 1000);
		f.plugin.more.brain.onTrustChange.run();
		f.plugin.shutDown();
		assertTrue(f.saved.get("plus.trusted").contains("779=1000"));
		assertFalse(f.saved.get("trusted").contains("779"));
	}

	/** The overlay of a plugin, with what it writes and how often it draws a shape. */
	private static final class Screen
	{
		final KillPredictorOverlay overlay;
		final List<String> texts = new ArrayList<>();
		int hulls;

		Screen(SecondCopyFights f) { overlay = new KillPredictorOverlay(f.plugin, f.config); }

		void draw(SecondCopyFights f)
		{
			when(f.now.getConvexHull()).thenAnswer(i -> { hulls++; return new Rectangle(20, 60, 40, 40); });
			when(f.now.getCanvasTextLocation(any(Graphics2D.class), anyString(), anyInt())).thenAnswer(i -> { texts.add(i.getArgument(1)); return new Point(10, 30); });
			texts.clear();                                   // stubbing asks the mock too
			hulls = 0;
			Graphics2D g = new BufferedImage(120, 120, BufferedImage.TYPE_INT_ARGB).createGraphics();
			overlay.render(g);
			g.dispose();
		}
	}

	@Test
	public void theOverlayDrawsWhatBothCopiesSayAndNothingTwice()
	{
		int[] n = new int[3];
		for (int seed = 1; seed <= 12; seed++)
		{
			SecondCopyFights f = giants().start();
			Screen s = new Screen(f);
			f.everyTick = () -> {
				int idx = f.now.getIndex();
				s.draw(f);
				boolean dead = f.plugin.view().containsKey(idx) && f.plugin.shownDead(idx) && !f.now.isDead(), first = f.plugin.brain.predictedDead(idx);
				assertTrue("at most one text: " + s.texts, s.texts.size() <= 1);
				assertEquals(dead, s.texts.equals(List.of("DEAD")));
				assertEquals("one shape for one mark", dead ? 1 : 0, s.hulls);
				if (dead) n[first ? 0 : 1]++;
				if (first && !f.now.isDead()) assertTrue("no DEAD of the first copy is hidden", dead);
			};
			f.kills(4, seed);
			assertEquals(0, f.early());
		}
		assertTrue("marks only the second copy has: " + n[1], n[1] > 0);
		assertTrue("marks of the first copy: " + n[0], n[0] > 0);
	}

	/** Twelve kills: the ticks with a DEAD if there is no second copy. */
	private static List<String> alone(SecondCopyFights f)
	{
		f.start();
		f.plugin.more = null;
		f.kills(12, 5);
		assertFalse(f.shown.isEmpty());
		return f.shown;
	}

	@Test
	public void aFaultInAnEventLeavesTheFirstCopyWorking()
	{
		List<String> want = alone(demons());
		SecondCopyFights f = demons().start();
		NPCManager broken = mock(NPCManager.class);
		when(broken.getHealth(anyInt())).thenThrow(new IllegalStateException("made by the test"));
		f.plugin.more.npcManager = broken;
		f.kills(12, 5);
		assertNull("ended", f.plugin.more);
		assertEquals(want, f.shown);
	}

	@Test
	public void aFaultWhileAFrameReadsItLeavesTheFirstCopyWorking()
	{
		int later = 0;
		for (int seed = 1; seed <= 6; seed++)
		{
			SecondCopyFights first = demons().start(), f = demons();
			first.plugin.more = null;
			first.kills(6, seed);
			f.start();
			int[] at = {Integer.MAX_VALUE};
			f.everyTick = () -> {
				int idx = f.now.getIndex();
				if (at[0] < Integer.MAX_VALUE || !f.plugin.more.shownDead(idx) || f.now.isDead()) return;
				at[0] = f.tick;
				f.plugin.more.brain.shownAt = i -> { throw new IllegalStateException("made by the test"); };   // from now on, and a frame is the first to ask
				Screen s = new Screen(f);
				s.draw(f);
				assertNull("ended", f.plugin.more);
				assertEquals("one text, the first copy's: " + s.texts, 1, s.texts.size());
				assertEquals(f.plugin.brain.predictedDead(idx), s.texts.equals(List.of("DEAD")));
			};
			f.kills(6, seed);
			List<String> want = new ArrayList<>(first.shown), have = new ArrayList<>(f.shown);
			for (List<String> l : List.of(want, have)) l.removeIf(x -> Integer.parseInt(x.substring(0, x.indexOf(' '))) <= at[0]);
			assertEquals("from then on the marks of the first copy alone", want, have);
			later += have.size();
		}
		assertTrue("there were marks later: " + later, later > 0);
	}

	@Test
	public void aFaultAtTheEndStillStopsThePlugin()
	{
		SecondCopyFights f = giants().start();
		f.plugin.more.store = new Store()
		{
			@Override public String get(String k) { throw new IllegalStateException("made by the test"); }
			@Override public void set(String k, String v) { throw new IllegalStateException("made by the test"); }
		};
		f.plugin.more.brain.onTrustChange.run();             // something to write
		f.plugin.shutDown();
		assertNull(f.plugin.more);
		verify(f.overlays, times(1)).remove(any());
	}

	@Test
	public void onlyBalancedAsksTheSecondCopy()
	{
		for (KillPredictorConfig.HealMarks lv : new KillPredictorConfig.HealMarks[]{KillPredictorConfig.HealMarks.FAST, KillPredictorConfig.HealMarks.SAFEST})
		{
			int[] n = new int[2];
			for (int seed = 1; seed <= 12; seed++)
			{
				SecondCopyFights f = giants().start();
				level(f, lv);
				assertEquals("the second copy stays at Balanced", Brain.BALANCED, f.plugin.more.brain.healMode);
				assertNotNull(f.plugin.more.brain.clock);
				f.everyTick = () -> {
					int idx = f.now.getIndex();
					assertSame(f.plugin.brain.models, f.plugin.view());
					assertEquals(f.plugin.brain.shown(idx, false), f.plugin.shownDead(idx));
					if (f.plugin.more.shownDead(idx) && !f.plugin.shownDead(idx))
					{
						n[0]++;
						level(f, KillPredictorConfig.HealMarks.BALANCED);        // asked again at once
						if (f.plugin.shownDead(idx) && f.plugin.view().containsKey(idx)) n[1]++;
						level(f, lv);
					}
				};
				f.kills(4, seed);
			}
			assertTrue("it had something to say", n[0] > 0);
			assertEquals("back at Balanced it is shown", n[0], n[1]);
		}
	}

	@Test
	public void settingsAndForgetReachBothCopies()
	{
		SecondCopyFights f = giants().start();
		KillPredictorPlugin more = f.plugin.more;
		doReturn(false).when(f.config).learnBonus();
		f.plugin.onConfigChanged(setting("learnBonus", "false"));
		assertFalse(f.plugin.brain.learn || more.brain.learn);
		doReturn(true).when(f.config).detailLog();
		f.plugin.onConfigChanged(setting("detailLog", "true"));
		assertTrue(f.plugin.brain.debug && more.brain.debug);
		doReturn(false).when(f.config).detailLog();
		f.plugin.onConfigChanged(setting("detailLog", "false"));
		assertFalse(f.plugin.brain.debug || more.brain.debug);
		doReturn(true).when(f.config).inRaids();
		f.plugin.onConfigChanged(setting("inRaids", "true"));
		more.brain.raidOnlyCore = f.plugin.brain.raidOnlyCore = true;
		assertTrue(f.plugin.enabledHere() && more.enabledHere());
		more.brain.raidOnlyCore = f.plugin.brain.raidOnlyCore = false;
		// one kind: Shift + right-click
		f.kills(3, 1);
		for (KillPredictorPlugin p : new KillPredictorPlugin[]{f.plugin, more}) { p.brain.trusted.put(f.kind(), 1000); p.brain.trusted.put(555, 1000); }
		MenuEntry examine = mock(MenuEntry.class), added = mock(MenuEntry.class, org.mockito.Answers.RETURNS_SELF);
		when(examine.getNpc()).thenReturn(f.now);
		when(examine.getType()).thenReturn(MenuAction.EXAMINE_NPC);
		when(examine.getTarget()).thenReturn(f.name);
		Menu menu = mock(Menu.class);
		when(menu.createMenuEntry(-1)).thenReturn(added);
		when(f.client.getMenu()).thenReturn(menu);
		when(f.client.isKeyPressed(KeyCode.KC_SHIFT)).thenReturn(true);
		f.plugin.onMenuEntryAdded(new MenuEntryAdded(examine));
		verify(menu, times(1)).createMenuEntry(-1);          // one entry, not one per copy
		@SuppressWarnings("unchecked") ArgumentCaptor<Consumer<MenuEntry>> click = ArgumentCaptor.forClass(Consumer.class);
		verify(added).onClick(click.capture());
		click.getValue().accept(added);
		for (KillPredictorPlugin p : new KillPredictorPlugin[]{f.plugin, more})
		{
			assertFalse(p.brain.trusted.containsKey(f.kind()));
			assertTrue(p.brain.trusted.containsKey(555));
		}
		// everything
		more.brain.earlyOff.add(9);
		f.plugin.onConfigChanged(setting("forgetAll", "true"));
		assertTrue(f.plugin.brain.trusted.isEmpty() && more.brain.trusted.isEmpty() && more.brain.earlyOff.isEmpty());
		assertEquals("false", f.saved.get("forgetAll"));
		assertFalse(f.saved.containsKey("plus.forgetAll"));
		assertEquals("v3;", f.saved.get("trusted"));
		assertEquals("v3;", f.saved.get("plus.trusted"));
		assertEquals(Brain.SAVED_E1, f.saved.get("plus.earlyoff"));
	}

	@Test
	public void stoppingClearsItAndKeepsWhatItLearned()
	{
		SecondCopyFights f = giants().start();
		KillPredictorPlugin was = f.plugin.more;
		f.kills(6, 1);
		was.brain.trusted.put(4242, 1000);
		was.brain.onTrustChange.run();
		f.plugin.shutDown();
		assertNull(f.plugin.more);
		assertTrue(f.plugin.view().isEmpty());
		assertTrue(f.saved.get("plus.trusted").contains("4242=1000"));
		verify(f.overlays, times(1)).remove(any());
		f.plugin.startUp();                                  // RuneLite starts the same object again
		f.login();
		assertNotNull(f.plugin.more);
		assertNotSame(was, f.plugin.more);
		assertTrue(f.plugin.more.brain.trusted.containsKey(4242));
		f.kills(2, 3);
		assertNotNull("no fault", f.plugin.more);
	}

	/** As RuneLite does it: the plugin object is made by its constructor, a child injector fills its fields, only that object goes on the event bus. */
	@Test
	public void secondCopyIsNeverOnTheEventBusAndNeedsNoOtherInjectedField() throws Exception
	{
		SecondCopyFights f = giants();
		KillPredictorPlugin p = f.made();
		PartyService party = mock(PartyService.class);
		WSClient ws = mock(WSClient.class);
		NpcUtil util = mock(NpcUtil.class);
		when(util.isDying(any())).thenAnswer(i -> ((net.runelite.api.NPC) i.getArgument(0)).isDead());
		Injector in = Guice.createInjector(b -> {
			b.bind(Client.class).toInstance(f.client);
			b.bind(OverlayManager.class).toInstance(f.overlays);
			b.bind(NPCManager.class).toInstance(f.health);
			b.bind(ConfigManager.class).toInstance(mock(ConfigManager.class));
			b.bind(KillPredictorConfig.class).toInstance(f.config);
			b.bind(ClientThread.class).toInstance(f.thread);
			b.bind(NpcUtil.class).toInstance(util);
			b.bind(PartyService.class).toInstance(party);
			b.bind(WSClient.class).toInstance(ws);
			b.bind(KillPredictorPlugin.class).toInstance(p);
		});
		assertSame(p, in.getInstance(KillPredictorPlugin.class));
		f.plugin = p;
		p.startUp();
		EventBus bus = new EventBus();
		bus.register(p);
		Set<String> without = new TreeSet<>();
		int injected = 0;
		for (Field x : KillPredictorPlugin.class.getDeclaredFields())
		{
			if (x.getAnnotation(Inject.class) == null) continue;
			injected++;
			x.setAccessible(true);
			assertNotNull(x.getName(), x.get(p));
			if (x.get(p.more) == null) without.add(x.getName());
			else assertSame(x.getName(), x.get(p), x.get(p.more));
		}
		assertEquals(10, injected);
		assertEquals(new TreeSet<>(LEFT_OUT), without);
		// every event the plugin listens to is known here: handed on to the second copy, or meant for the first alone
		Set<String> alone = new TreeSet<>(), heard = new TreeSet<>();
		for (Method m : KillPredictorPlugin.class.getDeclaredMethods()) if (m.getAnnotation(Subscribe.class) != null) heard.add(m.getName());
		assertEquals(20, heard.size());
		for (String s : heard) if (s.matches("on(KpParty.*|User.*|PartyChanged|MenuEntryAdded)")) alone.add(s);
		assertEquals(6, alone.size());
		// the bus reaches the second copy once per event, through the first
		KillPredictorPlugin more = p.more;
		int[] seen = {0};
		more.store = new Store()
		{
			final Store was = more.store;
			@Override public String get(String k) { return was.get(k); }
			@Override public void set(String k, String v) { if (k.equals(KillPredictorPlugin.KEY_TRUSTED)) seen[0]++; was.set(k, v); }
			@Override public String getProfile(String k) { return was.getProfile(k); }
			@Override public void setProfile(String k, String v) { was.setProfile(k, v); }
		};
		more.brain.trusted.put(31, 1000);
		more.brain.onTrustChange.run();
		f.tick += KillPredictorPlugin.SAVE_TICKS;
		bus.post(new GameTick());
		assertEquals(1, seen[0]);
		// whole fights on the bus with the left out fields empty: no fault ended it, one overlay, one pair of party messages
		f.login();
		f.kills(4, 1);
		assertSame(more, p.more);
		verify(f.overlays, times(1)).add(any());
		verify(ws, times(2)).registerMessage(any());
		p.shutDown();
		verify(ws, times(2)).unregisterMessage(any());
		bus.unregister(p);
		bus.post(new StatChanged(Skill.HITPOINTS, 5_000_000, 99, 99));   // nobody listens any more
	}

	/** Party hits go out once: only the first copy has a party. */
	@Test
	public void partyHitsAreSentOnce()
	{
		SecondCopyFights f = giants().start();
		doReturn(true).when(f.config).partyShare();
		Map<Integer, Integer> hits = new HashMap<>();
		f.plugin.link = new KillPredictorPlugin.PartyLink()
		{
			@Override public boolean inParty() { return true; }
			@Override public long self() { return 1; }
			@Override public void send(net.runelite.client.party.messages.PartyMemberMessage m) { if (m instanceof KpPartyHit) hits.merge(((KpPartyHit) m).d, 1, Integer::sum); }
		};
		net.runelite.api.WorldView v = mock(net.runelite.api.WorldView.class);
		when(v.getId()).thenReturn(-1);
		Random r = new Random(4);
		f.everyTick = () -> when(f.now.getWorldView()).thenReturn(v);
		f.plugin.brain.trusted.put(f.kind(), 1000);
		f.plugin.more.brain.trusted.put(f.kind(), 1000);
		for (int k = 0; k < 4; k++) f.kill(10 + k, r);
		assertNotNull(f.plugin.party);
		assertNull(f.plugin.more.party);
		assertFalse("hits were sent", hits.isEmpty());
		for (Map.Entry<Integer, Integer> e : hits.entrySet()) assertEquals("tick " + e.getKey(), 1, (int) e.getValue());
	}
}
