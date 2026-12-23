package com.killpredictor;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.runelite.api.Client;
import net.runelite.api.KeyCode;
import net.runelite.api.Menu;
import net.runelite.api.MenuAction;
import net.runelite.api.MenuEntry;
import net.runelite.api.events.MenuEntryAdded;
import net.runelite.api.gameval.VarbitID;
import net.runelite.client.game.NPCManager;
import net.runelite.api.NPC;
import net.runelite.api.Player;
import net.runelite.api.Point;
import net.runelite.api.Skill;
import net.runelite.api.events.GameTick;
import net.runelite.api.events.StatChanged;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.config.Alpha;
import net.runelite.client.config.ConfigItem;
import net.runelite.client.config.ConfigSection;
import net.runelite.client.config.Range;
import net.runelite.client.events.ConfigChanged;
import net.runelite.client.ui.FontManager;
import org.junit.Before;
import org.junit.Test;

/**
 * Every setting of the panel: section, name, a one-sentence tooltip, the default and the saved key; and that a change
 * shows on the next frame (drawn into an image) or the next event, with no restart. Also: saved data in batches.
 */
public class SettingsTest
{
	static final Map<String, String[]> PANEL = new LinkedHashMap<>();

	static void row(String key, String section, String name, String def) { PANEL.put(key, new String[]{section, name, def}); }

	static
	{
		row("hpText", "hpSection", "Show HP", "NUMBER");
		row("font", "hpSection", "Font", "DEFAULT");
		row("textHeight", "hpSection", "Text height", "40");
		row("hpColor", "hpSection", "HP color", "ffffffff");
		row("pendingColor", "hpSection", "Pending color", "ffffff00");
		row("showProgress", "hpSection", "Show calibration progress", "true");
		row("markDead", "deadSection", "Mark predicted kills", "true");
		row("healMarks", "deadSection", "Kill marks on healing monsters", "BALANCED");   // 2026-12-13 owner: Balanced default
		row("deadStyle", "deadSection", "Marker style", "BOTH");
		row("highlightColour", "deadSection", "Highlight color", "4062aefd");
		row("outlineWidth", "deadSection", "Outline width", "2");
		row("deadColour", "deadSection", "Dead text color", "ffffffff");
		row("flashDead", "deadSection", "Flash", "false");
		row("markFade", "deadSection", "Marker fade", "0");
		row("menuTint", "deadSection", "Tint menu name", "false");
		row("inRaids", "whereSection", "Predict inside raids", "false");
		row("partyShare", "partySection", "Share hits with party", "false");
		row("partyMarks", "partySection", "Show party kill marks (experimental)", "false");
		row("learnBonus", "learnSection", "Learn unlisted monsters", "true");
		row("shiftForget", "learnSection", "Shift right-click Forget", "true");
		row("forgetAll", "learnSection", "Reset learned data", "false");
		row("detailLog", "troubleSection", "Detail log", "false");
	}

	static String str(Object v)
	{
		if (v instanceof Color) return String.format("%08x", ((Color) v).getRGB());
		if (v instanceof Enum) return ((Enum<?>) v).name();
		return String.valueOf(v);
	}

	KillPredictorConfig config;
	KillPredictorPlugin plugin;
	KillPredictorOverlay overlay;
	final Map<String, String> saved = new HashMap<>();
	final List<String> writes = new ArrayList<>();
	final List<Integer> zOffsets = new ArrayList<>();
	final List<String> texts = new ArrayList<>();
	int tick = 100;
	Font lastFont;

	@Before
	public void setUp()
	{
		System.setProperty("java.awt.headless", "true");
		config = mock(KillPredictorConfig.class, withSettings().defaultAnswer(CALLS_REAL_METHODS));
		Client client = mock(Client.class);
		when(client.isClientThread()).thenReturn(true);
		when(client.getTickCount()).thenAnswer(i -> tick);
		ClientThread ct = mock(ClientThread.class);
		doAnswer(i -> { ((Runnable) i.getArgument(0)).run(); return null; }).when(ct).invoke(any(Runnable.class));
		plugin = new KillPredictorPlugin();
		plugin.config = config;
		plugin.client = client;
		plugin.clientThread = ct;
		plugin.overlayManager = mock(net.runelite.client.ui.overlay.OverlayManager.class);
		plugin.store = new Store()
		{
			@Override public String get(String k) { return saved.get(k); }
			@Override public void set(String k, String v) { saved.put(k, v); writes.add(k); }
		};
		plugin.brain.countedSafest = true;          // 2026-12-13: these marks come from the counted rules (no core here)
		overlay = new KillPredictorOverlay(plugin, config);
	}

	NPC npc(int idx)
	{
		NPC n = mock(NPC.class);
		when(n.getIndex()).thenReturn(idx);
		when(n.getConvexHull()).thenReturn(new Rectangle(20, 60, 40, 40));
		when(n.getLogicalHeight()).thenReturn(100);
		when(n.getCanvasTextLocation(any(Graphics2D.class), anyString(), anyInt())).thenAnswer(i -> {
			texts.add(i.getArgument(1));
			zOffsets.add(i.getArgument(2));
			return new Point(10, 30);
		});
		return n;
	}

	BufferedImage frame()
	{
		zOffsets.clear();
		texts.clear();
		BufferedImage img = new BufferedImage(120, 120, BufferedImage.TYPE_INT_ARGB);
		Graphics2D g = img.createGraphics();
		g.setFont(FontManager.getRunescapeSmallFont().deriveFont(13f));     // stands in for the overlay's own font
		overlay.refresh();                                 // what onConfigChanged does when a setting changes
		overlay.render(g);
		lastFont = g.getFont();
		g.dispose();
		return img;
	}

	static boolean has(BufferedImage img, Color c, int x0, int y0, int x1, int y1)
	{
		for (int y = y0; y < y1; y++)
			for (int x = x0; x < x1; x++)
			{
				Color p = new Color(img.getRGB(x, y), true);
				if (p.getAlpha() > 0 && Math.abs(p.getRed() - c.getRed()) <= 2 && Math.abs(p.getGreen() - c.getGreen()) <= 2
					&& Math.abs(p.getBlue() - c.getBlue()) <= 2 && Math.abs(p.getAlpha() - c.getAlpha()) <= 2) return true;
			}
		return false;
	}

	@Test
	public void everySettingHasItsSectionNameTooltipAndDefault() throws Exception
	{
		Map<String, String> sections = new HashMap<>();
		for (java.lang.reflect.Field f : KillPredictorConfig.class.getDeclaredFields())
		{
			ConfigSection cs = f.getAnnotation(ConfigSection.class);
			if (cs != null) sections.put((String) f.get(null), cs.name() + (cs.closedByDefault() ? " (closed)" : " (open)"));
		}
		assertEquals(Map.of("hpSection", "HP text (open)", "deadSection", "Dead marker (open)", "whereSection", "Where it works (closed)",
			"learnSection", "Learning (closed)", "troubleSection", "Troubleshooting (closed)", "partySection", "Party (closed)"), sections);
		int items = 0;
		for (Method m : KillPredictorConfig.class.getDeclaredMethods())
		{
			ConfigItem ci = m.getAnnotation(ConfigItem.class);
			if (ci == null) continue;
			items++;
			String[] want = PANEL.get(ci.keyName());
			assertNotNull("in the table: " + ci.keyName(), want);
			assertFalse(ci.keyName(), ci.hidden());
			assertEquals(ci.keyName(), want[0], ci.section());
			assertEquals(ci.keyName(), want[1], ci.name());
			String d = ci.description();
			assertTrue(ci.keyName() + ": " + d, !d.isEmpty() && d.endsWith(".") && Character.isUpperCase(d.charAt(0)));
			assertFalse(ci.keyName(), ci.name().contains("colour") || d.contains("colour"));
			assertEquals(ci.keyName(), want[2], str(m.invoke(config)));
		}
		assertEquals(PANEL.size(), items);
		assertTrue(KillPredictorConfig.class.getMethod("forgetAll").getAnnotation(ConfigItem.class).warning().length() > 0);
		Range h = KillPredictorConfig.class.getMethod("textHeight").getAnnotation(Range.class), o = KillPredictorConfig.class.getMethod("outlineWidth").getAnnotation(Range.class);
		assertTrue(h.min() == 0 && h.max() == 100 && o.min() == 0 && o.max() == 4);
		Range fd = KillPredictorConfig.class.getMethod("markFade").getAnnotation(Range.class);
		assertTrue(fd.min() == 0 && fd.max() == 30);
		assertNotNull(KillPredictorConfig.class.getMethod("highlightColour").getAnnotation(Alpha.class));
		// option names saved by earlier versions still load
		for (String n : new String[]{"OFF", "NUMBER", "PERCENT", "BOTH"}) KillPredictorConfig.HpText.valueOf(n);
		for (String n : new String[]{"OUTLINE", "TEXT", "BOTH"}) KillPredictorConfig.DeadStyle.valueOf(n);
	}

	@Test
	public void changesShowOnTheNextFrame()
	{
		int kind = 1000555;
		Model m = new Model(kind, 30, 30);
		m.pend.add(new Pending(10, 13, 1, true, false, 100));
		plugin.brain.models.put(1, m);
		plugin.npcs.put(1, npc(1));
		doReturn(true).when(config).inRaids();          // no varbits to read in this test
		BufferedImage img = frame();
		assertTrue(texts.toString(), texts.size() == 1 && texts.get(0).startsWith("20"));
		assertEquals(Integer.valueOf(140), zOffsets.get(0));
		assertEquals(13, lastFont.getSize());           // RuneLite default: the overlay's own font is left alone
		assertTrue(has(img, Color.YELLOW, 0, 0, 120, 60));
		doReturn(KillPredictorConfig.HpText.BOTH).when(config).hpText();
		doReturn(75).when(config).textHeight();
		doReturn(new Color(0, 200, 100)).when(config).pendingColor();
		doReturn(KillPredictorConfig.TextFont.BOLD).when(config).font();
		img = frame();
		assertTrue(texts.toString(), texts.get(0).startsWith("20 (67%)"));
		assertEquals(Integer.valueOf(175), zOffsets.get(0));
		assertEquals(FontManager.getRunescapeBoldFont(), lastFont);
		assertTrue(has(img, new Color(0, 200, 100), 0, 0, 120, 60));
		m.pend.clear();
		m.hp = 20;
		doReturn(new Color(250, 120, 0)).when(config).hpColor();
		assertTrue(has(frame(), new Color(250, 120, 0), 0, 0, 120, 60));
		doReturn(KillPredictorConfig.HpText.OFF).when(config).hpText();
		frame();
		assertTrue(texts.isEmpty());
		doReturn(KillPredictorConfig.HpText.NUMBER).when(config).hpText();
		frame();
		assertTrue(texts.toString(), texts.get(0).matches("20 calibrating"));
		doReturn(false).when(config).showProgress();
		frame();
		assertEquals("20", texts.get(0));
		// DEAD: a checked monster type, one hit of 30 in the air on its 30 HP
		plugin.brain.trusted.put(kind, 1000);
		m.hp = 30;
		m.pend.add(new Pending(30, 40, 2, true, false, 100));
		assertTrue(plugin.brain.predictedDead(1));
		img = frame();
		Color hl = config.highlightColour();
		assertEquals(List.of("DEAD"), texts);
		assertTrue(has(img, Color.WHITE, 0, 0, 120, 60));
		assertTrue(has(img, hl, 30, 70, 50, 90));
		assertTrue(has(img, new Color(hl.getRed(), hl.getGreen(), hl.getBlue(), 255), 18, 58, 22, 102));
		doReturn(0).when(config).outlineWidth();
		assertFalse(has(frame(), new Color(hl.getRed(), hl.getGreen(), hl.getBlue(), 255), 18, 58, 22, 102));
		doReturn(KillPredictorConfig.DeadStyle.TEXT).when(config).deadStyle();
		doReturn(new Color(255, 0, 0)).when(config).deadColour();
		img = frame();
		assertTrue(texts.equals(List.of("DEAD")) && !has(img, hl, 30, 70, 50, 90) && has(img, new Color(255, 0, 0), 0, 0, 120, 60));
		doReturn(KillPredictorConfig.DeadStyle.OUTLINE).when(config).deadStyle();
		img = frame();
		assertTrue(texts.isEmpty() && has(img, hl, 30, 70, 50, 90));
		doReturn(true).when(config).flashDead();
		assertEquals(0, Look.of(config, 0).fill.getAlpha());
		assertTrue(Look.of(config, 200).fill.getAlpha() >= 0xA0);
		doReturn(false).when(config).markDead();
		frame();
		assertTrue(texts.toString(), texts.size() == 1 && texts.get(0).startsWith("0"));
	}

	@Test
	public void markerFadeAndMenuTint()
	{
		// a marked monster: a checked type, one hit of 30 in the air on its 30 HP
		int kind = 1000560;
		Model m = new Model(kind, 30, 30);
		m.pend.add(new Pending(30, 40, 2, true, false, 100));
		plugin.brain.models.put(1, m);
		plugin.brain.trusted.put(kind, 1000);
		NPC n = npc(1);
		plugin.npcs.put(1, n);
		doReturn(true).when(config).inRaids();
		doReturn(KillPredictorConfig.DeadStyle.TEXT).when(config).deadStyle();
		long[] now = {50_000};
		plugin.millis = () -> now[0];
		// Marker fade 0 (default): full strength for as long as it is marked
		frame(); now[0] += 60_000;
		BufferedImage img = frame();
		assertTrue(texts.equals(List.of("DEAD")) && has(img, Color.WHITE, 0, 0, 120, 60));
		// Marker fade 4: full at first, about half at 2 s, gone at 4 s; a new mark starts over
		doReturn(4).when(config).markFade();
		overlay.markSince.clear();
		frame();
		now[0] += 2_000;
		assertEquals(0.5, KillPredictorOverlay.fade(now[0] - 2_000, now[0], 4), 1e-9);
		frame();
		assertEquals(List.of("DEAD"), texts);
		now[0] += 2_000;
		frame();
		assertTrue(texts.toString(), texts.isEmpty());
		assertEquals(1.0, KillPredictorOverlay.fade(0, 99_999, 0), 1e-9);
		assertEquals(0.0, KillPredictorOverlay.fade(0, 5_000, 4), 1e-9);
		plugin.brain.models.remove(1);
		frame();
		assertTrue(overlay.markSince.isEmpty());
		plugin.brain.models.put(1, m);
		// Tint menu name: only the leading color of the target changes, nothing is added or moved
		MenuEntry attack = mock(MenuEntry.class);
		when(attack.getNpc()).thenReturn(n);
		when(attack.getType()).thenReturn(MenuAction.NPC_SECOND_OPTION);
		when(attack.getTarget()).thenReturn("<col=ffff00>Guard<col=ff00>  (level-21)");
		doReturn(new Color(255, 40, 40)).when(config).deadColour();
		plugin.onMenuEntryAdded(new MenuEntryAdded(attack));
		verify(attack, never()).setTarget(anyString());           // off by default on the Hub
		doReturn(true).when(config).menuTint();
		plugin.onMenuEntryAdded(new MenuEntryAdded(attack));
		verify(attack).setTarget("<col=ff2828>Guard<col=ff00>  (level-21)");
		verify(plugin.client, never()).getMenu();
		assertEquals("<col=ff2828>Cow", KillPredictorPlugin.tint("Cow", new Color(255, 40, 40)));
		assertEquals("<col=ff9040>Coins<col=ffffff> -> <col=ff2828>Guard", KillPredictorPlugin.tint("<col=ff9040>Coins<col=ffffff> -> <col=ffff00>Guard", new Color(255, 40, 40)));
		// a monster not marked, or marks off: untouched
		MenuEntry other = mock(MenuEntry.class);
		NPC n2 = npc(2);
		plugin.npcs.put(2, n2);
		when(other.getNpc()).thenReturn(n2);
		when(other.getType()).thenReturn(MenuAction.NPC_SECOND_OPTION);
		when(other.getTarget()).thenReturn("<col=ffff00>Cow");
		plugin.onMenuEntryAdded(new MenuEntryAdded(other));
		verify(other, never()).setTarget(anyString());
		doReturn(false).when(config).markDead();
		MenuEntry again = mock(MenuEntry.class);
		when(again.getNpc()).thenReturn(n);
		when(again.getType()).thenReturn(MenuAction.NPC_SECOND_OPTION);
		when(again.getTarget()).thenReturn("<col=ffff00>Guard");
		plugin.onMenuEntryAdded(new MenuEntryAdded(again));
		verify(again, never()).setTarget(anyString());
	}

	@Test
	public void handlersApplySettingsAtOnce()
	{
		ConfigChanged e = new ConfigChanged();
		e.setGroup(KillPredictorPlugin.GROUP);
		doReturn(KillPredictorConfig.HealMarks.BALANCED).when(config).healMarks();
		e.setKey("healMarks");
		plugin.onConfigChanged(e);
		assertTrue(plugin.brain.healMode == Brain.BALANCED && plugin.brain.clock != null);
		doReturn(KillPredictorConfig.HealMarks.SAFEST).when(config).healMarks();
		plugin.onConfigChanged(e);
		assertTrue(plugin.brain.healMode == Brain.SAFEST && plugin.brain.clock == null);
		// the detail log only logs: at Safest no healing clock runs
		doReturn(true).when(config).detailLog();
		e.setKey("detailLog");
		plugin.onConfigChanged(e);
		assertTrue(plugin.brain.debug && plugin.brain.clock == null);
		// Balanced switched on in the middle of a fight: the clock starts with the next fight, no fault
		plugin.brain.models.put(2, new Model(1000556, 40, 40));
		doReturn(KillPredictorConfig.HealMarks.BALANCED).when(config).healMarks();
		e.setKey("healMarks");
		plugin.onConfigChanged(e);
		assertTrue(plugin.brain.clock != null);
		plugin.brain.tick(101);
		plugin.brain.splat(2, 1000556, 40, 40, 16, 7, true, 101);
		plugin.brain.bar(2, 20, 30);
		plugin.brain.tick(102);
		plugin.brain.bar(2, 0, 30);
		plugin.brain.remove(2);
		assertNull(plugin.brain.clockFault);
		doReturn(false).when(config).detailLog();
		e.setKey("detailLog");
		plugin.onConfigChanged(e);
		assertFalse(plugin.brain.debug);
		doReturn(false).when(config).learnBonus();
		e.setKey("learnBonus");
		plugin.onConfigChanged(e);
		assertFalse(plugin.brain.learn);
		// Reset learned data: forgotten at once, unticks itself
		plugin.brain.trusted.put(1000557, 1000);
		e.setKey("forgetAll");
		e.setNewValue("true");
		plugin.onConfigChanged(e);
		assertTrue(plugin.brain.trusted.isEmpty());
		assertEquals("false", saved.get("forgetAll"));
		assertEquals("v3;", saved.get("trusted"));
		// another plugin's setting of the same name changes nothing
		ConfigChanged other = new ConfigChanged();
		other.setGroup("someoneelse");
		other.setKey("learnBonus");
		doReturn(true).when(config).learnBonus();
		plugin.onConfigChanged(other);
		assertFalse(plugin.brain.learn);
	}

	@Test
	public void shiftForgetAndRaidsApplyAtOnce()
	{
		Client client = plugin.client;
		// Predict inside raids: off leaves Chambers to raid plugins, on predicts there too
		// (the raid detection is coreTick's, varbits or a raid NPC in view: the same one the marks use)
		when(client.getVarbitValue(VarbitID.RAIDS_CLIENT_INDUNGEON)).thenReturn(1);
		plugin.brain.raidOnlyCore = true;
		assertFalse(plugin.enabledHere());
		doReturn(true).when(config).inRaids();
		ConfigChanged raids = new ConfigChanged();
		raids.setGroup("killpredictor");
		raids.setKey("inRaids");
		plugin.onConfigChanged(raids);
		assertTrue(plugin.enabledHere());
		// Shift right-click Forget on a monster type the plugin knows
		NPC n = npc(5);
		when(n.getId()).thenReturn(777);
		when(n.getName()).thenReturn("Guard");
		when(n.getCombatLevel()).thenReturn(20);
		plugin.npcManager = mock(NPCManager.class);
		when(plugin.npcManager.getHealth(777)).thenReturn(22);
		int kind = KillPredictorPlugin.kindKey(777, "Guard", 20, 22, null);
		plugin.brain.trusted.put(kind, 1000);
		MenuEntry examine = mock(MenuEntry.class), added = mock(MenuEntry.class, org.mockito.Answers.RETURNS_SELF);
		when(examine.getNpc()).thenReturn(n);
		Menu menu = mock(Menu.class);
		when(menu.createMenuEntry(-1)).thenReturn(added);
		when(client.getMenu()).thenReturn(menu);
		when(client.isKeyPressed(KeyCode.KC_SHIFT)).thenReturn(true);
		MenuEntryAdded ev = new MenuEntryAdded(examine);
		when(examine.getType()).thenReturn(MenuAction.EXAMINE_NPC);
		when(examine.getTarget()).thenReturn("Guard");
		doReturn(false).when(config).shiftForget();
		plugin.onMenuEntryAdded(ev);
		verify(client, never()).getMenu();
		doReturn(true).when(config).shiftForget();
		plugin.onMenuEntryAdded(ev);
		org.mockito.ArgumentCaptor<java.util.function.Consumer<MenuEntry>> click = org.mockito.ArgumentCaptor.forClass(java.util.function.Consumer.class);
		verify(added).onClick(click.capture());
		click.getValue().accept(added);
		assertFalse("forgotten", plugin.brain.trusted.containsKey(kind));
	}

	@Test
	public void savedDataIsWrittenInBatches()
	{
		plugin.startUp();
		writes.clear();
		plugin.brain.trusted.put(1000558, 1000);
		plugin.brain.onTrustChange.run();
		assertTrue(writes.isEmpty());
		tick = 200;
		plugin.onGameTick(new GameTick());
		assertTrue(saved.get("trusted").contains("1000558=1000"));
		writes.clear();
		plugin.brain.trusted.put(1000559, 1000);
		plugin.brain.onTrustChange.run();
		tick = 210;
		plugin.onGameTick(new GameTick());
		assertTrue(writes.isEmpty());
		plugin.onClientShutdown(null);
		assertTrue(saved.get("trusted").contains("1000559=1000"));
	}

	private Player prepareTarget(NPC target)
	{
		Player player = mock(Player.class);
		when(plugin.client.getLocalPlayer()).thenReturn(player);
		when(player.getInteracting()).thenReturn(target);
		plugin.npcManager = mock(NPCManager.class);
		when(plugin.npcManager.getHealth(anyInt())).thenReturn(60);
		plugin.startUp();
		plugin.onStatChanged(new StatChanged(Skill.HITPOINTS, 1000, 99, 99));
		plugin.onStatChanged(new StatChanged(Skill.STRENGTH, 1000, 99, 99));
		plugin.onGameTick(new GameTick());
		tick++;
		return player;
	}

	private void attack()
	{
		plugin.onStatChanged(new StatChanged(Skill.HITPOINTS, 1004, 99, 99));
		plugin.onStatChanged(new StatChanged(Skill.STRENGTH, 1012, 99, 99));
	}

	@Test
	public void reusedIndexCannotTransferAnXpDrop()
	{
		NPC old = npc(7), next = npc(7);
		// The previous tick already showed the new life. Only the XP event saw the old one.
		Player player = prepareTarget(next);
		when(player.getInteracting()).thenReturn(old);
		attack();
		when(player.getInteracting()).thenReturn(next);
		plugin.onGameTick(new GameTick());
		assertFalse(plugin.npcs.containsKey(7));
	}

	@Test
	public void confirmedDeathAllowsTheNextTarget()
	{
		NPC old = npc(7), next = npc(8);
		when(next.getHealthRatio()).thenReturn(-1);
		when(old.isDead()).thenReturn(true);
		Player player = prepareTarget(old);
		when(player.getInteracting()).thenReturn(next);
		attack();
		plugin.onGameTick(new GameTick());
		assertSame(next, plugin.npcs.get(8));
	}

	@Test
	public void visibleWoundKeepsSwitchProtection()
	{
		NPC old = npc(7), next = npc(8);
		when(old.isDead()).thenReturn(true);
		when(next.getHealthRatio()).thenReturn(18);
		Player player = prepareTarget(old);
		when(player.getInteracting()).thenReturn(next);
		attack();
		plugin.onGameTick(new GameTick());
		assertFalse(plugin.npcs.containsKey(8));
	}

	@Test
	public void trackedTargetWithHiddenBarKeepsSwitchProtection()
	{
		NPC old = npc(7), next = npc(8);
		when(old.isDead()).thenReturn(true);
		when(next.getHealthRatio()).thenReturn(-1);
		Player player = prepareTarget(old);
		plugin.npcs.put(8, next);
		when(player.getInteracting()).thenReturn(next);
		attack();
		plugin.onGameTick(new GameTick());
		assertFalse(plugin.brain.models.containsKey(8));
	}

	@Test
	public void emptyBarAndDeathOnAttackTickAreInsufficient()
	{
		NPC old = npc(7), next = npc(8);
		when(next.getHealthRatio()).thenReturn(-1);
		Player player = prepareTarget(old);
		when(player.getInteracting()).thenReturn(next);
		attack();
		when(old.isDead()).thenReturn(true);
		plugin.onGameTick(new GameTick());
		assertFalse(plugin.npcs.containsKey(8));
	}

	@Test
	public void livingTargetTwoTicksAgoStillBlocksDrop()
	{
		NPC old = npc(7), next = npc(8);
		when(next.getHealthRatio()).thenReturn(-1);
		Player player = prepareTarget(old);
		when(player.getInteracting()).thenReturn(next);
		plugin.onGameTick(new GameTick());
		tick++;
		attack();
		plugin.onGameTick(new GameTick());
		assertFalse(plugin.npcs.containsKey(8));
	}

	@Test
	public void revivalRestoresSwitchProtection()
	{
		NPC old = npc(7), next = npc(8);
		when(next.getHealthRatio()).thenReturn(-1);
		when(old.isDead()).thenReturn(true);
		Player player = prepareTarget(old);
		when(old.isDead()).thenReturn(false);
		when(player.getInteracting()).thenReturn(next);
		attack();
		plugin.onGameTick(new GameTick());
		assertFalse(plugin.npcs.containsKey(8));
	}
}
