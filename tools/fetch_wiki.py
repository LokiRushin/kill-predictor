#!/usr/bin/env python3
"""Downloads the OSRS Wiki's infobox_monster data (the fields tools/gen_table.py uses) into one JSON file.
Usage: tools/fetch_wiki.py <out.json>"""
import json, sys, time, urllib.parse, urllib.request

FIELDS = ["page_name", "id", "experience_bonus", "hitpoints", "attack_level", "strength_level", "defence_level",
          "stab_defence_bonus", "slash_defence_bonus", "crush_defence_bonus", "strength_bonus", "attack_bonus"]
rows, offset = [], 0
while True:
    query = "bucket('infobox_monster').select(%s).limit(500).offset(%d).run()" % (",".join("'%s'" % f for f in FIELDS), offset)
    url = "https://oldschool.runescape.wiki/api.php?" + urllib.parse.urlencode({"action": "bucket", "format": "json", "query": query})
    req = urllib.request.Request(url, headers={"User-Agent": "kill-predictor-table-builder/1.0"})
    page = json.load(urllib.request.urlopen(req))["bucket"]
    rows += page
    if len(page) < 500:
        break
    offset += 500
    time.sleep(1)
json.dump(rows, open(sys.argv[1], "w"))
print("%d infobox rows" % len(rows), file=sys.stderr)
