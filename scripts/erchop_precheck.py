#!/usr/bin/env python3
"""
Loop 25 ER/Choppiness pre-check (OFFLINE, eval-only, PUBLIC klines only).

Question: would a trend-quality entry gate (Choppiness Index + Kaufman
Efficiency Ratio computed AT ENTRY) have vetoed the whipsaw STOP_LOSS losers,
or passed them as "trendy"? Compares losers vs TAKE_PROFIT winners.

Methodology pinned with Codex (--effort xhigh):
  - CI period n=14; ER period n=10 (primary) + n=20 (sensitivity).
  - Compute on BOTH 1h and 4h; report separately (no collapse at this N).
  - Look-ahead safe: a candle is usable only if close_time <= entry - 60s.
  - CI_n = 100*log10(sum(TR_{t-n+1..t}) / (maxHigh-minLow)) / log10(n)
  - ER_n = |close_t - close_{t-n}| / sum_{i}|close_i - close_{i-1}|
  - Non-parametric separation: AUC = P(loser choppier / less efficient than winner).
Public Bybit linear-perp klines via curl. NEVER touches the prod DB.
"""
import json, subprocess, math, statistics, time

# (symbol, direction, entry_ts_UTC, exit_reason, pnl_pct) — pulled read-only from prod decision_outcomes⨝decisions
TRADES = [
    ("BTCUSDT","SHORT","2026-06-02T14:57:29","TAKE_PROFIT", 1.3546),
    ("ETHUSDT","SHORT","2026-06-02T14:58:18","TAKE_PROFIT", 1.2206),
    ("ETHUSDT","SHORT","2026-06-02T21:03:40","TAKE_PROFIT", 2.1564),
    ("BTCUSDT","SHORT","2026-06-02T23:04:12","STOP_LOSS",  -1.5534),
    ("ETHUSDT","SHORT","2026-06-02T23:04:48","STOP_LOSS",  -1.6432),
    ("BTCUSDT","SHORT","2026-06-03T01:06:03","TAKE_PROFIT", 2.1064),
    ("ETHUSDT","SHORT","2026-06-03T12:43:58","TAKE_PROFIT", 2.2798),
    ("ETHUSDT","SHORT","2026-06-03T16:24:56","TAKE_PROFIT", 1.8211),
    ("BTCUSDT","SHORT","2026-06-03T21:45:21","TAKE_PROFIT", 1.6564),
    ("BTCUSDT","SHORT","2026-06-03T23:47:30","TAKE_PROFIT", 1.9523),
    ("ETHUSDT","SHORT","2026-06-03T23:48:00","TAKE_PROFIT", 2.8928),
    ("BTCUSDT","SHORT","2026-06-04T01:48:45","STOP_LOSS",  -1.6972),
    ("BTCUSDT","SHORT","2026-06-04T03:51:03","TAKE_PROFIT", 2.9921),
    ("BTCUSDT","SHORT","2026-06-04T11:54:29","STOP_LOSS",  -2.2080),
    ("BTCUSDT","SHORT","2026-06-04T18:02:22","TAKE_PROFIT", 2.3643),
    ("ETHUSDT","SHORT","2026-06-05T05:54:35","TAKE_PROFIT", 2.2440),
    ("ETHUSDT","SHORT","2026-06-05T07:56:25","TAKE_PROFIT", 3.1364),
    ("BTCUSDT","SHORT","2026-06-05T08:19:36","TAKE_PROFIT", 2.7464),
    ("BTCUSDT","SHORT","2026-06-05T16:03:27","STOP_LOSS",  -2.2561),
    ("ETHUSDT","SHORT","2026-06-05T16:04:39","STOP_LOSS",  -3.0012),
    ("BTCUSDT","SHORT","2026-06-05T18:05:27","STOP_LOSS",  -2.3950),
    ("ETHUSDT","SHORT","2026-06-05T22:10:07","TAKE_PROFIT", 4.1989),
    ("ETHUSDT","SHORT","2026-06-06T08:19:06","STOP_LOSS",  -2.9678),  # <-- whipsaw tail starts
    ("BTCUSDT","LONG", "2026-06-07T09:16:53","STOP_LOSS",  -0.8872),
    ("ETHUSDT","LONG", "2026-06-07T09:17:58","STOP_LOSS",  -1.5734),
    ("BTCUSDT","SHORT","2026-06-07T13:20:28","STOP_LOSS",  -1.3650),
    ("ETHUSDT","LONG", "2026-06-07T17:25:35","STOP_LOSS",  -1.4764),
    ("ETHUSDT","SHORT","2026-06-07T19:27:16","STOP_LOSS",  -1.5825),
    ("ETHUSDT","LONG", "2026-06-07T23:33:04","STOP_LOSS",  -1.8682),
    ("ETHUSDT","SHORT","2026-06-08T05:39:17","STOP_LOSS",  -1.9134),
    ("ETHUSDT","LONG", "2026-06-08T22:07:59","STOP_LOSS",  -1.5156),
]
TAIL_START_IDX = 22  # index of first trade in the 0/9 consecutive-SL whipsaw streak

def to_ms(ts):
    # ts is UTC, format YYYY-MM-DDTHH:MM:SS
    import calendar
    st = time.strptime(ts, "%Y-%m-%dT%H:%M:%S")
    return int(calendar.timegm(st) * 1000)

def fetch_klines(symbol, interval, end_ms, limit=200):
    url = (f"https://api.bybit.com/v5/market/kline?category=linear"
           f"&symbol={symbol}&interval={interval}&end={end_ms}&limit={limit}")
    for attempt in range(3):
        try:
            out = subprocess.run(["curl","-s","--max-time","25",url],
                                 capture_output=True, text=True).stdout
            data = json.loads(out)
            rows = data["result"]["list"]
            candles = [{"t":int(r[0]),"o":float(r[1]),"h":float(r[2]),
                        "l":float(r[3]),"c":float(r[4])} for r in rows]
            candles.sort(key=lambda x: x["t"])
            return candles
        except Exception as e:
            if attempt == 2:
                print(f"  ! fetch failed {symbol} {interval}: {e}")
                return []
            time.sleep(1.0)

def usable(candles, interval_ms, entry_ms, buffer_s=60):
    cut = entry_ms - buffer_s*1000
    return [c for c in candles if c["t"]+interval_ms <= cut]

def true_range(c, prev):
    return max(c["h"]-c["l"], abs(c["h"]-prev["c"]), abs(c["l"]-prev["c"]))

def choppiness(cs, n=14):
    if len(cs) < n+1: return None
    window = cs[-n:]
    trs = [true_range(cs[i], cs[i-1]) for i in range(len(cs)-n, len(cs))]
    sumTR = sum(trs)
    hi = max(c["h"] for c in window); lo = min(c["l"] for c in window)
    if hi == lo or sumTR <= 0: return None
    return 100*math.log10(sumTR/(hi-lo))/math.log10(n)

def eff_ratio(cs, n=10):
    if len(cs) < n+1: return None
    closes = [c["c"] for c in cs[-(n+1):]]
    direction = abs(closes[-1]-closes[0])
    vol = sum(abs(closes[i]-closes[i-1]) for i in range(1,len(closes)))
    if vol == 0: return None
    return direction/vol

def auc(loser_vals, winner_vals, loser_higher=True):
    lv = [v for v in loser_vals if v is not None]
    wv = [v for v in winner_vals if v is not None]
    if not lv or not wv: return None, 0
    score = 0.0; pairs = 0
    for L in lv:
        for W in wv:
            pairs += 1
            if loser_higher:
                score += 1 if L>W else (0.5 if L==W else 0)
            else:
                score += 1 if L<W else (0.5 if L==W else 0)
    return score/pairs, pairs

def med(vals):
    v = [x for x in vals if x is not None]
    return statistics.median(v) if v else None

# ---- compute per trade ----
INTERVALS = {"1h":"60", "4h":"240"}
rows = []
print(f"Fetching Bybit public klines for {len(TRADES)} trades x {len(INTERVALS)} TFs ...\n")
for i,(sym,dirn,ts,reason,pnl) in enumerate(TRADES):
    ems = to_ms(ts)
    rec = {"i":i,"sym":sym,"dir":dirn,"ts":ts,"reason":reason,"pnl":pnl,
           "tail": i>=TAIL_START_IDX, "win": reason=="TAKE_PROFIT"}
    for tf,iv in INTERVALS.items():
        ivms = int(iv)*60*1000
        cs = usable(fetch_klines(sym, iv, ems), ivms, ems)
        rec[f"ci_{tf}"]  = choppiness(cs, 14)
        rec[f"er_{tf}"]  = eff_ratio(cs, 10)
        rec[f"er20_{tf}"]= eff_ratio(cs, 20)
        rec[f"nbars_{tf}"]= len(cs)
        time.sleep(0.15)
    rows.append(rec)

def f(x, d=1):
    return f"{x:.{d}f}" if x is not None else "  -- "

# ---- per-trade table ----
print("="*118)
print(f"{'#':>2} {'sym':<7}{'dir':<6}{'entry (UTC)':<20}{'res':<4}{'pnl%':>7} | "
      f"{'CI_1h':>6}{'ER_1h':>7}{'CI_4h':>7}{'ER_4h':>7}  {'tail':<4}")
print("-"*118)
for r in rows:
    tag = "WHIP" if r["tail"] else ""
    res = "WIN" if r["win"] else "LOSS"
    print(f"{r['i']+1:>2} {r['sym']:<7}{r['dir']:<6}{r['ts']:<20}{res:<4}{r['pnl']:>7.2f} | "
          f"{f(r['ci_1h']):>6}{f(r['er_1h'],2):>7}{f(r['ci_4h']):>7}{f(r['er_4h'],2):>7}  {tag:<4}")
print("="*118)

# ---- group stats ----
losers  = [r for r in rows if not r["win"]]
winners = [r for r in rows if r["win"]]
tail    = [r for r in rows if r["tail"]]            # 0/9 consecutive-SL whipsaw streak (all losers)

def summarize(label, group, metric, hi=True):
    vals = [r[metric] for r in group]
    return med(vals)

print(f"\nGroups: {len(losers)} STOP_LOSS losers (incl. {len(tail)} whipsaw-tail) vs {len(winners)} TAKE_PROFIT winners\n")
print(f"{'metric':<10}{'median LOSER':>14}{'median WINNER':>15}{'median TAIL':>13}{'AUC(sep)':>10}  bar>=0.75")
print("-"*86)
for tf in ("1h","4h"):
    # CI: losers should be HIGHER (choppier)
    a,_ = auc([r[f'ci_{tf}'] for r in losers], [r[f'ci_{tf}'] for r in winners], loser_higher=True)
    print(f"CI_{tf:<7}{f(med([r[f'ci_{tf}'] for r in losers])):>14}"
          f"{f(med([r[f'ci_{tf}'] for r in winners])):>15}"
          f"{f(med([r[f'ci_{tf}'] for r in tail])):>13}"
          f"{f(a,3):>10}  {'<--' if (a or 0)>=0.75 else ''}")
for tf in ("1h","4h"):
    # ER: losers should be LOWER (less efficient)
    a,_ = auc([r[f'er_{tf}'] for r in losers], [r[f'er_{tf}'] for r in winners], loser_higher=False)
    print(f"ER_{tf:<7}{f(med([r[f'er_{tf}'] for r in losers]),2):>14}"
          f"{f(med([r[f'er_{tf}'] for r in winners]),2):>15}"
          f"{f(med([r[f'er_{tf}'] for r in tail]),2):>13}"
          f"{f(a,3):>10}  {'<--' if (a or 0)>=0.75 else ''}")

# ---- veto-rule simulation (Codex bar: >=6/8 losers vetoed, <=30-35% winners) ----
def veto(r):
    # choppy if EITHER 1h is choppy OR efficiency is low (primary cutoffs)
    ci = r["ci_1h"]; er = r["er_1h"]
    return (ci is not None and ci > 61.8) or (er is not None and er < 0.30)
def veto_strict(r):
    ci = r["ci_1h"]; er = r["er_1h"]
    return (ci is not None and ci > 61.8) and (er is not None and er < 0.30)

print("\nVeto-rule simulation (1h primary cutoffs):")
for name,fn in (("OR  (CI>61.8 or ER<0.30)",veto),("AND (CI>61.8 and ER<0.30)",veto_strict)):
    lv = sum(1 for r in losers if fn(r)); wv = sum(1 for r in winners if fn(r))
    tv = sum(1 for r in tail if fn(r))
    print(f"  {name:<28} losers vetoed {lv}/{len(losers)}"
          f" | tail vetoed {tv}/{len(tail)} | winners vetoed {wv}/{len(winners)}"
          f" ({100*wv/len(winners):.0f}%)")
print("\nPre-registered DISCRIMINATES bar (Codex): AUC>=0.75 on >=1 TF, >=6/8 (tail) losers vetoed, <=35% winners vetoed.")
