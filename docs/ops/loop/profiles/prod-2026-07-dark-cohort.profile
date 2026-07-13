# PROD deployment profile — v2 dark-accrual cohort (2026-07-11 10:20:43Z → ~07-25)
# For decisionReplay --mode=trend-sweep / --mode=maker-fill PRIMARY runs (--profile=<this file>).
# Every key REQUIRED by loadChronoProfile (DecisionReplayMain.kt) — drives BOTH the chronological
# gate chain AND the exit-sim geometry; the runner echoes + sha256-hashes this file into the report.
#
# PROVENANCE (verified 2026-07-13):
#   1. Boot line 2026-07-12 13:07:26Z, container 63061b1 (AppConfig resolved: cycleMin:120/
#      cooldownMin:60, antiWhipsaw=true(stops:3/lookback:4c/cooldown:2c), dailyLoss:3.0/
#      weeklyLoss:7.0/riskPerTrade:1.0, exitAtr=true(int:60/stopMult:1.25/rr:1.6)).
#   2. docker-inspect of the prod container env (MARKETDUMP_*): ZERO Coolify overrides for any
#      key below beyond ANALYSIS_CYCLE_INTERVAL_MINUTES=120 / ANTI_WHIPSAW_ENABLED=true /
#      EXIT_ATR_ENABLED=true — every other value = the AppConfig.kt default, unoverridden
#      (reversalShadowMode=true AppConfig:129; exitAtrPeriod=14; clamps 0.8/8.0; path "5";
#      taker fee 5.5bps / slip 2.0bps = the registered cost model).
#   3. Values IDENTICAL under both cohort images (a50f265, 63061b1) — the Gate A/B increment
#      changed no live defaults and the env was not touched.

# --- Chronological gate chain (ChronoProfile) ---
cycleMinutes=120
cooldownMinutes=60
antiWhipsawEnabled=true
antiWhipsawStopCountThreshold=3
antiWhipsawLookbackCycles=4
antiWhipsawCooldownCycles=2
maxDailyLossPercent=3.0
maxWeeklyLossPercent=7.0
maxRiskPerTradePercent=1.0
reversalShadowMode=true

# --- Exit-simulation geometry (simConfig; split-fee knobs are force-cleared by the loader) ---
exitAtrInterval=60
exitAtrPeriod=14
exitAtrStopMultiplier=1.25
exitRewardRiskRatio=1.6
exitMinStopPercent=0.8
exitMaxStopPercent=8.0
exitBacktestPathInterval=5
exitBacktestFeeBps=5.5
exitBacktestSlippageBps=2.0
