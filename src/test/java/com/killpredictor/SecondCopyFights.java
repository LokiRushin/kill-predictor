package com.killpredictor;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.IntSupplier;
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
import net.runelite.client.ui.overlay.OverlayManager;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

/** Whole melee fights through the plugin's own event handlers with a mocked client: one monster at a time, a whip, 1 HP back every so many ticks. For the tests of the second copy. */
class SecondCopyFights
{
	static final int WHIP = 4151, MAX_HIT = 25;

	final Map<Skill, Integer> xp = new EnumMap<>(Skill.class);
	final Map<String, String> saved = new HashMap<>();
	final Client client = mock(Client.class);
	final Player player = mock(Player.class);
	final OverlayManager overlays = mock(OverlayManager.class);
	final KillPredictorConfig config = mock(KillPredictorConfig.class, withSettings().defaultAnswer(CALLS_REAL_METHODS));
	final ClientThread thread = mock(ClientThread.class);
	final NPCManager health = mock(NPCManager.class);
	final List<String> shown = new ArrayList<>();            // "tick index right|early", every tick a DEAD is shown at its end
	KillPredictorPlugin plugin;
	boolean friend;                                          // h-review2: another player hits it in the tick of my XP
	Runnable everyTick = () -> { };
	int tick = 100, tenths, strength;
	NPC now;                                                 // the monster I fight

	final int id, level, max, period;
	final String name;

	SecondCopyFights(int id, String name, int level, int max, int period)
	{
		this.id = id; this.name = name; this.level = level; this.max = max; this.period = period;
		xp.put(Skill.HITPOINTS, 1_000_000);
		xp.put(Skill.STRENGTH, 1_000_000);
		when(client.isClientThread()).thenReturn(true);
		when(client.getTickCount()).thenAnswer(i -> tick);
		when(client.getLocalPlayer()).thenReturn(player);
		when(client.getSkillExperience(any(Skill.class))).thenAnswer(i -> xp.getOrDefault((Skill) i.getArgument(0), 0));
		ItemContainer worn = mock(ItemContainer.class);
		when(worn.getItem(anyInt())).thenAnswer(i -> new Item(WHIP, 1));
		when(client.getItemContainer(anyInt())).thenReturn(worn);
		EnumComposition styles = mock(EnumComposition.class);
		when(styles.getIntValue(anyInt())).thenReturn(1);
		when(styles.getIntVals()).thenReturn(new int[]{1, 2, 3, 4});
		when(client.getEnum(anyInt())).thenReturn(styles);
		StructComposition style = mock(StructComposition.class);
		when(style.getStringValue(anyInt())).thenReturn("Aggressive");
		when(client.getStructComposition(anyInt())).thenReturn(style);
		when(health.getHealth(anyInt())).thenReturn(max);
		doAnswer(i -> { ((Runnable) i.getArgument(0)).run(); return null; }).when(thread).invoke(any(Runnable.class));
	}

	static final IntSupplier REAL = KillPredictorPlugin.WALL;

	/** The fields RuneLite would inject. */
	KillPredictorPlugin made()
	{
		KillPredictorPlugin.WALL = () -> tick * 30;          // a slow test machine is no lost tick
		KillPredictorPlugin p = new KillPredictorPlugin();
		p.config = config;
		p.client = client;
		p.clientThread = thread;
		p.overlayManager = overlays;
		p.npcManager = health;
		p.store = new Store()
		{
			@Override public String get(String k) { return saved.get(k); }
			@Override public void set(String k, String v) { saved.put(k, v); }
		};
		return p;
	}

	SecondCopyFights start()
	{
		plugin = made();
		plugin.startUp();
		login();
		return this;
	}

	void login()
	{
		plugin.onStatChanged(new StatChanged(Skill.HITPOINTS, xp.get(Skill.HITPOINTS), 99, 99));
		plugin.onStatChanged(new StatChanged(Skill.STRENGTH, xp.get(Skill.STRENGTH), 99, 99));
		plugin.onGameTick(new GameTick());
		tick++;
	}

	int kind() { return KillPredictorPlugin.kindKey(id, name, level, max, KillPredictorPlugin.bonusOf(id, level)); }

	private static Hitsplat mine(int amount)
	{
		Hitsplat h = mock(Hitsplat.class);
		when(h.getHitsplatType()).thenReturn(amount == 0 ? 12 : 16);
		when(h.getAmount()).thenReturn(amount);
		when(h.isMine()).thenReturn(true);
		return h;
	}

	/** From full HP to its death, an attack every four ticks that lands one tick after its XP. The XP names no more than the HP the monster has then, a heal of that tick included. */
	void kill(int index, Random r)
	{
		int[] hp = {max};
		boolean[] hurt = {false};
		int phase = r.nextInt(period);
		NPC n = mock(NPC.class);
		now = n;
		when(n.getIndex()).thenReturn(index);
		when(n.getId()).thenReturn(id);
		when(n.getName()).thenReturn(name);
		when(n.getCombatLevel()).thenReturn(level);
		when(n.isDead()).thenAnswer(i -> hp[0] <= 0);
		when(n.getHealthScale()).thenAnswer(i -> hurt[0] ? 30 : -1);
		when(n.getHealthRatio()).thenAnswer(i -> !hurt[0] ? -1 : hp[0] <= 0 ? 0 : 1 + 29 * hp[0] / max);
		plugin.onNpcSpawned(new NpcSpawned(n));
		when(player.getInteracting()).thenReturn(n);
		int air = 0;
		for (int start = tick + 2, gone = -1; gone < 0 || tick < gone; tick++)
		{
			if (hp[0] > 0 && hp[0] < max && Math.floorMod(tick, period) == phase) hp[0]++;
			if (air > 0)
			{
				hp[0] -= Math.min(air, hp[0]);
				hurt[0] = true;
				HitsplatApplied e = new HitsplatApplied();
				e.setActor(n);
				e.setHitsplat(mine(air));
				plugin.onHitsplatApplied(e);
				air = 0;
				if (hp[0] <= 0) gone = tick + 3;
			}
			if (friend && hp[0] > 12 && tick > start && (tick - start) % 4 == 0)
			{
				int d = 1 + r.nextInt(6);
				hp[0] -= d; hurt[0] = true;
				Hitsplat o = mock(Hitsplat.class);
				when(o.getHitsplatType()).thenReturn(17); when(o.getAmount()).thenReturn(d); when(o.isMine()).thenReturn(false);
				HitsplatApplied oe = new HitsplatApplied(); oe.setActor(n); oe.setHitsplat(o);
				plugin.onHitsplatApplied(oe);
			}
			if (hp[0] > 0 && tick >= start && (tick - start) % 4 == 0)
			{
				air = Math.min(hp[0], r.nextInt(MAX_HIT + 1));
				if (air > 0)
				{
					int hpWas = tenths / 10, was = strength / 10;
					tenths += Hits.tenths(air, 1000);
					strength += 40 * air;
					give(Skill.STRENGTH, strength / 10 - was);
					give(Skill.HITPOINTS, tenths / 10 - hpWas);
				}
			}
			plugin.onGameTick(new GameTick());
			if (hp[0] > 0 && plugin.view().containsKey(index) && plugin.shownDead(index))
			{
				// it dies if my hit still covers its HP when it lands, a heal of that tick included
				int then = hp[0] + (hp[0] < max && Math.floorMod(tick + 1, period) == phase ? 1 : 0);
				shown.add(tick + " " + index + (air >= then ? " right" : " early"));
			}
			everyTick.run();
		}
		plugin.onNpcDespawned(new NpcDespawned(n));
	}

	private void give(Skill s, int more)
	{
		if (more == 0) return;
		xp.merge(s, more, Integer::sum);
		plugin.onStatChanged(new StatChanged(s, xp.get(s), 99, 99));
	}

	void kills(int n, long seed)
	{
		Random r = new Random(seed);
		for (int k = 0; k < n; k++) kill(10 + k, r);
	}

	long early() { return shown.stream().filter(s -> s.endsWith("early")).count(); }
}
