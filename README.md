> **Unfinished experimental branch. Not a release.** This is the last development build ("J57"), kept here for reference.
> It passed its unit tests and recorded-fight checks, but its performance test, full final check, independent review and
> in-game test were never finished. The released plugin is on the `main` branch. Development has stopped.

# Kill Predictor

Shows an **estimate** of a monster's HP above its head, read from the Hitpoints XP your hits have already given you,
and can mark it **DEAD** when that estimate says your hits have killed it. Everything it draws (the HP number, the DEAD
mark, the menu tint and party marks) is an estimate from XP already received. The Safest level
marks only kills that are certain under the plugin's stated assumptions (see Assumptions), which is rare. Balanced and Fast are measured in simulation and
can be wrong.

## Installing

In RuneLite open Configuration, then Plugin Hub, search for "Kill Predictor" and click Install.

## How it works

When your attack is decided, the game gives you Hitpoints XP: 4/3 XP per point of damage, times a bonus for some
monsters. That XP drop reaches the client before the hitsplat does. The client only sees whole XP, so the plugin
tracks the hidden tenths to work out the damage. If more than one damage fits, it takes the lowest. The bonus comes
from a table built from the OSRS Wiki. For monsters missing from the table, it can learn the bonus from your real
hitsplats. The hidden tenths are kept over a logout or world hop, so the first hit after it reads exact.

The XP your attack style gives (Attack, Strength, Defence, Ranged, Magic) is a second reading of the same damage:
where it narrows the choice, the HP shown is exact sooner. It is used only when that XP can belong to nothing else (no
cannon set up, the skills that moved match your style, one hit that tick). When the two readings disagree, the hit is
skipped rather than guessed. Your recoil and Vengeance hitsplats are told apart from your own hits.

The plugin checks every monster type against your real hitsplats. While a type is being checked, the HP text shows
"calibrating" after the number (no counts are shown). Safest and Fast mark a type only after enough exact matches and no
misses. **Balanced can be earlier:** where the XP bonus of a type was measured in public recordings (see Data), DEAD may
appear on your first kill, while the HP text still says "calibrating". The first hit that contradicts that bonus ends this
for the type.

Balanced also asks *when* a monster can regain HP. It weighs every healing clock that still fits what your fights showed,
starting from measured ones, reads when a shot will land from the projectile itself, and marks only when the chance that
the monster outlives your hits is at most 1 in 1,000 by its own count. And it knows a few damages that cannot be rolled:
every melee or ranged hit that lands on a Loar Shade deals at least 4, on an otherworldly being at least 3, and a
leaf-bladed battleaxe never deals 6, 13, 20, 26, 33 or 40 to a turoth or kurask. If your XP names such a damage, that was
all the HP the monster had left.

The HP number over a monster is an **estimate** read from your XP. It is not the same as the DEAD mark, which is only
drawn under the rules of the kill-mark level you chose (see below). Neither is a promise: a Safest mark is certain only
under the plugin's stated assumptions (see Assumptions), and it is rare.

## When it stays silent

When the XP cannot be read reliably, it shows no estimate for that hit. It does not predict:

- in multi-way combat with area attacks: barrage and burst, chinchompas, Venator bow, Hallowfell, scythe, or magic
  (Balanced reads a spell there if its projectile goes to one single monster);
- on special attacks or uncertain target switches in the last two ticks. If the previous monster was already dying
  before this tick and the XP drop and end of the tick identify the same untracked monster with no visible health bar, prediction can resume sooner.
- on Leagues, Deadman and tournament worlds (their XP rules differ), or at 200M Hitpoints XP;
- inside Chambers, Theatre, Tombs and the Fractured Archive, unless you turn on "Predict inside raids". Raid plugins cover those;
- on monsters whose XP bonus changes with their state, or is outside 1.0 to 3.0. Their HP shows in grey with no
  "calibrating" text;
- when the HP it tracks runs higher than the health bar allows.

A raid is detected from the game's raid state for Chambers, Theatre and Tombs, or from a raid monster in view. Inside a
detected raid, with "Predict inside raids" on, only the HP estimate shows: no DEAD mark, no menu tint and no party mark
is ever drawn there, at any level. With the setting off, nothing is shown in raids.

## Assumptions

Every level, Safest included, relies on these. If one is wrong, a mark at any level can be wrong.

- The Hitpoints XP of a hit belongs to the NPC you are interacting with when it arrives.
- The client reports every equipment change.
- Game mechanics are as documented: the Hitpoints XP formula (4/3 per damage times the monster's bonus) and the NPC
  regeneration data in `data/regen.csv`.

## What "?" means

A `?` after the HP means one of your hits did not match what the XP said. That usually means a wrong bonus or another
player's hit. The type is checked again from the start, and nothing on it is marked until the checks pass.

## Monsters that regain HP

Some monsters regain HP during a fight, at a time the client cannot see. Prifddinas guards, for example, regain 1 HP
about every 20 ticks. A DEAD mark is only safe if your hits cover the most HP the monster can have when they land. The
setting **Kill marks on healing monsters** chooses how sure that has to be:

| Level | What it does | Measured wrong DEAD marks |
|---|---|---|
| **Safest** | Marks only kills that are certain under the plugin's stated assumptions, with no statistics (nothing learned is used). It checks a kill against every HP the monster could have, every XP bonus the monster could plausibly have, every way your hits in the air could land, and HP coming back at any time (no regen table and no "this monster never heals" guess). In practice: one hit of at least the monster's whole HP with a known single-hit weapon. Rare: in the simulations it marked almost nothing. | 0 in the simulations and in the oracle comparison. |
| **Balanced** (default) | Also marks with the rules learned for that monster type (how quiet it stays, its healing timer once it has been right 3 times in a row with none wrong), and with the Safest check above under the game's usual regen of 1 HP per 100 ticks plus the documented exceptions (banshees, cave crawlers, cave bugs and kurask every 5 ticks; the Horror from the Deep dagannoth every 20; bosses with a healing mechanic count as healers). Sources: [`data/regen.csv`](data/regen.csv), one wiki link per row. A monster type seen regaining HP faster loses the regen rule for good. On top of these it uses the early rules described under How it works, with learned data of their own. | On @RECS@ public recordings used while making it, @WRONG@ of @MARKS@ marks were wrong. In made-up fights with stray XP, recoil, lost ticks and other disturbances mixed in, about @SIM@ in 100. Measured only. |
| **Fast** | Ignores healing it has not seen yet. The other rules still apply. | About 1 to 1.6 in 100 marks (1 to 2 per 100 fights on monsters that heal). About 55% more marks than Balanced. Measured only. |

The one case Balanced and Fast cannot foresee: a monster type that heals itself with a visible heal splat for the first time,
while your killing hit is in the air. In a stress test where every monster healed at random, that gave 6 wrong DEAD
marks in 2,454 marked fights (about 1 in 400). The type is then checked again, and its heals are known from then on.

**Balanced** (the default) and **Fast** are measured in simulation and can be wrong rarely; Fast is wrong more often.
A wrong DEAD mark is possible at those two levels.

Numbers come from the simulator in the author's test setup: 12 runs of 3,000 fights with realistic hit delays,
healing every 20 to 23 ticks and restarts. They are estimates, not a promise.

### After a wrong DEAD

If a marked monster survives, that monster type alone steps down one level and earns its way back:

- **Fast** mark wrong: the type uses Balanced until its healing timer has been right often enough again.
- **Balanced** mark wrong: the type's healing timer is thrown away and learned again. A timer that was wrong needs
  twice as many right calls next time. Safest marks keep showing in the meantime.
- **Safest** mark wrong: the type loses its checked status and is checked again.
- A mark of one of Balanced's **early rules** wrong: the early rules stop for that type and stay off, also after a restart
  (a wrong mark from a damage that cannot be rolled stops only that rule). Shift right-click Forget or "Reset learned data"
  starts them again.

After 100 marks with no mistake, the type moves back up one level. HP text always shows, and Safest marks
always show.

## Settings

| Section | Setting | Default |
|---|---|---|
| HP text | Show HP (Off / Number / Percent / Number and percent) | Number |
| | Font (RuneLite default / Small / Bold) | RuneLite default |
| | Text height (0-100) | 40 |
| | HP color / Pending color | White / Yellow |
| | Show calibration progress | On |
| Dead marker | Mark predicted kills | On |
| | Kill marks on healing monsters (Safest / Balanced / Fast) | Balanced |
| | Marker style (Highlight / Text / Highlight and text) | Highlight and text |
| | Highlight color (with opacity) | Light blue, 25% |
| | Outline width (0-4) | 2 |
| | Dead text color | White |
| | Flash (about 2.5 times a second) | Off |
| | Marker fade (0-30 seconds; 0 keeps it until the monster dies) | 0 |
| | Tint menu name (a marked monster's name in the Dead text color in the right-click menu; nothing is moved or removed) | Off |
| Where it works | Predict inside raids | Off |
| Party | Share hits with party | Off |
| | Show party kill marks (experimental) | Off |
| Learning | Learn unlisted monsters | On |
| | Shift right-click Forget | On |
| | Reset learned data (asks first, then unticks itself) | Off |
| Troubleshooting | Detail log (written at debug level) | Off |

Every setting applies at once. A kill is always shown by shape and the word DEAD, never by colour alone.

## Party sharing

Off by default. With "Share hits with party" on and a RuneLite party joined, Kill Predictor sends messages through
RuneLite's own party service only (no other server, no web request) to party members who also run it, and reads theirs:

- **KpPartyHit**, one per predicted hit of yours: protocol version, your world number, the world view id and the NPC
  index of the monster, the NPC id, your client's tick count when sent, how many ticks the monster has been tracked,
  the damage range estimated from your XP (lowest, highest, and whether it is exact), the tick the hit was decided and
  the latest tick it can land.
- **KpPartyHello**, every few ticks while you fight: protocol version, your world number and your client's tick count
  (so receivers can line up the two clocks).

Nothing else is sent: no name, no position, no stats, no inventory. A teammate's shared hit can be counted in an
estimate. Your own marks never change: party marks are written to the detail log, and shown only with "Show party kill
marks (experimental)". They are never shown at the Safest level or inside raids.

A teammate's hit only counts when nothing is in doubt. It is dropped, and the monster gets no party mark for a while,
when the message arrives after its hitsplat, a hitsplat on the monster matches no hit, the health bar shows less HP
than expected, a tick has so many hitsplats that one may be missing, a player outside the party attacks it, or someone
joins or leaves. A party mark can come late or not at all, and like any mark here it is an estimate.

## How it differs from similar plugins

- **Raids Death Indicator** uses the same XP-drop idea, but only inside raids. Kill Predictor works everywhere else
  and leaves raids to it by default.
- **Kill Shot** by 2hBuilds also reads damage from XP drops to show kills. Several of its ideas are used here (see
  Credits). Kill Predictor adds per-monster-type checks against your hitsplats and the three kill-mark levels.
- **Instant Damage Calculator** and **Customizable XP Drops** show the damage an XP drop means. Kill Predictor tracks
  HP across hits, checks itself against your hitsplats, and marks the kill.

## Building

`./gradlew build` (the Gradle wrapper is included; Java 11 or newer) builds the plugin and runs the tests. The tests
replay three real logged fights through the plugin's logic and compare the result with a reference.

## Data

- **`src/main/resources/com/killpredictor/xp_bonus.txt`** (NPC id = Hitpoints XP bonus in thousandths). Source: the
  OSRS Wiki's `infobox_monster` data (fields `experience_bonus`, `id` and the combat stats), downloaded on 2026-12-06
  through the wiki's bucket API by [`tools/fetch_wiki.py`](tools/fetch_wiki.py) (a live export, so there is no single
  page revision). Transformed by [`tools/gen_table.py`](tools/gen_table.py): only NPC ids and one number per id are
  kept; rows whose bonus disagrees between forms, or lies outside 1.0 to 3.0, become 0 (no prediction); where the wiki
  is blank, the value comes from Instant Damage Calculator ([`tools/idc-fallback.txt`](tools/idc-fallback.txt),
  BSD-2-Clause, notice below) or from the known bonus formula applied to the wiki's combat stats. No wiki text is
  copied.
- **`data/regen.csv`** (one row per monster with a documented regeneration rate: name, NPC ids, period, the wiki page it
  comes from, a confidence and a short note). Compiled on 2026-12-13 from the OSRS Wiki pages linked in each
  row (as they read that day); only the facts (ids and tick periods) are taken, with one-line notes in our own words.

- **Tables in the code** (`BonusTable.ZEROS`; `MEASURED`, `CLOCKS` and `RETURNS` in `Brain`), used by Balanced's early rules
  only. `ZEROS`: NPC ids the OSRS Wiki lists with no XP bonus and whose wiki stats give none by the bonus formula. The other
  three hold numbers counted by the author in public [RSProx](https://rsprox.net) recordings: the XP bonus of a type, ticks
  per regained HP by monster name, and ticks from death to return by NPC id. Only these numbers are kept, nothing of a
  recording itself.

OSRS Wiki content is licensed [CC BY-NC-SA 3.0](https://creativecommons.org/licenses/by-nc-sa/3.0/). The two files
above are derived from it and are credited to the OSRS Wiki and its contributors; they are kept to the minimum facts the
plugin needs.

## Credits

- XP bonuses and regeneration periods: the [OSRS Wiki](https://oldschool.runescape.wiki/) and its contributors
  (CC BY-NC-SA 3.0), see Data above.
- Where the wiki gives no bonus, the table uses entries from
  [Instant Damage Calculator](https://github.com/geeckon/instant-damage-calculator) by geeckon, under this notice:

```
Copyright (c) 2021, geeckon
All rights reserved.

Redistribution and use in source and binary forms, with or without
modification, are permitted provided that the following conditions are met:

1. Redistributions of source code must retain the above copyright notice, this
   list of conditions and the following disclaimer.

2. Redistributions in binary form must reproduce the above copyright notice,
   this list of conditions and the following disclaimer in the documentation
   and/or other materials provided with the distribution.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE
FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL
DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR
SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER
CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY,
OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
```

- The health-bar bounds follow RuneLite's opponent-information formula.
- Marker fade, the menu-name tint and keeping the hidden XP tenths over a logout follow
  [Kill Shot](https://github.com/2hBuilds/kill-shot) by 2hBuilds (BSD 2-Clause, Copyright (c) 2026, 2hBuilds), as does the
  idea of a second damage reading from the attack's own combat XP (the rates per attack style are the OSRS Wiki's).
- Telling my thrall's and my recoil / Vengeance hitsplats apart from my own follows
  [Thrall In One](https://github.com/Mylosis/thrall-in-one) by Mylosis (BSD 2-Clause, Copyright (c) 2026, Mylosis).

Both are under the same BSD 2-Clause terms as the notice above (with their own copyright lines).

## License

BSD 2-Clause, see [LICENSE](LICENSE).
