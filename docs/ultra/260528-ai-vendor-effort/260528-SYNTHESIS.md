# Ultra DeepThink — Which AI-vendor reasoning effort to use?

Date: 2026-05-28. Sources: Codex (llm-proxy), Gemini (llm-proxy), Claude (data-digger + Explore subagents).

## Verified facts (all three agree)

- **Vendors / models**: Anthropic `claude-opus-4-7`, OpenAI `gpt-5.5`, Google `gemini-3.1-pro-preview` — `ai-common/.../AiModel.kt:22-24`.
- **Current effort settings** (`core/.../AppConfig.kt:68-76`, commit `5cbb385` "tuned-max AI reasoning"):
  - Anthropic `aiAnthropicThinkingEffort = "xhigh"` (range low|medium|high|xhigh|**max**) + maxTokens 128k
  - OpenAI `aiOpenAiReasoningEffort = "high"` (range none|low|medium|high|**xhigh**) + maxOutputTokens 128k
  - Gemini `aiGeminiThinkingLevel = "high"` (range minimal|low|medium|**high**=max) + maxOutputTokens 65,536 (model ceiling)
  - timeout 300s; daily spend cap $30 (code) / $10 (.env.paper.example)
  - **NB: "tuned-max" is actually "near-max" — Anthropic & OpenAI sit one notch below their ceilings; only Gemini is at its true max.**
- **Call pattern**: timer-driven cycle every **240 min (4h)**; 2 symbols (BTC, ETH); all 3 providers fan out **in parallel per symbol**; consensus gate requires **≥2/3 providers to agree** (`strategy/.../DecisionEngineImpl.kt:103,140,160`) before any order. ≈36 AI calls/day (~1,080/month).
- AI is on the signal→decision path but **not** inside millisecond order submission; the 4-hour cycle is the scheduling unit.
- Truncation (`max_tokens`/`MAX_TOKENS`) is treated as `MALFORMED_RESPONSE` → that provider's vote is dropped.

## The disagreement

| | Codex | Gemini | Claude (adjudication) |
|---|---|---|---|
| Recommendation | **Keep** current (xhigh/high/high); don't escalate to max; A/B before live | **Downgrade to "medium"** all 3 + cut timeout to 60–90s | **Keep near-max; don't cut reactively, don't escalate; fix guardrails; then A/B** |
| Latency | Not on the order path; 4h cycle | "Strictly latency-critical; alpha decays in seconds" | **Gemini is wrong** — 4h cadence makes ~1–3 min reasoning negligible (<1% of cycle). HFT framing misapplied. Cutting timeout to 60s would *cause* dropped votes. |
| Cost | Minor risk: cap checked once/cycle, can overshoot | Strong: max reasoning burns $30 cap, disables bot early | Cap-overshoot point is valid. **The "Anthropic cost undercount" was later disproven** — cap is dollar-accurate (see addendum). |
| Truncation/quorum | Handled (good) | Strong: high thinking + 65k Gemini cap risks dropped votes → quorum break | **Valid** — monitor MALFORMED_RESPONSE rate, Gemini most exposed |

## Decisive consideration

"Maximize **outcome**" = trading P&L, not reasoning verbosity. **No party has evidence that higher effort improves P&L.** The consensus gate (2/3 vote + confidence averaging) already denoises individual-model output, structurally shrinking the marginal value of squeezing max reasoning from any single model. So the honest answer is *measure*, not *argue*.

## Recommendation

1. **Hold the current near-max tier** (Anthropic `xhigh`, OpenAI `high`, Gemini `high`). Reject Gemini's latency-driven downgrade (premised on a cadence misread). Reject escalating to `max` (no evidence of edge; raises cost/truncation). Keep timeout at 300s — do **not** cut it.
2. **Fix the guardrails the effort choice exposes — before trusting any high-effort run:**
   - ~~**Anthropic thinking-token cost undercount**~~ — **CORRECTION (verified 2026-05-28, see addendum):** this is NOT a dollar-level bug. Anthropic bills extended thinking *inside* `usage.output_tokens` at the $25/MTok output rate, which the code already charges, so the spend cap is dollar-accurate even at max effort. `thinkingTokens = null` is only a telemetry/attribution gap (audit column null); `thinkingPerMTok = 25.0` is dead config that would **double-count** if "fixed."
   - **Spend-cap overshoot**: checked once before the symbol loop (`AnalysisCycleWorker.kt:162`); remaining calls continue after the cap trips. Matters more as the universe grows.
   - **Audit-save failures swallowed** (`OpenAiAnalysisProvider.kt:164`) → cap goes blind.
3. **Then decide empirically** via the A/B both providers suggested: paper-trade `high` vs `medium` (optionally vs `max`) using the existing `OutcomeReconciliationWorker` (win-rate/P&L) and `EventType.AI_CALL_LATENCY` telemetry. Let measured P&L pick the level per vendor.

**Bottom line:** the effort knob is probably *not* your highest-leverage lever right now — the cost-accounting and quorum guardrails are. Keep effort where it is, fix the accounting, and let a paper A/B (not intuition) choose between `high` and `medium`.
