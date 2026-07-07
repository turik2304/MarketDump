#!/usr/bin/env python3
"""Loop 25 CLOSE (2026-07-07) — anti-whipsaw KEEP/REVERT counterfactual, global-breaker half.

Resolves the 4 ANTI_WHIPSAW_GLOBAL_BLOCKED opens (BlockedByFallback -> structurally NEVER
recorded in non_actions, so the decisionReplay restraint machinery cannot cover them) by a
first-touch walk over public Bybit 1m klines under BOTH adjacent executed-trade geometries.

Method (mirrors the Loop 25 mid-window manual counterfactuals; ledger §"Loop 25 CLOSE"):
- entry = close of the 1m kline at the block minute (blocked trades have no recorded entry)
- direction = consensus from analysis_results signals at the blocked cycle
- TP/SL bands = the two nearest executed trades' geometries (same symbol, before/after in
  time, from decisions payload targetPrice/stopLossPrice) — a sensitivity pair, since the
  exact live ATR plan for a never-taken trade is unknowable
- walk forward 1m up to 48h: first band touched decides (TP first = foregone WIN, SL first
  = avoided LOSS); both-in-one-candle = AMBIGUOUS; neither = horizon mark-to-market

The cooldown-block half of the decision (the 58 non_actions rows) is the PRIMARY number and
uses the established harness instead — full recipe:
  1. scripts/export-decision-replay-fixture.sh /tmp/fixture.json
  2. python3 - <<'EOF'   # keep ONLY the anti-whipsaw rows
     import json; d = json.load(open('/tmp/fixture.json'))
     d['non_actions'] = [r for r in d['non_actions']
                         if 'anti-whipsaw cooldown' in (r.get('rejection_reason') or '')]
     json.dump(d, open('/tmp/fixture-whipsaw.json', 'w'))
     EOF
  3. ./gradlew :app:decisionReplay --args='--mode=restraint --restraint-scope=all-directional
       --prediction="..." --seed=42 --horizon-hours=48 --fixture=/tmp/fixture-whipsaw.json'
  (all-directional on the filtered fixture == exactly the anti-whipsaw class; the rows
  classify RISK_BLOCKED, which stock gate-only excludes by design — Loop 30.)

2026-07-07 result: cooldown netR -17.128 (N=51, win% 31.4, PF 0.535, CI [-37.1, +1.8]);
global blocks 4/4 avoided losses under both geometries (this script) => KEEP.
"""
import json
import urllib.request
import datetime as dt


def klines(sym: str, start_ms: int, end_ms: int, interval: str = "1"):
    # Bybit v5 kline anchors at `end` when a range exceeds `limit`, so fetch in
    # explicit <=1000-candle windows to guarantee complete forward coverage.
    step = 1000 * 60_000
    out = []
    for cur in range(start_ms, end_ms, step):
        url = (
            "https://api.bybit.com/v5/market/kline?category=linear"
            f"&symbol={sym}&interval={interval}&start={cur}&end={min(cur + step - 1, end_ms)}&limit=1000"
        )
        with urllib.request.urlopen(url, timeout=25) as fh:
            d = json.load(fh)
        out.extend(d["result"]["list"])
    seen, res = set(), []
    for r in sorted(out, key=lambda r: int(r[0])):
        t = int(r[0])
        if t not in seen:
            seen.add(t)
            res.append(r)
    return res


# (symbol, blocked direction, block minute UTC, [(tp_pct, sl_pct) adjacent geometries])
# Directions from analysis_results at the blocked cycles; geometries from the nearest
# executed decisions' targetPrice/stopLossPrice (see ledger §"Loop 25 CLOSE").
BLOCKS = [
    ("BTCUSDT", "LONG", "2026-06-17T16:38:00+00:00", [(1.28, 0.80), (2.05, 1.28)]),
    ("BTCUSDT", "SHORT", "2026-07-01T06:33:00+00:00", [(1.37, 0.85), (1.42, 0.88)]),
    ("BTCUSDT", "SHORT", "2026-07-01T12:38:00+00:00", [(1.42, 0.88), (1.65, 1.03)]),
    ("ETHUSDT", "SHORT", "2026-07-01T12:39:00+00:00", [(1.62, 1.01), (1.88, 1.17)]),
]
HORIZON_H = 48

for sym, dirn, iso, geoms in BLOCKS:
    t0 = int(dt.datetime.fromisoformat(iso).timestamp() * 1000)
    ks = klines(sym, t0, t0 + HORIZON_H * 3_600_000)
    assert int(ks[0][0]) == t0, f"first candle {ks[0][0]} != block minute {t0}"
    entry = float(ks[0][4])
    print(f"\n{sym} {dirn} blocked @ {iso}  entry(1m close)={entry}")
    for tp_pct, sl_pct in geoms:
        if dirn == "LONG":
            tp, sl = entry * (1 + tp_pct / 100), entry * (1 - sl_pct / 100)
        else:
            tp, sl = entry * (1 - tp_pct / 100), entry * (1 + sl_pct / 100)
        res, hit_t = "UNRESOLVED", None
        for r in ks[1:]:
            hi, lo = float(r[2]), float(r[3])
            tp_hit = hi >= tp if dirn == "LONG" else lo <= tp
            sl_hit = lo <= sl if dirn == "LONG" else hi >= sl
            if tp_hit and sl_hit:
                res, hit_t = "AMBIGUOUS(both bands in one 1m candle)", int(r[0])
                break
            if tp_hit:
                res, hit_t = f"TP first -> foregone WIN  ({tp_pct:+.2f}%)", int(r[0])
                break
            if sl_hit:
                res, hit_t = f"SL first -> avoided LOSS ({-sl_pct:+.2f}%)", int(r[0])
                break
        if hit_t is None:
            last = float(ks[-1][4])
            pnl = (last / entry - 1) * 100 * (1 if dirn == "LONG" else -1)
            print(f"  geom TP{tp_pct}%/SL{sl_pct}%: UNRESOLVED after {HORIZON_H}h, horizon pnl {pnl:+.2f}%")
        else:
            hrs = (hit_t - t0) / 3_600_000
            print(f"  geom TP{tp_pct}%/SL{sl_pct}%: {res} after {hrs:.1f}h")
