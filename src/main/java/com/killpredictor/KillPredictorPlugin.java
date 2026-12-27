package com.killpredictor;

import com.google.inject.Provides;
import java.awt.Color;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.inject.Inject;
import net.runelite.api.Actor;
import net.runelite.api.Client;
import net.runelite.api.EnumComposition;
import net.runelite.api.EnumID;
import net.runelite.api.EquipmentInventorySlot;
import net.runelite.api.Experience;
import net.runelite.api.GameState;
import net.runelite.api.Hitsplat;
import net.runelite.api.Item;
import net.runelite.api.ItemContainer;
import net.runelite.api.KeyCode;
import net.runelite.api.MenuAction;
import net.runelite.api.NPC;
import net.runelite.api.NPCComposition;
import net.runelite.api.ParamID;
import net.runelite.api.Player;
import net.runelite.api.Projectile;
import net.runelite.api.Skill;
import net.runelite.api.StructComposition;
import net.runelite.api.WorldType;
import net.runelite.api.WorldView;
import net.runelite.api.coords.LocalPoint;
import net.runelite.api.coords.WorldPoint;
import net.runelite.api.events.AnimationChanged;
import net.runelite.api.events.FakeXpDrop;
import net.runelite.api.events.ItemContainerChanged;
import net.runelite.api.events.GameStateChanged;
import net.runelite.api.events.GameTick;
import net.runelite.api.events.HitsplatApplied;
import net.runelite.api.events.InteractingChanged;
import net.runelite.api.events.MenuEntryAdded;
import net.runelite.api.events.NpcChanged;
import net.runelite.api.events.NpcDespawned;
import net.runelite.api.events.NpcSpawned;
import net.runelite.api.events.ProjectileMoved;
import net.runelite.api.events.StatChanged;
import net.runelite.api.gameval.AnimationID;
import net.runelite.api.gameval.InventoryID;
import net.runelite.api.gameval.ItemID;
import net.runelite.api.gameval.NpcID;
import net.runelite.api.gameval.SpotanimID;
import net.runelite.api.gameval.VarPlayerID;
import net.runelite.api.gameval.VarbitID;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.events.ClientShutdown;
import net.runelite.client.events.ConfigChanged;
import net.runelite.client.events.PartyChanged;
import net.runelite.client.game.NPCManager;
import net.runelite.client.game.NpcUtil;
import net.runelite.client.party.PartyService;
import net.runelite.client.party.WSClient;
import net.runelite.client.party.events.UserJoin;
import net.runelite.client.party.events.UserPart;
import net.runelite.client.party.messages.PartyMemberMessage;
import net.runelite.client.plugins.Plugin;
import net.runelite.client.plugins.PluginDescriptor;
import net.runelite.client.ui.overlay.OverlayManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Kill Predictor: the monster's estimated HP once your hit lands, and a DEAD mark the moment your killing hit is
 * decided, before the hitsplat shows.
 *
 * How: the game grants Hitpoints XP when an attack is decided (4/3 XP per damage, times a per-monster bonus) and the
 * XP drop reaches the client before the hitsplat. The client sees whole XP only, so {@link Decoder} tracks the hidden
 * tenths and takes the lowest damage that fits. {@link Brain} (no client code, so the tests replay whole fights
 * through it) checks every monster type against its real hitsplats before it marks anything, tracks the HP, and stays
 * silent where it cannot be sure. This class feeds it the client's events; {@link KillPredictorOverlay} draws.
 *
 * Credits: the XP bonus table is from the OSRS Wiki, with Instant Damage Calculator (geeckon, BSD-2-Clause) where the
 * wiki is blank (see README). The idea of predicting deaths from XP drops is the one Raids Death Indicator uses inside
 * raids; the code here is new. Health-bar bounds follow RuneLite's opponent-info formula.
 */
@PluginDescriptor(
	name = "Kill Predictor",
	description = "Estimated monster HP and kill marks, read from the Hitpoints XP your hits already gave",
	tags = {"hp", "health", "death", "dead", "kill", "xp", "predict", "indicator"}
)
public class KillPredictorPlugin extends Plugin
{
	static final String GROUP = "killpredictor";
	private static final Logger log = LoggerFactory.getLogger(KillPredictorPlugin.class);
	// area weapons: chinchompas, and the bows whose arrow bounces on to more monsters (Venator, Hallowfell)
	private static final int[] AOE_WEAPONS = {ItemID.CHINCHOMPA_CAPTURED, ItemID.CHINCHOMPA_BIG_CAPTURED, ItemID.CHINCHOMPA_BLACK,
		ItemID.VENATOR_BOW, ItemID.VENATOR_BOW_UNCHARGED, ItemID.VENATOR_BOW_ORNAMENT, ItemID.VENATOR_BOW_ORNAMENT_UNCHARGED,
		ItemID.ROTTEN_VENATOR_BOW, ItemID.HALLOWFELL};
	// rings whose recoil hits back the tick after I am hit (Brain.taken)
	private static final int[] RECOIL_RINGS = {ItemID.RING_OF_RECOIL, ItemID.ZENYTE_RING_ENCHANTED_RECOIL, ItemID.NZONE_ZENYTE_RING_ENCHANTED_RECOIL,
		ItemID.SW_ZENYTE_RING_ENCHANTED_RECOIL, ItemID.PVPA_ZENYTE_RING_ENCHANTED_RECOIL};
	private static final int AOE_ANIM = AnimationID.ZAROS_VERTICAL_CASTING;     // ancient burst / barrage
	// several splats per attack (scythes, dual macuahuitl, claws for their special): XP is floored per splat
	private static final int[] MULTI_HIT = {ItemID.SCYTHE_OF_VITUR, ItemID.SCYTHE_OF_VITUR_UNCHARGED, ItemID.SCYTHE_OF_VITUR_OR,
		ItemID.SCYTHE_OF_VITUR_UNCHARGED_OR, ItemID.SCYTHE_OF_VITUR_BL, ItemID.SCYTHE_OF_VITUR_UNCHARGED_BL, ItemID.DUAL_MACUAHUITL,
		ItemID.DRAGON_CLAWS, ItemID.BR_DRAGON_CLAWS, ItemID.BONE_CLAWS, ItemID.TORMENTED_SYNAPSE, ItemID.TONALZTICS_OF_RALOS_CHARGED,
		ItemID.DARKBOW, ItemID.DARKBOW_GREEN, ItemID.DARKBOW_BLUE, ItemID.DARKBOW_YELLOW, ItemID.DARKBOW_WHITE};   // two arrows
	// Safest's single-hit certificate (one attack, one hitsplat; a special attack is excluded on its own): an unlisted
	// weapon gives no Safest mark from the core
	static final int[] SINGLE_HIT = {ItemID.ABYSSAL_WHIP, ItemID.ABYSSAL_TENTACLE, ItemID.GHRAZI_RAPIER, ItemID.OSMUMTENS_FANG,
		ItemID.INQUISITORS_MACE, ItemID.ABYSSAL_BLUDGEON, ItemID.ABYSSAL_DAGGER, ItemID.DRAGON_SCIMITAR, ItemID.DRAGON_LONGSWORD,
		ItemID.RUNE_SCIMITAR, ItemID.TWISTED_BOW, ItemID.ACB, ItemID.DRAGONHUNTER_XBOW, ItemID.XBOWS_CROSSBOW_RUNITE,
		ItemID.XBOWS_CROSSBOW_DRAGON, ItemID.ZARYTE_XBOW, ItemID.TOXIC_BLOWPIPE_LOADED, ItemID.MAGIC_SHORTBOW, ItemID.DRAGONHUNTER_LANCE,
		ItemID.ELDER_MAUL, ItemID.SOULREAPER, ItemID.DRAGON_WARHAMMER, ItemID.ZAMORAK_HASTA, ItemID.LEAFBLADED_BATTLEAXE,
		ItemID.DRAGON_DAGGER, ItemID.DRAGON_MACE, ItemID.RUNE_LONGSWORD, ItemID.HEAVY_BALLISTA, ItemID.LIGHT_BALLISTA,
		ItemID.NOXIOUS_HALBERD, ItemID.SARADOMIN_SWORD, ItemID.GRANITE_MAUL, ItemID.VOIDWAKER,
		ItemID.DRAGON_BATTLEAXE, ItemID.HUNTING_CROSSBOW_SUNLIGHT, ItemID.TUMEKENS_SHADOW};

	/** One attack, one hitsplat? Safest: only a certified weapon; Balanced / Fast: anything off the multi-hit / area lists. */
	static boolean singleCert(int weapon, boolean safest)
	{
		if (in(MULTI_HIT, weapon) || in(AOE_WEAPONS, weapon)) return false;
		return !safest || in(SINGLE_HIT, weapon) || in(StyleXp.POWERED_STAVES, weapon);
	}
	private static final int MAX_XP = Experience.MAX_SKILL_XP;
	private static final Skill[] OTHER_COMBAT = {Skill.ATTACK, Skill.STRENGTH, Skill.DEFENCE, Skill.RANGED, Skill.MAGIC};

	/**
	 * may this Hitpoints XP drop be put on the target it was seen with? Decided at the end of its tick,
	 * when the whole tick is known (the order of events inside a tick is not). Returns null = predict; "aoe" / "raid" =
	 * decode it but queue no hit (the old rules: an area weapon in single-way combat hits one monster, raids are left to
	 * raid plugins); anything else = the drop cannot be put on one monster: skip it and start the hidden tenths over.
	 * tgtDrop: the target's NPC index when the drop came (-1 none), tgtEnd: at the end of this tick, tgt1 / tgt2: at the
	 * end of the last tick and the one before (-1 none). magic: Magic XP came this tick (any spell or powered staff).
	 */
	static String silence(boolean leagueOrDeadman, boolean maxed, int tgtDrop, int tgtEnd, int tgt1, int tgt2, boolean spec,
		boolean multiWay, boolean magic, boolean magicMaxed, boolean aoeWeapon, boolean multiHitWeapon, boolean aoeAnim, boolean inRaid)
	{
		if (leagueOrDeadman) return "world";            // XP multipliers: the decoded damage would be k times too big
		if (maxed) return "200m";                       // 200M XP: the drop is cut short, no hidden tenths
		if (tgtDrop < 0) return "notarget";
		if (spec) return "spec";                        // special attacks: several splats, XP floored per splat, odd rules
		for (int t : new int[]{tgtEnd, tgt1, tgt2})
			if (t >= 0 && t != tgtDrop) return "switch";  // target changed this tick or the last: the drop may be the old one's
		if (multiWay && (magic || magicMaxed || aoeWeapon || multiHitWeapon || aoeAnim))
			return "area";                              // multi-way: one drop for several monsters (barrage, chins, scythe);
		                                                // magic counts as area unless it is known not to be (no way to tell)
		if (aoeWeapon || aoeAnim) return "aoe";
		if (inRaid) return "raid";
		return null;
	}

	@Inject Client client;
	@Inject OverlayManager overlayManager;
	@Inject NPCManager npcManager;
	@Inject private ConfigManager configManager;
	@Inject KillPredictorConfig config;
	@Inject private KillPredictorOverlay overlay;
	@Inject ClientThread clientThread;
	@Inject private NpcUtil npcUtil;
	@Inject private PartyService partyService;
	@Inject private WSClient wsClient;                  // registers the two party message types

	/**
	 * Seen dead = RuneLite's NpcUtil.isDying (it knows the monsters whose bar empties in a phase change, and the ones
	 * that die without an empty bar); isDead() where it is not injected (tests).
	 */
	boolean dying(NPC n)
	{
		return npcUtil != null ? npcUtil.isDying(n) : n.isDead();
	}

	/*
	 * Party damage sharing (PartyLedger). party = null unless "Share hits with party" is on and I am in a RuneLite party
	 * (and nothing in it threw: a fault switches it off). It never writes what the solo rules read; its marks show only with
	 * "Show party kill marks (experimental)". Messages arrive on the websocket thread and are handed to the client thread.
	 * link: the party service behind a seam (tests swap in their own).
	 */
	interface PartyLink
	{
		boolean inParty();
		long self();
		void send(PartyMemberMessage m);
	}

	PartyLink link;
	PartyLedger party;
	RuntimeException partyFault;
	private int helloAt = -1;
	private final java.util.Set<Pending> shared = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());

	private void ps(Runnable r)
	{
		if (party == null) return;
		try { r.run(); }
		catch (RuntimeException e) { log.warn("Kill Predictor: party sharing stopped", e); party = null; partyFault = e; }
	}

	/** On the client thread, every tick: the ledger exists while sharing is on and I am in a party. */
	void updateParty()
	{
		boolean want = false;
		try { want = link != null && partyFault == null && config.partyShare() && link.inParty(); }
		catch (RuntimeException e) { partyFault = e; }
		if (want && party == null)
		{
			party = new PartyLedger(l -> { if (brain.debug) log.debug("KPDBG {}", l); });
			helloAt = -1; shared.clear();
		}
		else if (!want && party != null) { party = null; shared.clear(); }
	}

	/** Party sharing works where the solo marks do (raids with "Predict inside raids"). */
	private boolean partyHere()
	{
		return enabledHere();
	}

	private static int wvId(NPC n)
	{
		WorldView v = n == null ? null : n.getWorldView();
		return v == null ? Integer.MIN_VALUE : v.getId();
	}

	/** The id of the NPC at index i of world view wv as my client has it; -1 if none, dying or not my tracked one. */
	private int resolve(int wv, int i)
	{
		if (wv == Integer.MIN_VALUE) return -1;
		WorldView v = client.getWorldView(wv);
		NPC there = v == null ? null : v.npcs().byIndex(i);
		if (there == null || dying(there)) return -1;
		NPC t = npcs.get(i);
		if (t != null && t != there) return -1;
		if (indexOwners(i) != 1) return -1;               // an index two views share is ambiguous
		return there.getId();
	}

	private void send(PartyMemberMessage m)
	{
		try { link.send(m); }
		catch (RuntimeException e) { if (brain.debug) log.debug("KPDBG psend-failed {}", e.toString()); }
	}

	@Subscribe
	public void onKpPartyHit(KpPartyHit m)
	{
		clientThread.invokeLater(() -> partyHit(m));
	}

	@Subscribe
	public void onKpPartyHello(KpPartyHello m)
	{
		clientThread.invokeLater(() -> partyHello(m));
	}

	@Subscribe
	public void onUserJoin(UserJoin e)
	{
		clientThread.invokeLater(() -> partyEvent("join", -1));
	}

	@Subscribe
	public void onUserPart(UserPart e)
	{
		long id = e.getMemberId();
		clientThread.invokeLater(() -> partyEvent("part", id));
	}

	@Subscribe
	public void onPartyChanged(PartyChanged e)
	{
		clientThread.invokeLater(() -> { party = null; shared.clear(); });   // made again next tick
	}

	/** Client thread: a teammate's hit (my own echo skipped). */
	void partyHit(KpPartyHit m)
	{
		if (party == null || link == null || m.getMemberId() == link.self()) return;
		int now = client.getTickCount(), raw = partyHere() ? resolve(m.wv, m.i) : -1;
		NPC there = raw < 0 ? null : client.getWorldView(m.wv).npcs().byIndex(m.i);
		if (there != null && partyActor.get(m.i) != null && partyActor.get(m.i) != there) ps(() -> party.gone(m.i, now));
		if (there != null) partyActor.put(m.i, there); else partyActor.remove(m.i);
		ps(() -> party.hit(m.getMemberId(), m.v, m.w, raw, m.i, m.n, m.lo, m.hi, m.d, m.e, client.getWorld(), now));
		partyAudit(m.i, now);
	}

	void partyHello(KpPartyHello m)
	{
		if (party == null || link == null || m.getMemberId() == link.self()) return;
		int now = client.getTickCount();
		ps(() -> party.hello(m.getMemberId(), m.v, m.w, m.t, client.getWorld(), now));
	}

	void partyEvent(String why, long member)
	{
		if (party == null) return;
		int now = client.getTickCount();
		if (why.equals("part")) ps(() -> party.part(member, now));
		ps(() -> party.reset(why, now));
		helloAt = -1;                                      // re-send the hello at once
	}

	/** Other players (not me) whose target is this NPC. */
	private int others(NPC n)
	{
		Player me = client.getLocalPlayer();
		WorldView v = n.getWorldView();
		if (v == null) v = client.getTopLevelWorldView();
		Iterable<? extends Player> ps = v != null ? v.players() : null;
		int k = 0;
		if (ps != null) for (Player p : ps) if (p != null && p != me && p.getInteracting() == n) k++;
		return k;
	}

	private void partyAudit(int idx, int now)
	{
		NPC n = npcs.get(idx);
		if (party == null || n == null || !brain.models.containsKey(idx) || !partyHere()) return;
		if (partyActor.get(idx) != null && partyActor.get(idx) != n) return;   // identity at evaluation
		if (indexOwners(idx) != 1) return;                 // the index unique over every view now
		int o = others(n);
		boolean solo = brain.predictedDead(idx);
		ps(() -> party.evaluate(idx, brain, o, solo, now));
	}

	/** After brain.bar / brain.hud: a bound lowered (void), or the NPC seen dying. */
	private void partyBar(int idx, NPC n, int[] b0, String why)
	{
		int now = client.getTickCount();
		if (n != null && dying(n)) { ps(() -> party.dead(idx, now)); return; }
		int[] b1 = brain.bound(idx);
		if (b0 != null && b1 != null && (b1[0] < b0[0] || b1[1] < b0[1])) ps(() -> party.lowered(idx, now, why));
	}

	/** End of my tick: send my new hits and the hello, age the ledger, judge every tracked NPC. */
	private void partyTick(int now)
	{
		if (party == null) return;
		partyScope(now);                                   // scope changes end the party episodes
		boolean here = partyHere(), fighting = false;
		shared.removeIf(p -> now - p.tick > 1);            // only this tick's and the last tick's hits can still be sent
		for (Model m : brain.models.values())
		{
			if (!m.pend.isEmpty()) fighting = true;
			NPC npc = npcs.get(m.idx);
			for (Pending p : m.pend)
			{
				if (now - p.tick > 1 || p.tick > now || !shared.add(p) || !here || npc == null || wvId(npc) == Integer.MIN_VALUE || !brain.shareable(m, p)
					|| !brain.boundOk(m.idx) || indexOwners(m.idx) != 1) continue;   // identity on send
				KpPartyHit h = new KpPartyHit();
				h.v = PartyLedger.V; h.w = client.getWorld(); h.wv = wvId(npc); h.t = now; h.i = m.idx; h.n = npc.getId();
				h.a = now - m.born; h.lo = p.amount; h.hi = Math.max(p.amount, p.hi); h.d = p.tick;
				h.e = p.tick + (brain.clock != null && p.fc != null ? brain.clock.flightBound(p.fc) : Brain.PENDING_TICKS);
				h.f = p.exact ? 1 : 0;
				send(h);
				if (brain.debug) log.debug("KPDBG psend idx={} npc={} lo={} hi={} d={} e={} t={}", h.i, h.n, h.lo, h.hi, h.d, h.e, now);
			}
		}
		Player me = client.getLocalPlayer();
		Actor tg = me == null ? null : me.getInteracting();
		if (tg instanceof NPC && npcs.get(((NPC) tg).getIndex()) == tg) fighting = true;
		if (here && fighting && (helloAt < 0 || now - helloAt >= PartyLedger.HELLO_EVERY || now < helloAt))
		{
			helloAt = now;
			KpPartyHello h = new KpPartyHello();
			h.v = PartyLedger.V; h.w = client.getWorld(); h.t = now;
			send(h);
		}
		ps(() -> party.tick(now));
		for (Integer idx : new ArrayList<>(brain.models.keySet())) partyAudit(idx, now);
	}

	/** The local player (the overlay's predicted hit splat over me). */
	Player localPlayer() { return client.getLocalPlayer(); }

	/*
	 * Lost ticks: a gap of 45 client cycles or more between two game ticks is a late tick (the next ones come early) or a burst that brought two server ticks as one. After two more ticks the sum tells.
	 */
	private int lastCycle = -1, lagSum, lagWatch;
	static java.util.function.IntSupplier WALL = () -> (int) (System.nanoTime() / 20_000_000L);   // real time in steps of 20 ms; tests put their own in

	/** The early DEAD rules live in a second copy with its own learned data. This one keeps to the proven rules at every level, whatever the other one learned. */
	KillPredictorPlugin more;

	private boolean asked() { return more != null && brain.healMode == Brain.BALANCED && !brain.raidOnlyCore; }

	/** The monster of an index: mine, or one only the second copy reads (this one reads no spell in multi-way combat). */
	NPC npcOf(int idx)
	{
		NPC n = npcs.get(idx);
		return n != null || !asked() ? n : more.npcs.get(idx);
	}

	/** What the overlay goes through: my own monsters, and those the second copy says are DEAD. */
	Map<Integer, Model> view()
	{
		if (!asked() || !config.markDead()) return brain.models;
		Map<Integer, Model> v = null;
		for (Map.Entry<Integer, Model> e : more.brain.models.entrySet())
			if (more != null && !e.getValue().unreliable && moreSays(e.getKey())) { if (v == null) v = new HashMap<>(brain.models); v.put(e.getKey(), e.getValue()); }
		return v == null ? brain.models : v;
	}

	/** A fault in the second copy ends it, never the first one (like the party). */
	private void plus(Runnable r)
	{
		if (more == null) return;
		try { r.run(); }
		catch (RuntimeException e) { log.warn("Kill Predictor: added rules stopped", e); more = null; }
	}

	static List<String> takenOver() { return Arrays.asList(KEY_TRUSTED, KEY_PROGRESS, KEY_HP, KEY_CLOCK, KEY_CARRY, KEY_RECOVERY, KEY_PRIOR, KEY_SAFE, KEY_EARLY); }

	/** Made by hand, not by Guice: it gets only the fields it needs. It is never registered on the event bus, draws nothing and has no party (startUp returns before them): this copy hands it every event. */
	private void startMore()
	{
		if (brain.plus) return;
		Store base = store;
		more = new KillPredictorPlugin();
		more.client = client; more.npcManager = npcManager; more.config = config; more.clientThread = clientThread; more.npcUtil = npcUtil;
		more.brain.plus = true;
		if (base.get("plus.begun") == null)                // once: it starts from what was learned before there was a second copy
		{
			for (String k : takenOver()) { String v = base.get(k); if (v != null && base.get("plus." + k) == null) base.set("plus." + k, v); }   // a new settings profile may already hold stops
			base.set("plus.begun", "1");
		}
		more.store = new Store()
		{
			@Override public String get(String k) { String v = base.get("plus." + k); return v != null || takenOver().contains(k) ? v : base.get(k); }
			@Override public void set(String k, String v) { if (!k.equals("forgetAll")) base.set("plus." + k, v); }
			@Override public String getProfile(String k) { String v = base.getProfile("plus." + k); return v == null ? base.getProfile(k) : v; }
			@Override public void setProfile(String k, String v) { base.setProfile("plus." + k, v); }
		};
		plus(() -> more.startUp());
	}

	private final Map<Integer, Model> begun = new HashMap<>();       // marks of the second copy that began with an added rule

	private boolean moreSays(int idx)
	{
		boolean[] says = {false};
		plus(() -> says[0] = moreMarks(idx));
		return says[0];
	}

	private boolean moreMarks(int idx)
	{
		Model m = more.brain.models.get(idx);
		if (m == null || !more.shownDead(idx) || brain.bonusFor(m.npcId) != more.brain.bonusFor(m.npcId)) { begun.remove(idx); return false; }
		if (!m.added && begun.get(idx) != m && !more.brain.storySafe(m)) return false;   // its own rules and the landing rule only where the clock stories agree
		begun.put(idx, m);
		return true;
	}

	/** What the overlay and the menu tint show as dead. */
	boolean shownDead(int idx)
	{
		if (asked() && more.npcs.get(idx) == npcOf(idx) && moreSays(idx)) return true;
		// one gate (Brain.shown): Safest shows only the core's current verdicts, raids no party marks; a party mark only on
		// the very NPC the teammate's hit was resolved to (view + actor)
		return brain.shown(idx, party != null && cPartyMarks && party.showing(idx) && partyActor.get(idx) != null
			&& partyActor.get(idx) == npcs.get(idx) && indexOwners(idx) == 1);
	}

	/** The NPC object each party index was resolved to (a twin in another view is another monster). */
	private final Map<Integer, NPC> partyActor = new HashMap<>();
	private String partyScope = "";

	/** A party scope change (level, raid, the setting): episodes judged under the old one end now. */
	private void partyScope(int now)
	{
		String sc = brain.healMode + "/" + brain.raidOnlyCore + "/" + cPartyMarks;
		if (sc.equals(partyScope)) return;
		boolean had = !partyScope.isEmpty();
		partyScope = sc;
		if (had && party != null) { ps(() -> party.reset("scope", now)); partyActor.clear(); }
	}

	/** An index now holds another NPC object (another view, a respawn): the old one's party episode and counted model end. */
	private void replaced(int idx, NPC now)
	{
		moved(idx, now);
		NPC old = npcs.get(idx);
		if (old == null || old == now) return;
		int tk = client.getTickCount();
		if (party != null) ps(() -> party.gone(idx, tk));
		partyActor.remove(idx);
		brain.changed(idx);
	}

	/** NPCs at this index over every world view (an index two views share is ambiguous). */
	private int indexOwners(int i)
	{
		WorldView top = client.getTopLevelWorldView();
		if (top == null) return 1;
		int n = 0;
		java.util.ArrayDeque<WorldView> q = new java.util.ArrayDeque<>();
		q.add(top);
		while (!q.isEmpty())
		{
			WorldView v = q.poll();
			if (v.npcs() != null && v.npcs().byIndex(i) != null) n++;
			if (v.worldViews() != null) for (WorldView sub : v.worldViews()) if (sub != null) q.add(sub);
		}
		return n;
	}

	final Brain brain = new Brain(BonusTable.BONUS);
	java.util.function.LongSupplier millis = System::currentTimeMillis;   // the overlay's clock (Marker fade); tests set their own
	final Map<Integer, NPC> npcs = new HashMap<>();             // NPC index -> the monster
	{ brain.shownAt = i -> npcs.get(i); }                        // the proven marks only on the NPC shown at that index

	/*
	 * The proven core (SafeCore) behind "Safest": it follows my target and my drops' targets (at most CORE_TRACK NPCs)
	 * and marks only when every world that fits what was seen dies. Safest assumes RuneLite's max HP only where it
	 * cannot scale (no raid NPC, no group-scaled boss) or the boss HUD's own max; inside raids nothing is marked.
	 */
	static final int CORE_TRACK = 32;
	/** The default regen period the core may assume: 1 HP per 100 ticks (Mod Ash; rsmod and LostCity agree). */
	static final int REGEN_DEFAULT = 100;
	static final String KEY_SAFE = "safebad";
	private static final String[] SCALING = {"the nightmare", "nex", "the hueycoatl", "eldric the ice king", "branda the fire queen", "zalcano"};
	private static final Set<Integer> RAID_IDS = new HashSet<>(Arrays.asList(8339,8340,8341,8359,8360,8361,8362,8363,8364,8365,8370,14707,14708,14709,16640,16641,16659,16660,16661,16662,16663,16667,16684,16687,
		16643,16644,16645,16646,16647,16648,16650,16652,16653,16665,16673,16674,16675,16676,16677));   // the rest of the Fractured Archive
	private final Map<NPC, Boolean> coreTracked = new LinkedHashMap<>();
	private String lastSafe = "";
	private int coreHudNpc = -1, coreHudHp = -1, coreHudMax = -1;
	private boolean coreMaxed;
	private int lastXp = -1;
	private String lastProgress = "", lastHp = "";
	// the saved data, written in batches (every SAVE_TICKS ticks while something changed, and at logout, hop,
	// plugin stop and client exit), never on every hit. Forget and reset are written at once.
	static final int SAVE_TICKS = 50;
	static final String KEY_TRUSTED = "trusted", KEY_PROGRESS = "progress", KEY_HP = "hpinfo", KEY_CLOCK = "healclock", KEY_RECOVERY = "recovery",
		KEY_CARRY = "healcarry", KEY_PRIOR = "healprior", KEY_EARLY = "earlyoff";
	Store store = new Store()
	{
		@Override public String get(String key) { return configManager.getConfiguration(GROUP, key); }
		@Override public void set(String key, String value) { configManager.setConfiguration(GROUP, key, value); }
		@Override public String getProfile(String key) { return configManager.getRSProfileConfiguration(GROUP, key); }
		@Override public void setProfile(String key, String value)
		{
			if (value == null || value.isEmpty()) configManager.unsetRSProfileConfiguration(GROUP, key);
			else configManager.setRSProfileConfiguration(GROUP, key, value);
		}
	};
	private boolean dirty;
	private int lastSave = -1;

	/** The second copy always works at Balanced. */
	private int level() { return brain.plus ? Brain.BALANCED : config.healMarks().ordinal(); }

	private String lastClock = "", lastRecovery = "", lastCarry = "", lastPrior = "", lastEarly;

	private String stored(String key)
	{
		String v = store.get(key);
		return v == null ? "" : v;
	}

	/** A Hitpoints XP drop waiting for the end of its tick . */
	private static final class Drop
	{
		final int delta, tick, weapon, anim, spec; final NPC npc; final boolean maxed;
		int raw = -1, gen;                               // (item 4): the form and life it was seen with
		int style = -1, wtype = -1; boolean defCast;     // the style slot, weapon type and defensive autocast at the drop
		int land, shot = -1;                             // ticks until its shot lands, read from the shot itself; 0: no shot seen; the shot's id, -2: more than one
		boolean one;                                     // its shot names one single monster: no burst, barrage or area weapon
		Drop(int delta, int tick, NPC npc, int weapon, int anim, int spec, boolean maxed)
		{
			this.delta = delta; this.tick = tick; this.npc = npc; this.weapon = weapon; this.anim = anim; this.spec = spec; this.maxed = maxed;
		}
	}

	/*
	 * (fixes, item 4): an NPC index's life generation, counted up at every spawn, despawn and form change. A
	 * drop keeps the generation and raw id it was seen with and is routed only if both are still current (else skipped:
	 * the tenths start over); target history from another life counts as a switch; projectiles at it are dropped.
	 */
	private final Map<Integer, Integer> gens = new HashMap<>();
	private int tgtGen1, tgtGen2;
	private NPC previousTarget, earlierTarget;
	private boolean previousDying, earlierDying;

	private int gen(int idx) { return gens.getOrDefault(idx, 0); }

	private void newLife(int idx)
	{
		bookedOn.remove(idx); brain.unbook(idx);           // every spawn, despawn and form change: my hits on the old life are gone
		if (gens.size() > 5000) gens.clear();
		gens.merge(idx, 1, Integer::sum);
		projs.remove(idx);
	}
	private final List<Drop> drops = new ArrayList<>();
	private final Map<Skill, Integer> skillXp = new EnumMap<>(Skill.class), skillTick = new EnumMap<>(Skill.class);
	private int specEnd = -1, tgtEnd1 = -1, tgtEnd2 = -1;    // at the end of the last tick (and the one before)

	@Provides
	KillPredictorConfig provideConfig(ConfigManager cm)
	{
		return cm.getConfig(KillPredictorConfig.class);
	}

	@Override
	protected void startUp()
	{
		if (overlay != null) overlay.refresh();
		cacheSettings();
		brain.loadTrusted(stored(KEY_TRUSTED));
		brain.setLearn(config.learnBonus());
		brain.debug = config.detailLog();
		brain.healMode = level();
		brain.onTrustChange = () -> dirty = true;
		brain.loadProgress(stored(KEY_PROGRESS));
		brain.loadHp(stored(KEY_HP));
		lastHp = brain.saveHp();
		brain.onHpInfo = () -> dirty = true;
		// what is stored now, so the first change after a start is always written (also when it empties the list)
		lastProgress = stored(KEY_PROGRESS);
		brain.onProgress = () -> dirty = true;
		lastClock = stored(KEY_CLOCK);
		brain.loadRecovery(stored(KEY_RECOVERY));
		lastRecovery = stored(KEY_RECOVERY);
		brain.onRecovery = () -> dirty = true;
		brain.loadPrior(stored(KEY_PRIOR));
		lastPrior = stored(KEY_PRIOR);
		brain.loadSafeBad(stored(KEY_SAFE));                // ids the proven core no longer trusts (saved)
		lastSafe = stored(KEY_SAFE);
		brain.onSafeBad = () -> dirty = true;
		brain.loadEarlyOff(stored(KEY_EARLY));              // types whose early rules a mistake has stopped (saved)
		lastEarly = stored(KEY_EARLY);
		brain.onStop = () -> { if (brain.plus) { dirty = true; lastSave = -1; } };   // written at the end of this tick
		brain.regenDefault = REGEN_DEFAULT;
		brain.onPrior = () -> dirty = true;
		updateClock();
		// lists from before v3 were loaded as empty; store the empty v3 lists once so the old ones are gone
		if (!stored(KEY_TRUSTED).startsWith(Brain.SAVED_V3) || !stored(KEY_PROGRESS).startsWith(Brain.SAVED_V3)) saveAll();
		startMore();
		if (config.forgetAll()) forgetAll();                // ticked while the plugin was off
		needSeed = true;
		clientThread.invoke(this::seedSkills);              // (item 3)
		if (brain.plus) return;                             // no party, no overlay of its own
		// the two party message types (unknown types are dropped by the websocket client), the party service seam
		if (wsClient != null) { wsClient.registerMessage(KpPartyHit.class); wsClient.registerMessage(KpPartyHello.class); }
		if (partyService != null && link == null)
		{
			PartyService svc = partyService;
			link = new PartyLink()
			{
				@Override public boolean inParty() { return svc.isInParty(); }
				@Override public long self() { return svc.getLocalMember() == null ? Long.MIN_VALUE : svc.getLocalMember().getMemberId(); }
				@Override public void send(PartyMemberMessage m) { if (svc.isInParty()) svc.send(m); }
			};
		}
		overlayManager.add(overlay);
		log.debug("Kill Predictor started ({} table entries, {} checked monster types)", BonusTable.BONUS.size(), brain.trusted.size());
	}

	@Override
	protected void shutDown()
	{
		if (!tenthsPending) saveTenths();
		flush();
		plus(() -> more.flushAll());
		more = null; begun.clear();
		if (wsClient != null) { wsClient.unregisterMessage(KpPartyHit.class); wsClient.unregisterMessage(KpPartyHello.class); }
		party = null; partyFault = null; shared.clear();
		overlayManager.remove(overlay);
		brain.clear(); npcs.clear(); bookedOn.clear(); coreTracked.clear(); lastXp = -1; resetTickState();
		routedXp = -1; tenthsPending = true;
		if (overlay != null) overlay.markSince.clear();
	}

	/**
	 * The healing clock runs only while "Kill marks on healing monsters" is Balanced or Fast: it learns the healing timer
	 * Balanced marks with, and a Fast type that marked early falls back to Balanced. Switched on mid-fight it starts with
	 * the next fight (monsters already on screen have no clock record and are skipped). Its record is saved under
	 * healclock and loaded when it starts.
	 */
	void updateClock()
	{
		boolean want = level() != Brain.SAFEST;
		if (want && brain.clock == null)
		{
			HealClock sh = new HealClock(brain);
			sh.loadOwn(stored(KEY_CLOCK));
			sh.loadCarry(stored(KEY_CARRY));
			lastCarry = stored(KEY_CARRY);
			sh.onChange = () -> dirty = true;
			brain.clock = sh;
		}
		else if (!want && brain.clock != null)
		{
			flush();
			brain.clock = null;
		}
	}

	private void resetTickState()
	{
		drops.clear(); skillXp.clear(); skillTick.clear(); specEnd = -1; clearTargetHistory();
		needSeed = true;                                    // (item 3)
	}

	/** Settings changed in the panel arrive on the window thread; the Brain is only ever touched on the client thread. */
	@Subscribe
	public void onConfigChanged(ConfigChanged e)
	{
		plus(() -> more.onConfigChanged(e));
		if (!GROUP.equals(e.getGroup())) return;               // own saved keys (trusted, progress, ...) fall through below
		if (overlay != null) overlay.refresh();
		cacheSettings();
		if ("learnBonus".equals(e.getKey())) clientThread.invoke(() -> brain.setLearn(config.learnBonus()));
		else if ("detailLog".equals(e.getKey())) clientThread.invoke(() -> { brain.debug = config.detailLog(); updateClock(); });
		else if ("healMarks".equals(e.getKey())) clientThread.invoke(() -> { brain.healMode = level(); updateClock(); });
		else if ((brain.plus ? "plus." + KEY_EARLY : KEY_EARLY).equals(e.getKey())) clientThread.invoke(this::keepStops);
		else if ("forgetAll".equals(e.getKey()) && "true".equals(e.getNewValue())) clientThread.invoke(this::forgetAll);
	}

	private void flushAll() { if (!tenthsPending) saveTenths(); flush(); }

	/** the client is closing (plugins are not always stopped first): write what is not saved yet. */
	@Subscribe
	public void onClientShutdown(ClientShutdown e)
	{
		plus(() -> more.onClientShutdown(e));
		if (!tenthsPending) saveTenths();
		flush();
	}

	/** D3: every kind starts over; the stored lists are emptied too, and the tick box unticks itself. */
	private void forgetAll()
	{
		brain.forgetAll();
		if (brain.clock == null) { store.set(KEY_CLOCK, HealClock.SAVED_C1); store.set(KEY_CARRY, HealClock.SAVED_K1); }
		saveAll();
		store.set("forgetAll", "false");
		log.debug("Kill Predictor: all kill data forgotten");
	}

	/** The settings profile may have changed under the running plugin. Its stopped types count too, and are never written over. */
	private void joinStops()
	{
		String is = stored(KEY_EARLY);
		if (is.equals(lastEarly)) return;
		brain.joinEarlyOff(is);
		lastEarly = is;
	}

	/**
	 * The stops are saved before what was learned: RuneLite may write its file between two keys, or change the profile there. They go with every save (a mark at the end makes an unchanged list a new value),
	 * because RuneLite never repeats a write or an upload that failed.
	 */
	private void saveStops()
	{
		joinStops();
		String eo = brain.saveEarlyOff();
		if (brain.plus && eo.equals(lastEarly) && eo.length() > Brain.SAVED_E1.length()) eo += "#;";
		if (!eo.equals(lastEarly)) { lastEarly = eo; store.set(KEY_EARLY, eo); }
	}

	/** Another list is stored than the one I saved last: another profile was loaded. */
	private void keepStops() { if (!stored(KEY_EARLY).equals(lastEarly)) saveStops(); }

	/** Writes the saved data if anything changed since the last write. */
	void flush()
	{
		if (!dirty) return;
		dirty = false;
		saveStops();
		String t = brain.saveTrusted();
		if (!t.equals(stored(KEY_TRUSTED))) store.set(KEY_TRUSTED, t);
		String p = brain.saveProgress();
		if (!p.equals(lastProgress)) { lastProgress = p; store.set(KEY_PROGRESS, p); }
		String h = brain.saveHp();
		if (!h.equals(lastHp)) { lastHp = h; store.set(KEY_HP, h); }
		if (brain.clock != null)
		{
			String c = brain.clock.saveOwn();
			if (!c.equals(lastClock)) { lastClock = c; store.set(KEY_CLOCK, c); }
			String k = brain.clock.saveCarry();
			if (!k.equals(lastCarry)) { lastCarry = k; store.set(KEY_CARRY, k); }
		}
		String r = brain.saveRecovery();
		if (!r.equals(lastRecovery)) { lastRecovery = r; store.set(KEY_RECOVERY, r); }
		String pr = brain.savePrior();
		if (!pr.equals(lastPrior)) { lastPrior = pr; store.set(KEY_PRIOR, pr); }
		String sb = brain.saveSafeBad();
		if (!sb.equals(lastSafe)) { lastSafe = sb; store.set(KEY_SAFE, sb); }
		keepStops();
	}

	/** Writes every saved list now (forget, reset, the one-time v3 upgrade). */
	private void saveAll()
	{
		dirty = false;
		store.set(KEY_TRUSTED, brain.saveTrusted());
		lastProgress = brain.saveProgress();
		store.set(KEY_PROGRESS, lastProgress);
		lastHp = brain.saveHp();
		store.set(KEY_HP, lastHp);
		if (brain.clock != null)
		{
			lastClock = brain.clock.saveOwn(); store.set(KEY_CLOCK, lastClock);
			lastCarry = brain.clock.saveCarry(); store.set(KEY_CARRY, lastCarry);
		}
		lastRecovery = brain.saveRecovery();
		store.set(KEY_RECOVERY, lastRecovery);
		lastPrior = brain.savePrior();
		store.set(KEY_PRIOR, lastPrior);
		lastSafe = brain.saveSafeBad();
		store.set(KEY_SAFE, lastSafe);
		lastEarly = brain.saveEarlyOff();
		store.set(KEY_EARLY, lastEarly);
	}

	/** D3, one kind: Shift + right-click a monster that Kill Predictor knows something about. */
	@Subscribe
	public void onMenuEntryAdded(MenuEntryAdded e)
	{
		tintMenu(e);
		if (e.getType() != MenuAction.EXAMINE_NPC.getId() || !config.shiftForget() || !client.isKeyPressed(KeyCode.KC_SHIFT)) return;
		NPC npc = e.getMenuEntry().getNpc();
		if (npc == null) return;
		int max = maxHp(npc);
		if (max <= 0) return;
		int k = kindOf(npc, max), raw = npc.getId();
		if (!brain.knows(k) && !brain.hpInfo.containsKey(raw)) return;
		client.getMenu().createMenuEntry(-1).setOption("Forget kill data").setTarget(e.getTarget()).setType(MenuAction.RUNELITE)
			.onClick(me -> { forget(k, raw); plus(() -> more.forget(k, raw)); log.debug("Kill Predictor: kill data forgotten for {}", npc.getName()); });
	}

	private void forget(int k, int raw) { brain.forget(k); brain.forgetHp(raw); forgetClock(raw); saveAll(); }

	/**
	 * "Tint menu name" (after Kill Shot's MenuTint, BSD-2): every menu entry on a monster marked dead shows its name in
	 * the Dead text color. Only the target's leading color tag changes (the combat level keeps its own); no entry is
	 * added, removed, moved or deprioritised.
	 */
	private void tintMenu(MenuEntryAdded e)
	{
		if (!config.menuTint() || !config.markDead()) return;
		NPC npc = e.getMenuEntry().getNpc();
		if (npc == null || npcOf(npc.getIndex()) != npc || !shownDead(npc.getIndex())) return;
		String t = tint(e.getMenuEntry().getTarget(), config.deadColour());
		if (t != null) e.getMenuEntry().setTarget(t);
	}

	/**
	 * The target text with the monster's leading color tag (if any) replaced by c's. "Use X -> monster" entries: only the
	 * part after the arrow (the item or spell keeps its color).
	 */
	static String tint(String target, Color c)
	{
		if (target == null) return null;
		int arrow = target.lastIndexOf("-> ");
		if (arrow >= 0) return target.substring(0, arrow + 3) + tint(target.substring(arrow + 3), c);
		String tag = String.format("<col=%06x>", c.getRGB() & 0xFFFFFF);
		if (target.startsWith("<col="))
		{
			int end = target.indexOf('>');
			if (end > 0) return tag + target.substring(end + 1);
		}
		return tag + target;
	}

	/** with the healing clock off its saved clock record is still forgotten for that id. */
	private void forgetClock(int raw)
	{
		if (brain.clock != null) return;                   // Brain.forgetHp did it
		HealClock tmp = new HealClock(brain);
		tmp.loadOwn(stored(KEY_CLOCK));
		tmp.loadCarry(stored(KEY_CARRY));
		tmp.forgetOwn(raw);
		store.set(KEY_CLOCK, tmp.saveOwn());
		store.set(KEY_CARRY, tmp.saveCarry());
	}

	private int lastWeapon = Integer.MIN_VALUE, weaponSince = Integer.MAX_VALUE;

	/** Called each tick: the tick the worn weapon last changed. */
	private void weaponTick()
	{
		int w = weapon(), t = client.getTickCount();
		if (w != lastWeapon) { lastWeapon = w; weaponSince = t; }
	}

	/** Any equipment change, the moment it happens (a swap and back inside one tick included): no single-hit certificate. */
	@Subscribe
	public void onItemContainerChanged(ItemContainerChanged e)
	{
		plus(() -> more.onItemContainerChanged(e));
		if (e.getContainerId() == InventoryID.WORN) weaponSince = client.getTickCount();
	}

	private int weapon()
	{
		ItemContainer eq = client.getItemContainer(InventoryID.WORN);
		Item w = eq == null ? null : eq.getItem(EquipmentInventorySlot.WEAPON.getSlotIdx());
		return w == null ? -1 : w.getId();
	}

	private static boolean in(int[] ids, int id)
	{
		for (int x : ids) if (x == id) return true;
		return false;
	}

	/** Settings read on every frame or tick, cached when they change (startUp, onConfigChanged). */
	private volatile boolean cInRaids, cPartyMarks;
	private final java.util.Set<NPC> hudFresh = java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>());   // see coreTick

	private void cacheSettings()
	{
		cInRaids = config.inRaids();
		cPartyMarks = config.partyMarks();
	}

	/** Predicting here: "Predict inside raids" on, or no raid detected (the same detection as coreTick: varbits or a raid NPC in view). */
	boolean enabledHere()
	{
		return cInRaids || !brain.raidOnlyCore;
	}

	private int maxHp(NPC n)
	{
		// RuneLite's list, and the game's own value where the list has none (right in 51,446 of 51,455 recorded kills)
		Integer m = npcManager.getHealth(n.getId());
		NPCComposition c = n.getTransformedComposition();
		int[] st = c == null ? null : c.getStats();
		if (m != null || !brain.extra() || st == null || st.length < 6 || st[3] <= 1 || !Arrays.asList(c.getActions()).contains("Attack")) return m == null ? 0 : m;
		return st[3];
	}

	/**
	 * What the checks are counted under. Look-alike monsters share one number per name + combat level + max HP + table
	 * bonus: a Guard comes as 11911, 11915, 11916, 11917 ... and each id had to be proven on its own (seen
	 * 5 kills spread over 4 ids, so nothing was ever marked). Since table monsters share too, and the
	 * bonus is part of the key, so an id the plugin does not predict never shares a look-alike's checks. Numbers above
	 * 1,000,000 can't clash with real NPC ids and stay the same from one start to the next. No name: the raw id.
	 * bonus: the table's value (null = not in the table, 0 = no prediction).
	 */
	static int kindKey(int id, String name, int level, int max, Integer bonus)
	{
		if (name == null) return id;
		return 1_000_000 + ((name.toLowerCase() + "|" + level + "|" + max + "|" + (bonus == null ? "g" : bonus)).hashCode() & 0x3fffffff);
	}

	static int kind(NPC n, int max)
	{
		return kindKey(n.getId(), n.getName(), n.getCombatLevel(), max, bonusOf(n.getId(), n.getCombatLevel()));
	}

	/**
	 * The table's bonus for an id, with the ids the table must leave at 0 (two versions share the id) told apart by
	 * combat level (wiki infoboxes): The Leviathan post-quest level 798, 900 HP, 97.5% (1.975) / awakened level 1157,
	 * 2700 HP, 187.5% (2.875); Vardorvis post-quest level 784, 700 HP, 55% (1.55) / awakened level 1136, 1400 HP, 95%
	 * (1.95). Above level 1000 = awakened.
	 */
	static Integer bonusOf(int id, int level)
	{
		switch (id)
		{
			case NpcID.LEVIATHAN: return level > 1000 ? 2875 : 1975;
			case NpcID.VARDORVIS: case NpcID.VARDORVIS_BASE_POSTQUEST: return level > 1000 ? 1950 : 1550;
			default: return BonusTable.BONUS.get(id);
		}
	}

	/**
	 * kind() plus: tell the Brain the kind's table bonus and note it as a low monster (lower bar, see
	 * Brain.SMALL_HP) when it is one; only monsters not in the table can be (the level gate's premise).
	 */
	private int kindOf(NPC n, int max)
	{
		Integer b = bonusOf(n.getId(), n.getCombatLevel());
		int k = kind(n, max), lvl = n.getCombatLevel();
		Integer lr = Brain.listedRegen(n.getName());       // a listed fast-regen kind (the regen prior uses its rate)
		if (lr != null) brain.listed.put(n.getId(), lr);
		if (Brain.scriptedHeal(n.getName())) brain.scripted.add(n.getId());   // (fixes, item 5): scripted self-healers
		if (Brain.noPeriodCert(n.getName())) brain.noCert.add(n.getId());     // no regen period certificate
		if (b != null && k != n.getId()) brain.kinds.put(k, b);
		brain.seesZero(n.getId(), k);
		brain.seesBonus(n.getId(), k);
		brain.seesClock(n.getId(), n.getName());
		if (n.getName() != null) brain.called.put(n.getId(), n.getName());
		if (b == null && max > 0 && max <= Brain.SMALL_HP && lvl > 0 && lvl <= Brain.SMALL_LEVEL) brain.small.add(k);
		return k;
	}

	/** Where to start a monster nobody tracked yet: the top of what its health bar allows. */
	private static int startHp(NPC n, int max)
	{
		int[] b = Hits.barBounds(max, n.getHealthRatio(), n.getHealthScale());
		return b == null ? max : b[1];
	}

	/**
	 * Hitpoints XP drops wait for the end of their tick whether a drop can be put on one monster
	 * (target switch, special attack, Magic XP in multi-way combat) is only known once the whole tick is in. The other
	 * combat skills are noted for that, and for the detail log.
	 */
	@Subscribe
	public void onStatChanged(StatChanged e)
	{
		plus(() -> more.onStatChanged(e));
		Skill sk = e.getSkill();
		if (sk != Skill.HITPOINTS)
		{
			if (!Arrays.asList(OTHER_COMBAT).contains(sk)) return;
			Integer was = skillXp.put(sk, e.getXp());
			if (was != null && e.getXp() > was)
			{
				skillTick.put(sk, client.getTickCount());
				combatXp(sk, e.getXp() - was);                      // (item 2)
				brain.core.skillXp(Arrays.asList(OTHER_COMBAT).indexOf(sk), e.getXp() - was);
				if (e.getXp() >= MAX_XP) xpMaxed = true;              // at or crossing 200M: no second reading
				if (brain.debug) log.debug("KPDBG sxp skill={} delta={} t={}", sk.getName(), e.getXp() - was, client.getTickCount());
			}
			return;
		}
		int xp = e.getXp();
		if (lastXp < 0 || xp < lastXp) { if (lastXp >= 0) routedXp = -1; lastXp = xp; baseline(); brain.core.chainReset(); return; }
		int delta = xp - lastXp;
		lastXp = xp;
		if (delta == 0) return;                           // level or boost change, no XP
		Player me = client.getLocalPlayer();
		Actor target = me == null ? null : me.getInteracting();
		Drop d = new Drop(delta, client.getTickCount(), target instanceof NPC ? (NPC) target : null, weapon(),
			me == null ? -1 : me.getAnimation(), client.getVarpValue(VarPlayerID.SA_ENERGY), xp >= MAX_XP);
		if (d.npc != null) { d.raw = d.npc.getId(); d.gen = gen(d.npc.getIndex()); }   // item 4
		d.style = client.getVarpValue(VarPlayerID.COM_MODE); d.wtype = client.getVarbitValue(VarbitID.COMBAT_WEAPON_CATEGORY);
		d.defCast = client.getVarbitValue(VarbitID.AUTOCAST_DEFMODE) == 1;
		drops.add(d);
		brain.core.hpXp(delta, d.npc);                         // the raw drop and my target at that moment
		if (d.npc != null) coreTrack(d.npc);
	}

	/** At 200M Hitpoints XP the game sends these instead: whole XP only, nothing to decode . */
	@Subscribe
	public void onFakeXpDrop(FakeXpDrop e)
	{
		plus(() -> more.onFakeXpDrop(e));
		// (item 2): at 200M the attack's own XP comes as a fake drop too: it still shows an attack
		if (Arrays.asList(OTHER_COMBAT).contains(e.getSkill())) { skillTick.put(e.getSkill(), client.getTickCount()); combatXp(e.getSkill(), e.getXp()); xpMaxed = true; coreMaxed = true; return; }
		if (e.getSkill() != Skill.HITPOINTS) return;
		coreMaxed = true;                                    // the core reads nothing this tick
		brain.core.hpXp(e.getXp(), null);
		drops.add(new Drop(e.getXp(), client.getTickCount(), null, weapon(), -1, client.getVarpValue(VarPlayerID.SA_ENERGY), true));
	}

	/*
	 * (fixes, item 2): the attack's own XP this tick. Every damaging attack gives its style XP with the
	 * Hitpoints XP, under the same monster XP bonus: melee and ranged 4 per damage over Attack/Strength/Defence/Ranged
	 * (controlled and long range split it), Hitpoints 1.33, so Hitpoints is at most a third of them; a spell or powered
	 * staff at least 2 Magic (+ Defence) per damage plus the spell's own, so Hitpoints is at most two thirds. More
	 * Hitpoints XP than that (a lamp, a book, a quest reward in the same tick) cannot be told apart: the drop is skipped.
	 */
	private int xpTick = -1, xpCombat, xpMagic;
	// this tick's XP per skill (Attack, Strength, Defence, Ranged, Magic: OTHER_COMBAT's order), and whether any of them
	// is at or crossed 200M (for the second reading, StyleXp)
	private final int[] xpSkill = new int[5];
	private boolean xpMaxed;

	private void combatXp(Skill sk, int delta)
	{
		int t = client.getTickCount();
		if (t != xpTick) { xpTick = t; xpCombat = 0; xpMagic = 0; Arrays.fill(xpSkill, 0); xpMaxed = false; }
		xpCombat += delta;
		if (sk == Skill.MAGIC) xpMagic += delta;
		int k = Arrays.asList(OTHER_COMBAT).indexOf(sk);
		if (k >= 0) xpSkill[k] += delta;
	}

	/**
	 * What the second reading needs for a drop routed this tick (StyleXp): the skills' XP this tick, the style split (the
	 * style slot at the drop; the cache's name of that slot for the weapon type, read as RuneLite's Attack Styles plugin
	 * does), a cannon set up, the Hitpoints drops this tick.
	 */
	private StyleXp.Input styleInput(Drop d, int hpDrops)
	{
		int[] deltas = xpTick == d.tick ? xpSkill.clone() : new int[5];
		boolean maxed = xpTick == d.tick && xpMaxed;
		for (Skill s : OTHER_COMBAT) if (client.getSkillExperience(s) >= MAX_XP) maxed = true;
		StyleXp.Split sp = StyleXp.split(d.weapon, d.style, styleName(d.wtype, d.style), d.defCast);
		return new StyleXp.Input(deltas, sp, client.getVarpValue(VarPlayerID.DROPCANNON) != 0, hpDrops, maxed, in(MULTI_HIT, d.weapon));
	}

	/** The cache's name of style slot idx for weapon type wtype ("Accurate", "Ranging", ...); null = unknown. */
	private String styleName(int wtype, int idx)
	{
		try
		{
			if (wtype < 0 || idx < 0 || idx > 3) return null;
			EnumComposition types = client.getEnum(EnumID.WEAPON_STYLES);
			if (types == null) return null;
			int sub = types.getIntValue(wtype);
			if (sub == -1) return null;
			EnumComposition styles = client.getEnum(sub);
			int[] structs = styles == null ? null : styles.getIntVals();
			if (structs == null || idx >= structs.length) return null;
			StructComposition sc = client.getStructComposition(structs[idx]);
			return sc == null ? null : sc.getStringValue(ParamID.ATTACK_STYLE_NAME);
		}
		catch (RuntimeException ex) { return null; }       // unknown = no second reading, never a fault
	}

	/** Hitpoints XP total this tick that the attack's own XP can explain (see above); -1 = none came. */
	private int hpXpFits(int tick)
	{
		if (xpTick != tick || xpCombat <= 0) return -1;
		return (xpMagic > 0 ? xpCombat * 2 / 3 : xpCombat / 3) + 2;
	}

	/** (item 2): the attack's own XP (any combat skill but Hitpoints) came this tick. */
	private boolean attackXp(int tick)
	{
		for (Skill s : OTHER_COMBAT) if (Integer.valueOf(tick).equals(skillTick.get(s))) return true;
		return false;
	}

	/*
	 * (fixes, item 3): the other combat skills' baselines (and Hitpoints') from the client, at start, at login
	 * and after every reset, on the client thread: switched on mid-session, the first Magic XP used to only set its
	 * baseline, so a barrage in multi looked single-target. Until seeded, Magic counts as unknown (area in multi).
	 */
	private boolean needSeed = true;

	void seedSkills()
	{
		if (client.getGameState() != GameState.LOGGED_IN) return;
		for (Skill s : OTHER_COMBAT)
		{
			int x = client.getSkillExperience(s);
			if (x > 0) skillXp.putIfAbsent(s, x);
		}
		int hp = client.getSkillExperience(Skill.HITPOINTS);
		if (lastXp < 0 && hp > 0) lastXp = hp;
		baseline();
		needSeed = false;
	}

	/** End of tick: put this tick's drops on their monsters, or skip them (see silence()). */
	private void coreTrack(NPC n)
	{
		if (n == null || coreTracked.put(n, Boolean.TRUE) != null || coreTracked.size() <= CORE_TRACK) return;
		NPC old = coreTracked.keySet().iterator().next();
		coreTracked.remove(old);
		brain.coreDespawn(old);
	}

	private static boolean scales(int id, String name)
	{
		if (RAID_IDS.contains(id) || name == null) return true;
		String n = name.toLowerCase();
		for (String s : SCALING) if (n.equals(s)) return true;
		return false;
	}

	/** Every monster of the Fractured Archive (the ids between its first and its last one). Around any of them the added rules are silent; the proven ones go by RAID_IDS as before. */
	static final int ARCHIVE_FIRST = 16640, ARCHIVE_LAST = 16691;

	private static boolean archive(int id) { return id >= ARCHIVE_FIRST && id <= ARCHIVE_LAST; }

	/** The core's batch for the tick that just ended: bars, the attack context, the HUD, then commit. */
	private void coreTick(NPC target)
	{
		if (target != null) coreTrack(target);
		int hn = client.getVarpValue(VarPlayerID.HPBAR_HUD_NPC), hh = client.getVarbitValue(VarbitID.HPBAR_HUD_HP), hm = client.getVarbitValue(VarbitID.HPBAR_HUD_BASEHP);
		boolean hudCh = hn != coreHudNpc || hh != coreHudHp || hm != coreHudMax;
		coreHudNpc = hn; coreHudHp = hh; coreHudMax = hm;
		boolean inRaid = client.getVarbitValue(VarbitID.RAIDS_CLIENT_INDUNGEON) != 0 || client.getVarbitValue(VarbitID.TOB_CLIENT_PARTYSTATUS) > 1
			|| client.getVarbitValue(VarbitID.TOA_CLIENT_PARTYSTATUS) != 0;
		for (NPC n : npcs.values()) if (!inRaid && n != null && (brain.plus && archive(n.getId()) || RAID_IDS.contains(n.getId()))) inRaid = true;
		// both collections pre-scanned, so no life is certified before the raid is known
		for (NPC n : coreTracked.keySet()) if (!inRaid && (brain.plus && archive(n.getId()) || RAID_IDS.contains(n.getId()))) inRaid = true;
		brain.raidOnlyCore = inRaid;
		int hudN = hn > 0 ? hudOwners(hn) : 0;
		// the HUD max certifies only an owner that held the HUD alone when it last changed (fresh evidence on this tick's
		// owner): an unchanged HUD never certifies a same-id NPC that came after its owner left
		if (hudN != 1) hudFresh.clear();
		else if (hudCh) { hudFresh.clear(); for (NPC n : coreTracked.keySet()) if (n.getId() == hn) hudFresh.add(n); }
		for (NPC n : coreTracked.keySet())
		{
			boolean hudMax = hn > 0 && hn == n.getId() && hm > 0 && hudN == 1 && hudFresh.contains(n);   // a unique, fresh owner
			int max = hudMax ? hm : maxHp(n);
			boolean cert = !inRaid && max > 0 && (hudMax || !scales(n.getId(), n.getName()));
			brain.coreSee(n, n.getIndex(), n.getId(), cert ? kindOf(n, max) : -1, max, cert, n.getHealthRatio(), n.getHealthScale(), dying(n));
		}
		brain.raidOnlyCore = inRaid;                         // in a raid: no counted marks (the core certifies nothing there)
		boolean spec = false, aoe = false, multiHit = false, maxed = coreMaxed;
		int specNow = client.getVarpValue(VarPlayerID.SA_ENERGY);
		for (Drop d : drops)
		{
			if (specEnd >= 0 && (d.spec < specEnd || specNow < specEnd)) spec = true;
			if (in(AOE_WEAPONS, d.weapon) || d.anim == AOE_ANIM) aoe = true;
			if (in(MULTI_HIT, d.weapon)) multiHit = true;
			if (d.maxed) maxed = true;
		}
		boolean magicMaxed = client.getSkillExperience(Skill.MAGIC) >= MAX_XP;
		boolean magic = !drops.isEmpty() && (Integer.valueOf(drops.get(0).tick).equals(skillTick.get(Skill.MAGIC))
			|| !skillXp.containsKey(Skill.MAGIC) && !magicMaxed);
		boolean one = !drops.isEmpty();
		for (Drop d : drops) one &= d.one;
		boolean area = client.getVarbitValue(VarbitID.MULTIWAY_INDICATOR) == 1 && magic && !one;
		// a powered staff's Magic rate (2 per damage; defensive 4/3 + 1 Defence = 70/3 tenths), else Magic is unread
		int mn = 0, md = 0;
		if (!drops.isEmpty())
		{
			Drop d0 = drops.get(0);
			StyleXp.Split sp = StyleXp.split(d0.weapon, d0.style, styleName(d0.wtype, d0.style), d0.defCast);
			if (sp == StyleXp.Split.STAFF) { mn = 20; md = 1; }
			else if (sp == StyleXp.Split.STAFF_DEF) { mn = 70; md = 3; }
		}
		brain.core.context(spec, area, aoe, multiHit, xpWorld(client.getWorldType()), maxed, !enabledHere(),
			client.getVarpValue(VarPlayerID.DROPCANNON) != 0, mn, md);
		boolean single = !drops.isEmpty() && !multiHit && !aoe;
		for (Drop d : drops) if (!singleCert(d.weapon, brain.healMode == Brain.SAFEST) || d.anim == AOE_ANIM) single = false;
		if (weaponSince > client.getTickCount() - 2) single = false;   // the weapon bound at attack time (a swap: no certificate)
		brain.core.single(single);
		brain.core.hud(hn, hh, hm, hudCh);
		brain.core.hudOwners(hudOwners(hn));
		brain.coreCommit(client.getTickCount(), target);
		coreMaxed = false;
	}

	private void clearTargetHistory()
	{
		tgtEnd1 = tgtEnd2 = -1;
		previousTarget = earlierTarget = null;
		previousDying = earlierDying = false;
	}

	// A living previous target might still own the drop. Only disregard a different
	// target if it was already dying before this tick and has not revived or changed.
	private int historyIndex(NPC old, int index, int generation, boolean wasDying, NPC confirmed)
	{
		if (old == null) return -1;
		if (gen(index) != generation) return Integer.MAX_VALUE;
		if (confirmed == null || old == confirmed) return index;
		if (index == confirmed.getIndex()) return Integer.MAX_VALUE;
		return wasDying && dying(old) ? -1 : index;
	}

	/** Notes for every XP drop, whether a rule reads it or not, which monster its hit will land on (null: not known). See Brain.Due. */
	private void book(NPC n, Drop d, boolean spec)
	{
		int max = n == null ? 0 : maxHp(n);
		if (max <= 0) { brain.bookedNowhere(d.tick); return; }
		moved(n.getIndex(), n);
		bookedOn.put(n.getIndex(), n);
		int same = 0;
		for (Drop o : drops) if (o.tick == d.tick) same++;
		boolean several = spec || in(MULTI_HIT, d.weapon) || in(AOE_WEAPONS, d.weapon) || d.anim == AOE_ANIM || client.getVarpValue(VarPlayerID.DROPCANNON) != 0;
		brain.booked(n.getIndex(), kindOf(n, max), max, d.delta, styleInput(d, same), several, previousTarget != null && previousTarget != n || earlierTarget != null && earlierTarget != n, d.tick);
	}

	/** Another NPC object has this number now, even without a despawn: what was booked on the old one goes. */
	private void moved(int idx, NPC now)
	{
		NPC old = bookedOn.get(idx);
		if (old != null && old != now) { bookedOn.remove(idx); brain.unbook(idx); }
	}
	private final Map<Integer, NPC> bookedOn = new HashMap<>();   // NPC index -> the monster my drops were booked on

	/**
	 * When does it land? The shot fired this tick waits in the client's list, from my tile, and names its monster and the client tick it arrives (30 to a game tick). In 252 public recordings its splat came in
	 * that very game tick; only monsters that change their form when hit (Loar Shades, vampyres in disguise) take 2 or 3 ticks more. No shot seen: 0, then the old window stays. 32, not 29: the real ends lie
	 * 1 to 27 client ticks after a game tick, so the clock may even be read 3 of them late.
	 */
	private void landings()
	{
		Player me = client.getLocalPlayer();
		WorldPoint at = me == null ? null : me.getWorldLocation();
		net.runelite.api.Deque<Projectile> shots = client.getProjectiles();
		if (drops.isEmpty() || at == null || shots == null || shared(me, at)) return;
		int cycle = client.getGameCycle();
		Set<Actor> aims = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
		for (Projectile p : shots)
		{
			if (p.getStartCycle() <= cycle + SHOT_WAIT || !at.equals(p.getSourcePoint())) continue;
			aims.add(p.getTargetActor());
			for (Drop d : drops) if (d.npc != null && p.getTargetActor() == d.npc) { d.shot = d.land == 0 || d.shot == p.getId() ? p.getId() : -2; d.land = Math.max(d.land, (p.getEndCycle() - cycle + 32) / 30); }
		}
		for (Drop d : drops) d.one = brain.extra() && d.land > 0 && aims.size() == 1 && d.anim != AOE_ANIM && !in(AOE_WEAPONS, d.weapon);
	}

	/** Another player on my tile? Then a shot from it may be his. */
	private boolean shared(Player me, WorldPoint at)
	{
		WorldView v = client.getTopLevelWorldView();
		if (v == null || v.players() == null) return false;
		for (Player p : v.players()) if (p != null && p != me && at.equals(p.getWorldLocation())) return true;
		return false;
	}
	private static final int SHOT_WAIT = 30;                  // client ticks in a game tick: arrows wait 41, darts 32, spells and staves 51 to 56, an older shot at most 30

	private void routeDrops(NPC endTarget)
	{
		int tgtEnd = endTarget == null ? -1 : endTarget.getIndex();
		if (drops.isEmpty()) return;
		boolean league = xpWorld(client.getWorldType());
		boolean multi = client.getVarbitValue(VarbitID.MULTIWAY_INDICATOR) == 1;
		boolean magicMaxed = client.getSkillExperience(Skill.MAGIC) >= MAX_XP;
		int specNow = client.getVarpValue(VarPlayerID.SA_ENERGY);
		int hpTick = 0;                                      // item 2: this tick's Hitpoints XP, all drops
		for (Drop d : drops) hpTick += d.delta;
		for (Drop d : drops)
		{
			// special attack energy went down since the last tick (seen at the drop or at the tick's end)
			boolean spec = specEnd >= 0 && (d.spec < specEnd || specNow < specEnd);
			boolean magic = Integer.valueOf(d.tick).equals(skillTick.get(Skill.MAGIC));
			// (item 3): Magic XP that may have come unseen (no baseline yet) counts as Magic (area in multi)
			if (!skillXp.containsKey(Skill.MAGIC) && !magicMaxed) magic = true;
			int tgt = d.npc == null ? -1 : d.npc.getIndex();
			// A reused index can point to a different NPC even within one tick.
			// Relax history only for a confirmed current target and unchanged old lives.
			boolean sameTarget = d.npc != null && d.npc == endTarget;
			boolean stale = d.npc != null && (gen(tgt) != d.gen || d.npc.getId() != d.raw || tgt == tgtEnd && !sameTarget);
			// Returning to a wounded target can hide a heal during projectile flight.
			NPC fresh = sameTarget && !npcs.containsKey(tgt) && !brain.models.containsKey(tgt)
				&& endTarget.getHealthRatio() < 0 ? endTarget : null;
			int last = historyIndex(previousTarget, tgtEnd1, tgtGen1, previousDying, fresh);
			int prior = historyIndex(earlierTarget, tgtEnd2, tgtGen2, earlierDying, fresh);
			String why = silence(league, d.maxed, tgt, tgtEnd, last, prior, spec, multi, magic && !d.one, magicMaxed && !d.one,
				in(AOE_WEAPONS, d.weapon), in(MULTI_HIT, d.weapon), d.anim == AOE_ANIM, !enabledHere());
			// (item 4): the NPC changed form, died or its index got a new life since the drop: not routed
			if ((why == null || why.equals("aoe") || why.equals("raid")) && stale) why = "changed";
			// (item 2): no Attack/Strength/Defence/Ranged/Magic XP this tick = not my attack (a lamp, a quest)
			if ((why == null || why.equals("aoe") || why.equals("raid")) && !attackXp(d.tick)) why = "noattack";
			else if ((why == null || why.equals("aoe") || why.equals("raid")) && hpTick > hpXpFits(d.tick)) why = "xpsize";
			if (brain.debug) logDrop(d, tgt, tgtEnd, spec, multi, magic, why);
			if (why != null && !why.equals("aoe") && !why.equals("raid"))
			{
				brain.skip(d.delta, d.tick, why, tgt);
				NPC there = npcs.get(tgt);
				book(stale || there != null && there != d.npc ? null : d.npc, d, spec);
				continue;
			}
			int max = maxHp(d.npc);
			replaced(tgt, d.npc);
			npcs.put(tgt, d.npc);
			book(d.npc, d, spec);
			brain.rawIds.put(tgt, d.npc.getId());            // what an id's HP does is kept per raw id
			brain.hitActor.put(tgt, d.npc);                  // the counted rules' marks stay on this NPC
			if (brain.clock != null)
			{
				FlightCtx fc = new FlightCtx(d.weapon, client.getVarpValue(VarPlayerID.COM_MODE), d.anim, dist(d.npc));
				fc.swapped = weaponSince != Integer.MAX_VALUE && weaponSince >= d.tick - 1;
				int[] pj = projs.get(tgt);
				if (pj != null && pj[2] == d.tick && pj[3] == 0) fc.proj(pj[0], pj[1] - d.tick);   // item 7: not when ambiguous
				brain.nextFlight = fc;
			}
			if (why == null)                                   // the second reading: only drops put on one monster
			{
				int n = 0;
				for (Drop o : drops) if (o.tick == d.tick) n++;
				brain.nextSec = styleInput(d, n);
				brain.nextLand = d.land; brain.nextShot = d.shot;
				brain.nextForeign = d.one && multi && (magic || magicMaxed) || npcManager.getHealth(d.npc.getId()) == null;
			}
			brain.xp(d.delta, tgt, kindOf(d.npc, max), max, startHp(d.npc, max), in(MULTI_HIT, d.weapon), why == null, d.tick);
		}
		drops.clear();
		routedXp = lastXp;                                     // the tenths now belong to this total
	}

	/**
	 * Worlds whose XP the decoder cannot read: Leagues (seasonal) and Deadman multiply XP; tournament worlds have their
	 * own XP rules. All of them are silent ("world").
	 */
	static boolean xpWorld(EnumSet<WorldType> wt)
	{
		return wt != null && (wt.contains(WorldType.SEASONAL) || wt.contains(WorldType.DEADMAN) || wt.contains(WorldType.TOURNAMENT_WORLD));
	}

	/*
	 * The hidden tenths kept per game account over a logout or hop (Brain.saveTenths). routedXp = the Hitpoints XP total
	 * every routed drop adds up to (-1: unknown, e.g. drops still waiting); written when the session ends, loaded once
	 * the next session's Hitpoints total is known (only if it is the same).
	 */
	static final String KEY_TENTHS = "tenths";
	private int routedXp = -1;
	private boolean tenthsPending = true;

	private void saveTenths()
	{
		int total = drops.isEmpty() && routedXp == lastXp ? routedXp : -1;
		store.setProfile(KEY_TENTHS, total > 0 ? brain.saveTenths(total) : "");
	}

	/** The session's Hitpoints XP total is known (first stat event or seeded): take the saved tenths if they fit it. */
	private void baseline()
	{
		if (!tenthsPending || lastXp <= 0) return;
		tenthsPending = false;
		if (routedXp < 0) routedXp = lastXp;
		brain.loadTenths(store.getProfile(KEY_TENTHS), lastXp);
	}

	/** Vengeance was cast at the end of the last tick (it clears itself as it fires). */
	private boolean vengSet;

	private boolean recoilRing()
	{
		ItemContainer eq = client.getItemContainer(InventoryID.WORN);
		Item r = eq == null ? null : eq.getItem(EquipmentInventorySlot.RING.getSlotIdx());
		return r != null && in(RECOIL_RINGS, r.getId());
	}

	/** Tiles from me to the monster (its south-west tile), as the drop log shows; -1 = unknown. */
	private int dist(NPC npc)
	{
		Player me = client.getLocalPlayer();
		WorldPoint a = me == null ? null : me.getWorldLocation(), b = npc == null ? null : npc.getWorldLocation();
		return a == null || b == null ? -1 : a.distanceTo(b);
	}

	private void logDrop(Drop d, int tgt, int tgtEnd, boolean spec, boolean multi, boolean magic, String why)
	{
		StringBuilder other = new StringBuilder();
		for (Skill s : OTHER_COMBAT) if (Integer.valueOf(d.tick).equals(skillTick.get(s))) other.append(s.getName(), 0, 3).append(',');
		int[] pj = projs.get(tgt);
		boolean pNow = pj != null && pj[2] == d.tick;
		log.debug("KPDBG drop delta={} tgt={} end={} last={},{} weapon={} style={} dist={} anim={} proj={} pland={} multi={} spec={} magic={} xpIn={} why={} t={}",
			d.delta, tgt, tgtEnd, tgtEnd1, tgtEnd2, d.weapon, client.getVarpValue(VarPlayerID.COM_MODE), dist(d.npc),
			d.anim, pNow ? pj[0] : -1, pNow ? pj[1] - d.tick : -1, multi, spec, magic, other, why == null ? "ok" : why, d.tick);
	}

	@Subscribe
	public void onHitsplatApplied(HitsplatApplied e)
	{
		plus(() -> more.onHitsplatApplied(e));
		if (party != null) { int tk = client.getTickCount(); ps(() -> party.splatSeen(tk)); }   // the 16-a-tick cap: every splat, mine too
		// a hit I take: its recoil / Vengeance lands on the attacker next tick (Brain.taken)
		if (e.getActor() != null && e.getActor() == client.getLocalPlayer())
		{
			Hitsplat t = e.getHitsplat();
			if (Hits.isDamage(t.getHitsplatType()) && t.getAmount() > 0)
				brain.taken(t.getAmount(), client.getTickCount(), recoilRing(), vengSet || client.getVarbitValue(VarbitID.VENGEANCE_REBOUND) == 1);
			return;
		}
		if (!(e.getActor() instanceof NPC)) return;
		NPC npc = (NPC) e.getActor();
		Hitsplat h = e.getHitsplat();
		brain.core.splat(npc, h.getHitsplatType(), h.getAmount(), h.isMine());   // only NPCs the core follows (or heals)
		int max = maxHp(npc);
		if (max <= 0) return;
		replaced(npc.getIndex(), npc);                      // another view's same-index splat is another monster
		npcs.put(npc.getIndex(), npc);
		brain.rawIds.put(npc.getIndex(), npc.getId());
		// A monster first met through a splat skips drops, so this is common now): its bar may already show this
		// splat, which the model then takes off again (the simulator: models 20 HP too low, early marks). Start it as if
		// before the splat; if the bar did not show it yet, that is too high, which only makes marks later.
		int start = startHp(npc, max);
		if (Hits.isDamage(h.getHitsplatType()) && h.getAmount() > 0) start = Math.min(max, start + h.getAmount());
		brain.splat(npc.getIndex(), kindOf(npc, max), max, start, h.getHitsplatType(), h.getAmount(), h.isMine(),
			client.getTickCount(), npc.getHealthRatio(), npc.getHealthScale());
		if (party != null) { int tk = client.getTickCount(); ps(() -> party.splat(npc.getIndex(), h.getHitsplatType(), h.getAmount(), h.isMine(), tk)); }
	}

	@Subscribe
	public void onGameTick(GameTick e)
	{
		plus(() -> more.onGameTick(e));
		cacheSettings();                                   // once a tick (and on a change): the frames read only the cache
		int cyc = WALL.getAsInt(), gone = lastCycle < 0 ? 30 : cyc - lastCycle;      // lost ticks
		lastCycle = cyc;
		if (lagWatch > 0) { lagSum += gone - 30; if (--lagWatch == 0 && lagSum >= 20) brain.lostTick((lagSum + 10) / 30); }
		else if (gone >= 45) { lagSum = gone - 30; lagWatch = 2; }
		brain.lagging = lagWatch > 0;
		Player me = client.getLocalPlayer();
		Actor t = me == null ? null : me.getInteracting();
		int tgtEnd = t instanceof NPC ? ((NPC) t).getIndex() : -1;
		if (tgtEnd != tgtEnd1) brain.turned = client.getTickCount();
		weaponTick();
		landings();
		brain.face(t instanceof NPC ? t : null, client.getTickCount());
		coreTick(t instanceof NPC ? (NPC) t : null);        // first, so this tick's audits see its verdict
		routeDrops(t instanceof NPC ? (NPC) t : null);
		brain.tick(client.getTickCount());
		updateParty();
		// seen dead counts as an empty bar verdicts, audit)
		// (item 8): the death flag apart from the bar (an empty bar while not dying is a phase, not a death)
		for (Map.Entry<Integer, NPC> en : npcs.entrySet())
		{
			int[] b0 = party != null ? brain.bound(en.getKey()) : null;   // a bar that lowers the bound voids party hits
			brain.bar(en.getKey(), en.getValue().getHealthRatio(), en.getValue().getHealthScale(), dying(en.getValue()));
			if (party != null) partyBar(en.getKey(), en.getValue(), b0, "bar");
		}
		hud();                                               // (fixes, item 1)
		partyTick(client.getTickCount());                    // nothing without a party
		// Only a death observed before the next attack can disambiguate a switch.
		// Never infer death from an empty health bar (it can be a phase change).
		earlierTarget = previousTarget;
		earlierDying = earlierTarget != null && gen(tgtEnd1) == tgtGen1 && dying(earlierTarget);
		previousTarget = t instanceof NPC ? (NPC) t : null;
		previousDying = previousTarget != null && dying(previousTarget);
		tgtEnd2 = tgtEnd1; tgtEnd1 = tgtEnd;
		tgtGen2 = tgtGen1; tgtGen1 = tgtEnd >= 0 ? gen(tgtEnd) : 0;   // item 4
		specEnd = client.getVarpValue(VarPlayerID.SA_ENERGY);
		vengSet = client.getVarbitValue(VarbitID.VENGEANCE_REBOUND) == 1;     // cast as this tick ended
		if (needSeed) seedSkills();                                  // item 3 (after routing: this tick's XP is read first)
		// saved data in batches
		int now = client.getTickCount();
		if (dirty && (lastSave < 0 || now - lastSave >= SAVE_TICKS || now < lastSave)) { lastSave = now; flush(); }
	}

	/**
	 * (fixes, item 1): a boss HP HUD's exact HP (HPBAR_HUD_HP, HPBAR_HUD_BASEHP, HPBAR_HUD_NPC = the NPC id), passed on
	 * only on a tick it changed and only when exactly one tracked NPC has that id. Raid per-mille HP varbits lag a few
	 * ticks and are not read at all.
	 */
	private int hudNpc = -1, hudHp = -1, hudMax = -1;

	private void hud()
	{
		int id = client.getVarpValue(VarPlayerID.HPBAR_HUD_NPC), hp = client.getVarbitValue(VarbitID.HPBAR_HUD_HP), max = client.getVarbitValue(VarbitID.HPBAR_HUD_BASEHP);
		boolean changed = id != hudNpc || hp != hudHp || max != hudMax;
		hudNpc = id; hudHp = hp; hudMax = max;
		if (!changed || id <= 0 || hp <= 0 || max <= 0) return;
		if (hudOwners(id) != 1) return;                    // one owner over every view at this tick (recent departures count)
		int idx = -1;
		for (Map.Entry<Integer, NPC> en : npcs.entrySet())
			if (en.getValue().getId() == id) { if (idx >= 0) return; idx = en.getKey(); }   // several: whose HP is it?
		if (idx < 0) return;
		int[] b0 = party != null ? brain.bound(idx) : null;
		brain.hud(idx, hp, max);
		if (party != null) partyBar(idx, npcs.get(idx), b0, "hud");
	}

	/** The healing clock / detail log: my projectiles at monsters (target index -> {projectile id, end tick, tick fired}). */
	private final Map<Integer, int[]> projs = new HashMap<>();
	private final java.util.Set<Projectile> projSeen = java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>());

	/**
	 * A projectile set moving: mine at a monster, first seen this tick = the attack whose XP comes this tick (see
	 * HealClock, projectiles). Moved again the same tick (the target moved): its end updates; later moves do not count.
	 */
	@Subscribe
	public void onProjectileMoved(ProjectileMoved e)
	{
		plus(() -> more.onProjectileMoved(e));
		Projectile p = e.getProjectile();
		Player me = client.getLocalPlayer();
		if (p == null || me == null) return;
		if (in(THRALL_PROJECTILES, p.getId()))
		{
			// my thrall's bolt (from its tile, first seen): its splat of 0-3 is due from now to landing + 1 (Brain, THRALL)
			NPC th = ownThrall();
			LocalPoint at = th == null ? null : th.getLocalLocation();
			if (at == null || Math.abs(p.getX1() - at.getX()) > 64 || Math.abs(p.getY1() - at.getY()) > 64 || !projSeen.add(p)) return;
			int t = thrallTarget(th, p.getTargetActor()), now = client.getTickCount();
			if (t >= 0) brain.thrallAttack(t, now, now + (Math.max(0, p.getRemainingCycles()) + 29) / 30 + 1);
			return;
		}
		if (brain.clock == null && !brain.debug) return;
		if (p.getSourceActor() != me || !(p.getTargetActor() instanceof NPC)) return;
		int now = client.getTickCount(), idx = ((NPC) p.getTargetActor()).getIndex(), end = now + (Math.max(0, p.getRemainingCycles()) + 29) / 30;
		int[] pj = projs.get(idx);
		if (projSeen.add(p))
		{
			if (projs.size() > 200) projs.clear();
			// (item 7): a second projectile of mine at it this tick: which one is the hit? no bound from either
			if (pj != null && pj[2] == now) { pj[3] = 1; return; }
			projs.put(idx, new int[]{p.getId(), end, now, 0});
			if (brain.debug) log.debug("KPDBG proj id={} idx={} end={} cycles={} t={}", p.getId(), idx, end, p.getRemainingCycles(), now);
		}
		else if (pj != null && pj[2] == now && pj[0] == p.getId()) pj[1] = Math.max(pj[1], end);   // item 7: never earlier
	}

	/*
	 * My thrall's hitsplats look exactly like mine (Thrall In One's method, BSD-2, see Brain THRALL). My thrall = while my
	 * resurrection varbit is on, the only thrall within 10 tiles of me (none, or two or more: no windows, its splats
	 * count as before).
	 */
	private static final int[] THRALL_IDS = {
		NpcID.ARCEUUS_THRALL_GHOST_LESSER, NpcID.ARCEUUS_THRALL_GHOST_SUPERIOR, NpcID.ARCEUUS_THRALL_GHOST_GREATER,
		NpcID.ARCEUUS_THRALL_SKELETON_LESSER, NpcID.ARCEUUS_THRALL_SKELETON_SUPERIOR, NpcID.ARCEUUS_THRALL_SKELETON_GREATER,
		NpcID.ARCEUUS_THRALL_ZOMBIE_LESSER, NpcID.ARCEUUS_THRALL_ZOMBIE_SUPERIOR, NpcID.ARCEUUS_THRALL_ZOMBIE_GREATER,
		NpcID.DEADMAN_THRALL_ZOMBIE_GREATER_ZUK, NpcID.DEADMAN_THRALL_SKELETAL_GREATER_PRINCESS, NpcID.DEADMAN_THRALL_GHOSTLY_GREATER_WISP,
		NpcID.THRALL_IMP_MAGIC_LESSER, NpcID.THRALL_IMP_MAGIC_SUPERIOR, NpcID.THRALL_IMP_MAGIC_GREATER,
		NpcID.THRALL_IMP_RANGED_LESSER, NpcID.THRALL_IMP_RANGED_SUPERIOR, NpcID.THRALL_IMP_RANGED_GREATER,
		NpcID.THRALL_IMP_MELEE_LESSER, NpcID.THRALL_IMP_MELEE_SUPERIOR, NpcID.THRALL_IMP_MELEE_GREATER};
	private static final int[] ZOMBIE_THRALLS = {
		NpcID.ARCEUUS_THRALL_ZOMBIE_LESSER, NpcID.ARCEUUS_THRALL_ZOMBIE_SUPERIOR, NpcID.ARCEUUS_THRALL_ZOMBIE_GREATER,
		NpcID.DEADMAN_THRALL_ZOMBIE_GREATER_ZUK, NpcID.THRALL_IMP_MELEE_LESSER, NpcID.THRALL_IMP_MELEE_SUPERIOR, NpcID.THRALL_IMP_MELEE_GREATER};
	private static final int[] THRALL_PROJECTILES = {SpotanimID.THRALL_RANGED_TRAVEL, SpotanimID.THRALL_MAGIC_TRAVEL,
		SpotanimID.LEAGUES_6_THRALL_IMP_MAGIC_ATTACK_VFX_PROJANIM, SpotanimID.LEAGUES_6_THRALL_IMP_RANGED_ATTACK_VFX_PROJANIM};
	private final Map<Integer, NPC> thralls = new HashMap<>();
	private NPC lastThrall;
	private int lastThrallSince = -1;

	private NPC ownThrall()
	{
		Player me = client.getLocalPlayer();
		if (me == null || thralls.isEmpty() || client.getVarbitValue(VarbitID.ARCEUUS_RESURRECTION_ACTIVE) == 0) return null;
		WorldPoint w = me.getWorldLocation();
		NPC found = null;
		for (NPC n : thralls.values())
		{
			WorldPoint t = n.getWorldLocation();
			if (w == null || t == null || t.distanceTo(w) > 10) continue;
			if (found != null) return null;
			found = n;
		}
		return found;
	}

	/** The NPC my thrall attacks: the one it (or its bolt) targets, else my target; -1 = unknown. */
	private int thrallTarget(NPC thrall, Actor reported)
	{
		Actor t = reported != null ? reported : thrall.getInteracting();
		if (!(t instanceof NPC))
		{
			Player me = client.getLocalPlayer();
			t = me == null ? null : me.getInteracting();
		}
		return t instanceof NPC ? ((NPC) t).getIndex() : -1;
	}

	/** A zombified thrall's attack animation (not its rising): its splat of 0-3 comes 1-2 ticks later. */
	@Subscribe
	public void onAnimationChanged(AnimationChanged e)
	{
		plus(() -> more.onAnimationChanged(e));
		if (!(e.getActor() instanceof NPC) || ((NPC) e.getActor()).getAnimation() == -1 || !in(ZOMBIE_THRALLS, ((NPC) e.getActor()).getId())) return;
		NPC th = ownThrall();
		if (th != e.getActor()) return;
		int now = client.getTickCount();
		if (th != lastThrall) { lastThrall = th; lastThrallSince = now; }
		if (now == lastThrallSince) return;
		int t = thrallTarget(th, null);
		if (t >= 0) brain.thrallAttack(t, now + 1, now + 2);
	}

	/** The healing clock: the tick every NPC comes into view. Detail log: a monster of a kind the plugin knows came into view. */
	@Subscribe
	public void onNpcSpawned(NpcSpawned e)
	{
		plus(() -> more.onNpcSpawned(e));
		NPC n = e.getNpc();
		newLife(n.getIndex());                                // (item 4)
		// the same NPC object spawning again is a new life for the core at once (not at the next coreSee)
		if (brain.coreInfo.containsKey(n) || brain.core.lives.containsKey(n)) { brain.coreDespawn(n); coreTracked.remove(n); }
		if (npcs.get(n.getIndex()) == n) brain.changed(n.getIndex());
		partyActor.remove(n.getIndex());
		if (in(THRALL_IDS, n.getId())) thralls.put(n.getIndex(), n);
		brain.spawned(n.getIndex(), client.getTickCount());   // the healing clock: respawn ticks (never used for a mark)
		if (party != null) { int tk = client.getTickCount(); ps(() -> party.spawn(n.getIndex(), tk)); }   // a new life
		if (!brain.debug) return;
		int max = maxHp(n);
		if (max > 0 && brain.knows(kind(n, max))) log.debug("KPDBG spawn idx={} id={} t={}", n.getIndex(), n.getId(), client.getTickCount());
	}

	/** NPCs with this id in the scene now, plus 1 if one despawned this tick or last (the HUD's whole sample window). */
	private final Map<Integer, Integer> goneIds = new HashMap<>();

	private int hudOwners(int id)
	{
		WorldView v = client.getTopLevelWorldView();
		if (id <= 0 || v == null) return id <= 0 ? 0 : Integer.MAX_VALUE;
		int n = 0;
		java.util.ArrayDeque<WorldView> q = new java.util.ArrayDeque<>();   // every world view (a twin in another view)
		q.add(v);
		while (!q.isEmpty())
		{
			WorldView w = q.poll();
			if (w.npcs() != null) for (NPC x : w.npcs()) if (x != null && x.getId() == id) n++;
			if (w.worldViews() != null) for (WorldView sub : w.worldViews()) if (sub != null) q.add(sub);
		}
		Integer g = goneIds.get(id);
		if (g != null && g >= client.getTickCount() - 1) n++;
		if (goneIds.size() > 256) goneIds.values().removeIf(t -> t < client.getTickCount() - 1);
		return n;
	}

	/** My target changed (even B -> A -> B inside one tick): the core reads no drop for 2 ticks. */
	@Subscribe
	public void onInteractingChanged(InteractingChanged e)
	{
		plus(() -> more.onInteractingChanged(e));
		if (e.getSource() != null && e.getSource() == client.getLocalPlayer()) brain.core.targetChanged();
	}

	@Subscribe
	public void onNpcDespawned(NpcDespawned e)
	{
		plus(() -> more.onNpcDespawned(e));
		goneIds.put(e.getNpc().getId(), client.getTickCount());
		newLife(e.getNpc().getIndex());                      // (item 4)
		brain.remove(e.getNpc().getIndex(), client.getTickCount());
		brain.coreDespawn(e.getNpc()); coreTracked.remove(e.getNpc());
		if (party != null) { int tk = client.getTickCount(); ps(() -> party.gone(e.getNpc().getIndex(), tk)); }
		npcs.remove(e.getNpc().getIndex());
		thralls.remove(e.getNpc().getIndex());
	}

	@Subscribe
	public void onNpcChanged(NpcChanged e)
	{
		plus(() -> more.onNpcChanged(e));
		newLife(e.getNpc().getIndex());                      // (item 4): queued drops, projectiles, target history
		brain.turning(e.getNpc().getIndex(), e.getNpc().getId(), e.getNpc().getName());
		brain.formed(e.getNpc().getIndex());                // new form or phase: start over (its carried clock breaks, unless nobody fights it)
		if (party != null) { int tk = client.getTickCount(); ps(() -> party.changed(e.getNpc().getIndex(), tk)); }
	}

	@Subscribe
	public void onGameStateChanged(GameStateChanged e)
	{
		plus(() -> more.onGameStateChanged(e));
		GameState s = e.getGameState();
		if (s == GameState.LOGIN_SCREEN || s == GameState.HOPPING)
		{
			if (!tenthsPending) saveTenths();                // before the chain is cleared
			flush(); brain.clear(); npcs.clear(); bookedOn.clear(); coreTracked.clear(); projs.clear(); thralls.clear(); lastXp = -1; resetTickState();
			routedXp = -1; tenthsPending = true;
			if (party != null) { int tk = client.getTickCount(); ps(() -> party.loading(tk)); party = null; shared.clear(); }
		}
		else if (s == GameState.CONNECTION_LOST) brain.lostTicks();
		else if (s == GameState.LOADING)
		{
			// (item 6): XP not routed yet is thrown away: the hidden tenths moved unread, so they start over
			if (!drops.isEmpty()) brain.skip(drops.get(0).delta, client.getTickCount(), "loading", -1);
			brain.loading(); npcs.clear(); bookedOn.clear(); coreTracked.clear(); projs.clear(); thralls.clear(); drops.clear(); clearTargetHistory(); gens.clear();
			if (party != null) { int tk = client.getTickCount(); ps(() -> party.loading(tk)); }   // indexes start over
		}
		else if (s == GameState.LOGGED_IN) needSeed = true;   // item 3
	}

	/** " calibrating" while a kind is still being checked, " ?" while a miss blocks it, "" once it is trusted. */
	String progressLabel(int kind)
	{
		int[] p = brain.progress(kind);
		return p == null ? "" : p[0] < 0 ? " ?" : " calibrating";
	}
}
