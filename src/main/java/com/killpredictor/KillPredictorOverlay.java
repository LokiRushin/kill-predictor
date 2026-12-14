package com.killpredictor;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics2D;
import java.awt.Shape;
import java.awt.Stroke;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import javax.inject.Inject;
import net.runelite.api.NPC;
import net.runelite.api.Point;
import net.runelite.client.ui.overlay.Overlay;
import net.runelite.client.ui.overlay.OverlayLayer;
import net.runelite.client.ui.overlay.OverlayPosition;
import net.runelite.client.ui.overlay.OverlayUtil;

/**
 * Above each monster you fight: its estimated HP once your hits land, or DEAD (a fill and outline of its shape, and
 * the word, so it never relies on colour alone) once your killing hit is decided. Every setting is read each frame.
 */
class KillPredictorOverlay extends Overlay
{
	private static final Color NO_PREDICT_COLOR = new Color(0x9A, 0x9A, 0x9A);   // monsters the plugin does not predict

	private final KillPredictorPlugin plugin;
	private final KillPredictorConfig config;

	@Inject
	KillPredictorOverlay(KillPredictorPlugin plugin, KillPredictorConfig config)
	{
		this.plugin = plugin;
		this.config = config;
		setPosition(OverlayPosition.DYNAMIC);
		setLayer(OverlayLayer.ABOVE_SCENE);
	}

	// visual settings, refreshed when a setting changes (see KillPredictorPlugin.onConfigChanged) instead of every frame
	private volatile KillPredictorConfig.HpText cHpText = KillPredictorConfig.HpText.NUMBER;
	private volatile boolean cMarkDead = true, cShowProgress = true, cFlash;
	private volatile int cMarkFade;
	private volatile Look cLook;

	void refresh()
	{
		cHpText = config.hpText();
		cMarkDead = config.markDead();
		cShowProgress = config.showProgress();
		cFlash = config.flashDead();
		cMarkFade = config.markFade();
		cLook = Look.of(config, 0);
	}

	@Override
	public Dimension render(Graphics2D g)
	{
		if (cLook == null) refresh();
		KillPredictorConfig.HpText mode = cHpText;
		long nowMs = plugin.millis.getAsLong();
		Look look = cFlash ? cLook.at(nowMs) : cLook;         // the flash pulse changes by the millisecond (cached settings)
		Set<Integer> drawn = new HashSet<>();
		// no count where it cannot move: in raids with "Predict inside raids" off no hit is checked
		boolean showCount = cShowProgress && cMarkDead && plugin.enabledHere();
		if (look.font != null) g.setFont(look.font);
		for (Map.Entry<Integer, Model> en : plugin.brain.models.entrySet())
		{
			Model m = en.getValue();
			NPC n = plugin.npcs.get(en.getKey());
			if (n == null || m.unreliable || plugin.dying(n)) continue;
			if (cMarkDead && plugin.shownDead(en.getKey()))
			{
				// "Marker fade": a linear fade from the first frame the mark was drawn
				double f = fade(markSince.computeIfAbsent(en.getKey(), k -> nowMs), nowMs, cMarkFade);
				drawn.add(en.getKey());
				if (f <= 0) continue;
				if (look.drawFill) fill(g, n, faded(look.fill, f), look.stroke > 0 ? faded(look.outline, f) : null, look.stroke);
				if (look.drawText) text(g, n, "DEAD", faded(look.dead, f), look.height);
				continue;
			}
			int left = m.predicted();
			if (mode == KillPredictorConfig.HpText.OFF || (left >= m.maxHp && m.pend.isEmpty())) continue;
			int hp = Math.max(0, left), pct = (int) Math.ceil(100.0 * hp / m.maxHp);
			String s = mode == KillPredictorConfig.HpText.NUMBER ? String.valueOf(hp)
				: mode == KillPredictorConfig.HpText.PERCENT ? pct + "%" : hp + " (" + pct + "%)";
			// a kind the plugin does not predict shows its HP from the splats, grey, no counter
			if (plugin.brain.noPredict(m.npcId)) { text(g, n, s, NO_PREDICT_COLOR, look.height); continue; }
			if (showCount) s += plugin.progressLabel(m.npcId);
			text(g, n, s, m.pend.isEmpty() ? look.hp : look.pending, look.height);
		}
		markSince.keySet().retainAll(drawn);                 // a mark gone (or the monster): its fade starts over
		return null;
	}

	/*
	 * "Marker fade" (after Kill Shot's MarkFade, BSD-2): full strength when the mark is first drawn, then evenly down to
	 * nothing over the chosen seconds (0 = no fade).
	 */
	final Map<Integer, Long> markSince = new HashMap<>();

	/** 1 = full strength, 0 = gone. */
	static double fade(long since, long now, int seconds)
	{
		if (seconds <= 0) return 1;
		long span = seconds * 1000L, el = Math.max(0, now - since);
		return el >= span ? 0 : (double) (span - el) / span;
	}

	private static Color faded(Color c, double f)
	{
		return f >= 1 || c == null ? c : new Color(c.getRed(), c.getGreen(), c.getBlue(), (int) Math.round(c.getAlpha() * f));
	}

	/**
	 * Drawn as a 2D overlay shape like Raids Death Indicator.
	 * Plus an outline of the same shape (outline null or width 0: none).
	 */
	private static void fill(Graphics2D g, NPC n, Color c, Color outline, float width)
	{
		Shape hull = n.getConvexHull();
		if (hull == null) return;
		g.setColor(c);
		g.fill(hull);
		if (outline == null || width <= 0) return;
		Stroke old = g.getStroke();
		g.setStroke(new BasicStroke(width));
		g.setColor(outline);
		g.draw(hull);
		g.setStroke(old);
	}

	private static void text(Graphics2D g, NPC n, String s, Color c, int height)
	{
		Point p = n.getCanvasTextLocation(g, s, n.getLogicalHeight() + height);
		if (p != null) OverlayUtil.renderTextLocation(g, p, s, c);
	}
}
