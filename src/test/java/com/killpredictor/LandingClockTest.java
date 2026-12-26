package com.killpredictor;

import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import net.runelite.api.Client;
import net.runelite.api.EnumComposition;
import net.runelite.api.Hitsplat;
import net.runelite.api.Item;
import net.runelite.api.ItemContainer;
import net.runelite.api.NPC;
import net.runelite.api.Player;
import net.runelite.api.Skill;
import net.runelite.api.StructComposition;
import net.runelite.api.events.GameTick;
import net.runelite.api.events.HitsplatApplied;
import net.runelite.api.events.NpcDespawned;
import net.runelite.api.events.NpcSpawned;
import net.runelite.api.events.StatChanged;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.game.NPCManager;
import org.junit.Before;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

/**
 * Melee weapons that hit twice in one attack (sulphur blades, glacial temotli, earthbound tecpatl, Torag's hammers): one XP drop names the sum, two splats show the parts, exactly one tick after the XP. No DEAD may
 * rest on a hit that has landed already. Whole fights through the plugin's own event handlers, a mocked client, no healing, a monster type whose XP bonus is known.
 */
public class LandingClockTest
{
	private static final int NPC_ID = 787, LEVEL = 80, BONUS = 1025, MAX = 60, WHIP = 4151;
	private static final int RIGHT_AFTER_A_SWAP = 278;
	private static final int RIGHT_WITH_A_WHIP = 21;             // 1.0.1 in the same fights
	private static final String NAME = "Test monster";
	private static final int[] TWO_HITS = {29084, 29889, 30957, 4747};

	private final Map<Skill, Integer> xp = new EnumMap<>(Skill.class);
	private final Map<String, String> saved = new HashMap<>();
	private KillPredictorPlugin plugin;
	private Client client;
	private Player player;
	private int tick, weapon, tenths, strength, right, premature;

	@Before
	public void setUp()
	{
		client = mock(Client.class);
		player = mock(Player.class);
		tick = 100; weapon = WHIP; tenths = 0; strength = 0; right = 0; premature = 0;
		xp.put(Skill.HITPOINTS, 1_000_000);
		xp.put(Skill.STRENGTH, 1_000_000);
		when(client.isClientThread()).thenReturn(true);
		when(client.getTickCount()).thenAnswer(i -> tick);
		when(client.getLocalPlayer()).thenReturn(player);
		when(client.getSkillExperience(any(Skill.class))).thenAnswer(i -> xp.getOrDefault((Skill) i.getArgument(0), 0));
		ItemContainer worn = mock(ItemContainer.class);
		when(worn.getItem(anyInt())).thenAnswer(i -> new Item(weapon, 1));
		when(client.getItemContainer(anyInt())).thenReturn(worn);
		EnumComposition styles = mock(EnumComposition.class);
		when(styles.getIntValue(anyInt())).thenReturn(1);
		when(styles.getIntVals()).thenReturn(new int[]{1, 2, 3, 4});
		when(client.getEnum(anyInt())).thenReturn(styles);
		StructComposition style = mock(StructComposition.class);
		when(style.getStringValue(anyInt())).thenReturn("Aggressive");
		when(client.getStructComposition(anyInt())).thenReturn(style);
		ClientThread ct = mock(ClientThread.class);
		doAnswer(i -> { ((Runnable) i.getArgument(0)).run(); return null; }).when(ct).invoke(any(Runnable.class));
		plugin = new KillPredictorPlugin();
		plugin.config = mock(KillPredictorConfig.class, withSettings().defaultAnswer(CALLS_REAL_METHODS));
		plugin.client = client;
		plugin.clientThread = ct;
		plugin.overlayManager = mock(net.runelite.client.ui.overlay.OverlayManager.class);
		plugin.npcManager = mock(NPCManager.class);
		when(plugin.npcManager.getHealth(anyInt())).thenReturn(MAX);
		plugin.store = new Store()
		{
			@Override public String get(String k) { return saved.get(k); }
			@Override public void set(String k, String v) { saved.put(k, v); }
		};
		plugin.startUp();
		plugin.onStatChanged(new StatChanged(Skill.HITPOINTS, 1_000_000, 99, 99));
		plugin.onStatChanged(new StatChanged(Skill.STRENGTH, 1_000_000, 99, 99));
		plugin.onGameTick(new GameTick());
		tick++;
	}

	private static Hitsplat mine(int amount)
	{
		Hitsplat h = mock(Hitsplat.class);
		when(h.getHitsplatType()).thenReturn(amount == 0 ? 12 : 16);
		when(h.getAmount()).thenReturn(amount);
		when(h.isMine()).thenReturn(true);
		return h;
	}

	/** One monster from full HP to its death, an attack every four ticks. Each tick's DEAD is held against what can still land. */
	private void kill(int index, boolean twice, Random r)
	{
		int[] hp = {MAX};
		boolean[] hurt = {false};
		NPC n = mock(NPC.class);
		when(n.getIndex()).thenReturn(index);
		when(n.getId()).thenReturn(NPC_ID);
		when(n.getName()).thenReturn(NAME);
		when(n.getCombatLevel()).thenReturn(LEVEL);
		when(n.isDead()).thenAnswer(i -> hp[0] <= 0);
		when(n.getHealthScale()).thenAnswer(i -> hurt[0] ? 30 : -1);
		when(n.getHealthRatio()).thenAnswer(i -> !hurt[0] ? -1 : hp[0] <= 0 ? 0 : 1 + 29 * hp[0] / MAX);
		plugin.onNpcSpawned(new NpcSpawned(n));
		when(player.getInteracting()).thenReturn(n);
		int a = 0, b = 0;                                    // my attack in the air: its two parts
		for (int start = tick + 2, gone = -1; gone < 0 || tick < gone; tick++)
		{
			if (a + b > 0)                                   // it lands one tick after its XP
			{
				for (int part : twice ? new int[]{a, b} : new int[]{a})
				{
					hp[0] -= part;
					hurt[0] = true;
					HitsplatApplied e = new HitsplatApplied();
					e.setActor(n);
					e.setHitsplat(mine(part));
					plugin.onHitsplatApplied(e);
				}
				a = b = 0;
				if (hp[0] <= 0) gone = tick + 3;
			}
			if (hp[0] > 0 && tick >= start && (tick - start) % 4 == 0)
			{
				a = Math.min(hp[0], r.nextInt(twice ? 13 : 25));
				b = twice ? Math.min(hp[0] - a, r.nextInt(13)) : 0;
				if (a + b > 0)
				{
					int hpWas = tenths / 10, was;
					tenths += Hits.tenths(a, BONUS) + Hits.tenths(b, BONUS);
					was = strength / 10;                       // every skill keeps its hidden tenths
					strength += 40 * a * BONUS / 1000 + 40 * b * BONUS / 1000;
					int str = xp.get(Skill.STRENGTH) + strength / 10 - was;
					xp.put(Skill.STRENGTH, str);
					plugin.onStatChanged(new StatChanged(Skill.STRENGTH, str, 99, 99));
					int all = xp.get(Skill.HITPOINTS) + tenths / 10 - hpWas;
					xp.put(Skill.HITPOINTS, all);
					plugin.onStatChanged(new StatChanged(Skill.HITPOINTS, all, 99, 99));
				}
			}
			plugin.onGameTick(new GameTick());
			if (hp[0] > 0 && plugin.brain.predictedDead(index))
			{
				if (a + b >= hp[0]) right++;
				else premature++;
			}
		}
		plugin.onNpcDespawned(new NpcDespawned(n));
	}

	@Test
	public void noDeadRestsOnAHitThatHasLanded()
	{
		int good = 0, bad = 0;
		for (int w : TWO_HITS)
			for (int seed = 1; seed <= 6; seed++)
			{
				setUp();
				int kind = KillPredictorPlugin.kindKey(NPC_ID, NAME, LEVEL, MAX, KillPredictorPlugin.bonusOf(NPC_ID, LEVEL));
				plugin.brain.trusted.put(kind, BONUS);           // the XP bonus of this type has been checked before
				weapon = w;
				Random r = new Random(seed);
				for (int k = 0; k < 6; k++) kill(10 + k, true, r);
				good += right;
				bad += premature;
			}
		assertEquals("ticks with a premature DEAD (1.0.1 shows some in these fights), right ones: " + good, 0, bad);
	}

	@Test
	public void theRightMarksStayAfterASwapToTwoHits()
	{
		int good = 0, bad = 0;
		for (int w : TWO_HITS)
			for (int seed = 1; seed <= 25; seed++)
			{
				setUp();
				int kind = KillPredictorPlugin.kindKey(NPC_ID, NAME, LEVEL, MAX, KillPredictorPlugin.bonusOf(NPC_ID, LEVEL));
				plugin.brain.trusted.put(kind, BONUS);
				weapon = w;
				Random r = new Random(seed);
				for (int k = 0; k < 6; k++) kill(10 + k, k > 2, r);   // three kills with single hits, three with two hits
				good += right;
				bad += premature;
			}
		assertEquals("ticks with a premature DEAD", 0, bad);       // 1.0.1: 1
		assertEquals("ticks with a right DEAD, the same as in 1.0.1", RIGHT_AFTER_A_SWAP, good);
	}

	@Test
	public void aSingleHitWeaponIsMarkedAsBefore()
	{
		int good = 0, bad = 0;
		for (int seed = 1; seed <= 6; seed++)
		{
			setUp();                                         // nothing known: the type is learned on the way
			Random r = new Random(seed);
			for (int k = 0; k < 10; k++) kill(10 + k, false, r);
			good += right;
			bad += premature;
		}
		assertEquals("ticks with a premature DEAD", 0, bad);
		assertEquals("ticks with a right DEAD, the same as in 1.0.1", RIGHT_WITH_A_WHIP, good);
	}
}
