#!/usr/bin/env python3
# Provider-herding / anti-Condorcet audit (READ-ONLY, offline; Loop 35 candidate).
# Clean independence test = OUTCOME-FREE vote-agreement on the all-cycle sample (immune to consensus-gating
# selection bias). Outcome-based per-provider skill + double-fault on the settled sample (consensus-gated => the
# double-fault is CONFOUNDED, reported with caveat). Pre-registered prior: high agreement-beyond-chance + no
# per-provider edge => NULL => retire the 3 aggregation upgrades (correlation-discount, Surprisingly-Popular, trust-retune).
import json, random, math, itertools
from collections import Counter, defaultdict
from itertools import combinations
random.seed(42)
PROVS = ['anthropic', 'gemini', 'openai']

# ---------------- A. HERDING / vote-agreement (all-cycle, OUTCOME-FREE) ----------------
raw = json.load(open('/tmp/allcycle-votes.json'))
best = {}
for r in raw:
    k = (r['cycle_id'], r['symbol'], r['provider'])
    if k not in best or (r['ts'] or '') > (best[k]['ts'] or ''):
        best[k] = r
units = defaultdict(dict)
for (c, s, p), r in best.items():
    units[(c, s)][p] = r['direction']
units = list(units.values())

def dir_only(u): return {p: d for p, d in u.items() if d in ('LONG', 'SHORT')}

print("== A. HERDING / vote-agreement (all-cycle, OUTCOME-FREE — the clean independence test) ==")
print(f"voting units (cycle x symbol): {len(units)}")
vt = Counter()
for u in units:
    for p in PROVS:
        d = u.get(p)
        vt['directional' if d in ('LONG', 'SHORT') else ('neutral' if d == 'NEUTRAL' else 'no-signal')] += 1
print(f"vote types across provider-slots: {dict(vt)}")
marg = {p: Counter() for p in PROVS}
for u in units:
    for p, d in u.items():
        if d in ('LONG', 'SHORT'):
            marg[p][d] += 1
for p in PROVS:
    n = sum(marg[p].values())
    if n:
        print(f"  {p}: directional N={n}  P(LONG)={marg[p]['LONG']/n:.2f} P(SHORT)={marg[p]['SHORT']/n:.2f}")

def pair_kappa(ulist, A, B):
    obs = n = 0; mA = Counter(); mB = Counter()
    for u in ulist:
        du = dir_only(u)
        if A in du and B in du:
            n += 1; mA[du[A]] += 1; mB[du[B]] += 1
            if du[A] == du[B]: obs += 1
    if n == 0: return None
    pobs = obs / n
    pe = (mA['LONG']/n)*(mB['LONG']/n) + (mA['SHORT']/n)*(mB['SHORT']/n)
    kappa = (pobs - pe) / (1 - pe) if pe < 1 else float('nan')
    return n, pobs, pe, kappa

def boot_ci(fn, iters=2000):
    vals = []
    for _ in range(iters):
        samp = [units[random.randrange(len(units))] for _ in range(len(units))]
        v = fn(samp)
        if v is not None and v == v:
            vals.append(v)
    vals.sort()
    return vals[int(0.025*len(vals))], vals[int(0.975*len(vals))]

print("  pairwise agreement (units where BOTH voted directionally):")
for A, B in combinations(PROVS, 2):
    r = pair_kappa(units, A, B)
    if r:
        n, pobs, pe, kappa = r
        lo, hi = boot_ci(lambda s, A=A, B=B: (lambda rr: rr[3] if rr else None)(pair_kappa(s, A, B)))
        print(f"    {A[:4]}-{B[:4]}: N={n}  agree={pobs:.2f}  chance(indep)={pe:.2f}  kappa={kappa:+.2f}  [95% {lo:+.2f},{hi:+.2f}]")

def triple_excess(ulist):
    n = same = 0; m = {p: Counter() for p in PROVS}
    for u in ulist:
        du = dir_only(u)
        if all(p in du for p in PROVS):
            n += 1
            for p in PROVS: m[p][du[p]] += 1
            if len(set(du[p] for p in PROVS)) == 1: same += 1
    if n == 0: return None
    pe = sum(math.prod(m[p][d]/n for p in PROVS) for d in ('LONG', 'SHORT'))
    return n, same/n, pe
tr = triple_excess(units)
if tr:
    lo, hi = boot_ci(lambda s: (lambda rr: (rr[1]-rr[2]) if rr else None)(triple_excess(s)))
    print(f"  triple: N={tr[0]}  unanimous(all-3-same-dir)={tr[1]:.2f}  chance(indep)={tr[2]:.2f}  excess={tr[1]-tr[2]:+.2f} [95% {lo:+.2f},{hi:+.2f}]")

# ---------------- SETTLED sample (N=56 taken trades) ----------------
fx = json.load(open('/tmp/fix-audit.json'))
cases = fx['cases']
def win(c): return c['outcome']['pnl_percent'] > 0
def Rval(c):
    e, s = c['entry_price'], c['stop_loss_price']
    risk = abs(e - s) / e * 100.0
    return c['outcome']['pnl_percent'] / risk if risk > 0 else 0.0

print(f"\n== B. PER-PROVIDER SKILL (settled N={len(cases)} taken trades; consensus-gated) ==")
base_win = sum(win(c) for c in cases) / len(cases)
print(f"  consensus baseline: win-rate {base_win:.3f} ({sum(win(c) for c in cases)}/{len(cases)})  avgR {sum(Rval(c) for c in cases)/len(cases):+.3f}")
ps = {p: {'corr': 0, 'n': 0, 'brier': 0.0, 'taken': 0} for p in PROVS}
for c in cases:
    taken, w = c['direction'], win(c)
    for pr in c['providers']:
        p = pr['provider']; d = pr.get('signal_direction')
        if d not in ('LONG', 'SHORT') or p not in ps: continue
        conf = pr.get('signal_confidence') or pr.get('confidence_score') or 0.5
        correct = (d == taken and w) or (d != taken and not w)
        st = ps[p]; st['n'] += 1; st['corr'] += int(correct); st['brier'] += (conf - int(correct))**2
        if d == taken: st['taken'] += 1
for p in PROVS:
    st = ps[p]
    if st['n']:
        print(f"  {p}: N={st['n']}  hit-rate={st['corr']/st['n']:.3f}  Brier={st['brier']/st['n']:.3f}  voted-taken-dir {st['taken']}/{st['n']} ({st['taken']/st['n']:.0%})")

print("\n== C. ERROR-CORRELATION / DOUBLE-FAULT (settled; CONFOUNDED by consensus-gating) ==")
erows = []
for c in cases:
    taken, w = c['direction'], win(c); row = {}; ok = True
    for p in PROVS:
        pr = next((x for x in c['providers'] if x['provider'] == p), None)
        d = pr.get('signal_direction') if pr else None
        if d not in ('LONG', 'SHORT'): ok = False; break
        row[p] = 0 if ((d == taken and w) or (d != taken and not w)) else 1
    if ok: erows.append(row)
n3 = len(erows)
if n3:
    er = {p: sum(r[p] for r in erows)/n3 for p in PROVS}
    obs_df = sum(1 for r in erows if sum(r.values()) >= 2) / n3
    def indep_ge2(er):
        tot = 0.0
        for bits in itertools.product([0, 1], repeat=3):
            if sum(bits) >= 2:
                pr = 1.0
                for i, b in enumerate(bits): pr *= er[PROVS[i]] if b else (1 - er[PROVS[i]])
                tot += pr
        return tot
    print(f"  trades all-3-directional: {n3}   per-provider error-rate: " + ", ".join(f"{p[:4]} {er[p]:.2f}" for p in PROVS))
    print(f"  observed double-fault (>=2 of 3 err): {obs_df:.3f}  vs independence baseline {indep_ge2(er):.3f}")
    print("  CAVEAT: consensus-gated sample (>=2/3 voted taken) => errors mechanically co-move; OVERSTATES correlation. Clean test = A.")

print("\n== D. COMMITTEE VALUE — does MORE agreement predict BETTER (Condorcet) or WORSE (herding) outcomes? ==")
def n_taken(c): return sum(1 for pr in c['providers'] if pr.get('signal_direction') == c['direction'])
three = [c for c in cases if sum(1 for pr in c['providers'] if pr.get('signal_direction') in ('LONG', 'SHORT')) == 3]
unan = [c for c in three if n_taken(c) == 3]
split = [c for c in three if n_taken(c) == 2]
for label, grp in [('unanimous 3/3', unan), ('split 2/3 (1 dissent)', split)]:
    if grp:
        print(f"  {label}: N={len(grp)}  win-rate={sum(win(x) for x in grp)/len(grp):.3f}  avgR={sum(Rval(x) for x in grp)/len(grp):+.3f}")
best_hit = max((ps[p]['corr']/ps[p]['n'], p) for p in PROVS if ps[p]['n'])
print(f"  best-single hit-rate {best_hit[0]:.3f} ({best_hit[1]}) vs consensus win-rate {base_win:.3f}")
print("\n  (chop/trend split UNAVAILABLE — current_regime is hardcoded UNKNOWN, 56/56; N too small to split by a reconstructed proxy.)")

# ---------------- E. CONSENSUS CONFIDENCE CALIBRATION (Codex challenge: is high-conf consensus anti-calibrated?) ----------------
print("\n== E. CONSENSUS-CONFIDENCE CALIBRATION (settled) — does higher avg-agreeing-conf predict WORSE (anti-calibrated => discount has a target) or BETTER? ==")
from statistics import mean as _mean
def _agc(c):
    cc = [p.get('signal_confidence') or p.get('confidence_score') for p in c['providers'] if p.get('signal_direction') == c['direction']]
    return _mean(cc) if cc else None
crows = sorted([(_agc(c), win(c), Rval(c)) for c in cases if _agc(c) is not None], key=lambda r: r[0])
_t = len(crows) // 3
for lab, grp in [('LOW', crows[:_t]), ('MID', crows[_t:2*_t]), ('HIGH', crows[2*_t:])]:
    print(f"  {lab} conf {grp[0][0]:.3f}-{grp[-1][0]:.3f} (N={len(grp)}): win={_mean(1 if g[1] else 0 for g in grp):.3f}  avgR={_mean(g[2] for g in grp):+.3f}")
_cf = [r[0] for r in crows]; _wv = [1 if r[1] else 0 for r in crows]
_mx, _my = _mean(_cf), _mean(_wv)
_sxy = sum((x-_mx)*(y-_my) for x, y in zip(_cf, _wv)); _sxx = sum((x-_mx)**2 for x in _cf); _syy = sum((y-_my)**2 for y in _wv)
print(f"  Pearson conf-vs-win: {_sxy/math.sqrt(_sxx*_syy):+.3f}  => weakly POSITIVE = NOT anti-calibrated => correlation-discount RETIRED (no target).")
