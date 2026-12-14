#!/usr/bin/env python3
"""Builds src/main/resources/com/killpredictor/xp_bonus.txt, the per-monster Hitpoints XP bonus table.

Source: the OSRS Wiki's infobox_monster data (experience_bonus and the stats Jagex's bonus formula uses), downloaded by
tools/fetch_wiki.py. Per NPC id:
  known bonus    the wiki's experience_bonus when every infobox row with that id agrees; where the wiki is blank, the
                 Instant Damage Calculator table (tools/idc-fallback.txt, BSD-2-Clause, see README), else the formula.
  no prediction  (written as id=0) a bonus below 1.0 or above 3.0, or wiki rows that disagree (the bonus depends on the
                 monster's state). The plugin shows their HP in grey and never predicts them.
  absent         everything else: the plugin's 1.0 guess.
A wrong known entry is never dangerous on its own: a monster type needs exact matches and proofs before it is marked.
Usage: tools/gen_table.py <wiki json> tools/idc-fallback.txt [current xp_bonus.txt, for a diff] > xp_bonus.txt
"""
import json, re, sys, collections
rows = json.load(open(sys.argv[1]))
old = {int(a): int(b) for a, b in re.findall(r'(\d+)=(\d+)', open(sys.argv[2]).read())}
cur = {int(a): int(b) for a, b in re.findall(r'^(\d+)=(\d+)', open(sys.argv[3]).read(), re.M)} if len(sys.argv) > 3 else None
K = ['attack_level', 'strength_level', 'defence_level', 'hitpoints', 'stab_defence_bonus', 'slash_defence_bonus',
     'crush_defence_bonus', 'strength_bonus', 'attack_bonus']
LEARNER_ONLY = {}   # id -> why; empty on purpose (see above)
def num(r, k):
    try: return float(r[k])
    except (KeyError, TypeError, ValueError): return None
def formula(r):
    v = [num(r, k) for k in K]
    if None in v: return None
    a, s, d, h, st, sl, cr, sb, ab = v
    t = ((a + s + d + min(h, 2000)) // 4) * ((st + sl + cr) // 3 + sb + ab)
    return 1000 + 25 * max(int((39 * t) // 200000), 0)
wiki, form, names = collections.defaultdict(set), collections.defaultdict(set), collections.defaultdict(set)
for r in rows:
    w, f = num(r, 'experience_bonus'), formula(r)
    for i in r.get('id', []):
        if not str(i).isdigit(): continue
        i = int(i)
        wiki[i].add(None if w is None else round(1000 + 10 * w))
        names[i].add(r.get('page_name') or '?')
        if f is not None: form[i].add(f)
known, nopred, why = {}, {}, collections.Counter()
for i in set(wiki) | set(old):
    ws = wiki.get(i, set()) - {None}; fs = form.get(i, set()); c = old.get(i)
    f = next(iter(fs)) if len(fs) == 1 else None
    if len(ws) == 1: v, src = next(iter(ws)), 'wiki'
    elif len(ws) > 1: nopred[i] = 'wiki rows disagree ' + '/'.join(str(x) for x in sorted(ws)); why['no prediction: wiki rows disagree'] += 1; continue
    elif c is not None: v, src = c, 'wiki blank, old table'
    elif f is not None: v, src = f, 'wiki blank, formula'
    else: why['absent: no data (1.0 guess)'] += 1; continue
    if v < 1000: nopred[i] = 'bonus %.3f (%s)' % (v / 1000, src); why['no prediction: below 1.0'] += 1
    elif v == 1000: why['absent: 1.0 (the guess)'] += 1
    elif v > 3000: nopred[i] = 'bonus %.3f out of range (%s)' % (v / 1000, src); why['no prediction: above 3.0'] += 1
    else: known[i] = v; why['known: ' + src] += 1
out = dict(known); out.update({i: 0 for i in nopred})
def nm(i): return '/'.join(sorted(names.get(i, {'?'})))
print('KNOWN %d, NO PREDICTION %d, LEARNER-ONLY %d' % (len(known), len(nopred), len(LEARNER_ONLY)), dict(why), file=sys.stderr)
print('wiki rows disagree (state-dependent):', ', '.join('%d %s (%s)' % (i, nm(i), nopred[i].split()[-1]) for i in sorted(nopred) if 'disagree' in nopred[i]), file=sys.stderr)
if cur is not None:
    ch = sorted(i for i in set(cur) | set(out) if cur.get(i, 1000) != out.get(i, 1000))
    print('changed vs the current table: %d ids' % len(ch), file=sys.stderr)
    for i in ch: print('  %d %s: %s -> %s %s' % (i, nm(i), cur.get(i, '1.0 guess'), out.get(i, '1.0 guess'), nopred.get(i, '')), file=sys.stderr)
print('# Kill Predictor XP bonus table: NPC id = Hitpoints XP bonus in thousandths (1000 = none, 0 = no prediction).')
print('# Made by tools/gen_table.py from the OSRS Wiki (infobox_monster experience_bonus), with Instant Damage Calculator')
print('# (BSD-2-Clause, see README) where the wiki is blank. Ids not listed use the 1.0 guess.')
print("""#
# Some entries come from Instant Damage Calculator, under this notice:
# Copyright (c) 2021, geeckon
# All rights reserved.
# Redistribution and use in source and binary forms, with or without modification, are permitted provided that the
# following conditions are met:
# 1. Redistributions of source code must retain the above copyright notice, this list of conditions and the following
#    disclaimer.
# 2. Redistributions in binary form must reproduce the above copyright notice, this list of conditions and the
#    following disclaimer in the documentation and/or other materials provided with the distribution.
# THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND ANY EXPRESS OR IMPLIED WARRANTIES,
# INCLUDING, BUT NOT LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
# DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL,
# SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR
# SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY,
# WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
# OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.""")
for i, v in sorted(out.items()): print('%d=%d' % (i, v))
