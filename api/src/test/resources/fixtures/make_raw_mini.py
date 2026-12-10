"""Builds fixtures/raw-mini from a full raw snapshot: one real game (LOUD x paiN, LTA South 2025
Split 1, game 1) with only the Data Dragon entries it uses (champions played or banned, items held
or bought). Run from the repository root:

    python3 src/test/resources/fixtures/make_raw_mini.py raw/lta-south-2025
"""
import gzip, json, os, shutil, sys

SRC, GAME = sys.argv[1], "LOLTMNT01_191597"
DST = os.path.join(os.path.dirname(__file__), "raw-mini")
shutil.rmtree(DST, ignore_errors=True)
load = lambda name: json.load(open(f"{SRC}/cargo/{name}.json"))
def dump(rel, data):
    os.makedirs(os.path.dirname(f"{DST}/{rel}"), exist_ok=True)
    json.dump(data, open(f"{DST}/{rel}", "w"), ensure_ascii=False, indent=1)

pg = [r for r in load("postgame_metadata") if r["RiotPlatformGameId"] == GAME]
game_id, match_id, page = pg[0]["GameId"], pg[0]["MatchId"], pg[0]["OverviewPage"]
by_game = lambda name: [r for r in load(name) if r.get("GameId") == game_id]
sp = by_game("scoreboard_players")
sg = by_game("scoreboard_games")
links = {r["Link"].lower() for r in sp}
teams = {sg[0]["Team1"].lower(), sg[0]["Team2"].lower()}
dump("cargo/postgame_metadata.json", pg)
dump("cargo/scoreboard_games.json", sg)
dump("cargo/scoreboard_players.json", sp)
for name in ["picks_and_bans", "match_schedule_games"]:
    dump(f"cargo/{name}.json", by_game(name))
dump("cargo/match_schedule.json", [r for r in load("match_schedule") if r["MatchId"] == match_id])
dump("cargo/tournaments.json", [r for r in load("tournaments") if r["OverviewPage"] == page])
dump("cargo/teams.json", [r for r in load("teams") if r["OverviewPage"].lower() in teams])
dump("cargo/players.json", [r for r in load("players") if r["AllName"].lower() in links])
for kind in ["games", "timelines"]:
    os.makedirs(f"{DST}/{kind}", exist_ok=True)
    shutil.copy(f"{SRC}/{kind}/{GAME}.json.gz", f"{DST}/{kind}/{GAME}.json.gz")

match = json.load(gzip.open(f"{SRC}/games/{GAME}.json.gz"))
timeline = json.load(gzip.open(f"{SRC}/timelines/{GAME}.json.gz"))
# Champions played and banned; items in the final inventories and every item bought.
champ_ids = {str(p["championId"]) for p in match["participants"]}
champ_ids |= {str(b["championId"]) for t in match["teams"] for b in t["bans"]}
item_ids = {str(p[f"item{i}"]) for p in match["participants"] for i in range(7)}
item_ids |= {str(e["itemId"]) for f in timeline["frames"] for e in f["events"]
             if e["type"] == "ITEM_PURCHASED"}
version = match["gameVersion"].split(".")[0] + "." + match["gameVersion"].split(".")[1] + ".1"
for lang in ["en_US", "pt_BR"]:
    base = f"{SRC}/ddragon/{version}/{lang}"
    champions = json.load(open(f"{base}/champion.json"))
    champions["data"] = {k: v for k, v in champions["data"].items() if v["key"] in champ_ids}
    dump(f"ddragon/{version}/{lang}/champion.json", champions)
    items = json.load(open(f"{base}/item.json"))
    items["data"] = {k: v for k, v in items["data"].items() if k in item_ids}
    dump(f"ddragon/{version}/{lang}/item.json", items)
    shutil.copy(f"{base}/runesReforged.json", f"{DST}/ddragon/{version}/{lang}/runesReforged.json")
print("wrote", DST)
