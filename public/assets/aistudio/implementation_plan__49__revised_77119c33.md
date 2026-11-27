# Gemini Model Reliability, Default Selection & Silent Failover Plan (Revised)

This plan fixes the root causes behind Gemini connection and failover failures, lets you choose one persistent default model while automatically switching through the other active Gemini text models when it fails, enforces a balanced 30-second deadline per model call with quick failover, and ensures no banner or message appears after a successful response is displayed. This revision keeps all three confirmed decisions and adds the safeguards the first draft was missing: a per-lookup budget, model cooldowns, a network-down short-circuit, and generation-aware request payloads.

---

## User Review & Critical Decisions

> [!IMPORTANT]
> The three confirmed decisions below are unchanged and govern the implementation.

- **Confirmed Decision 1 — Persistent Default + Checkmark on Working Model**: You select and keep one **Default** Gemini model (`Default` badge preserved). Whenever the default fails, the app automatically switches through the remaining active models; whichever model succeeds becomes the active working model highlighted with a **checkmark (`✓`)** in the model list, while your chosen Default model remains saved as your Default.
- **Confirmed Decision 2 — Balanced 30s Per-Model Deadline & Quick Switch**: Each Gemini model request gets a **30-second total call deadline** (`connect 10s / read 30s / write 15s / callTimeout 30s`) and switches **quickly** to the next model on failure instead of sleeping on the same overloaded model or aborting early on timeouts.
- **Confirmed Decision 3 — Full Active Gemini Pool & Silent Success**: All active Gemini text-generation models returned by Google's `v1beta/models` endpoint (excluding only retired families such as `1.x` and `2.0`, and non-text media models) remain eligible in the catalog and backup pool. After any successful response (primary or backup) is displayed, **no notice or banner** appears on screen.

> [!WARNING]
> **Refinements added in this revision (please confirm).** None of them changes a confirmed decision; each closes a gap that would have undone it in practice.
>
> - **R1 — Per-lookup budget.** The pool stays full, but one lookup attempts at most **6 models and 75 seconds in total**. Without it, 8 failing models at 30s each would spin for 4+ minutes. Models that already failed go into cooldown (R2), so pressing **Retry** continues the sweep with the untried models.
> - **R2 — Model cooldowns.** A model that just failed is skipped for a short time. Without it, a dead Default would cost 30 seconds on every single search.
> - **R3 — Network-down short-circuit.** If the failure is clearly the device network, stop immediately instead of trying every model.
> - **R4 — Systematic-400 stop.** If the same 400 persists on two different generations after the heal, stop and report a request-format problem instead of burning quota on every model.
> - **R5 — Generation-aware payloads.** Failover now crosses `2.5`, `3.x` and `4.x`, whose accepted request fields differ. One shared payload would be rejected by some of them.

---

## 1. Overview & Core Concept

- **What It Fixes**: Eliminates premature aborts (a 15s read timeout throwing on model #1 without failover, OkHttp call timeouts misclassified as offline, a 3-attempt cap blocking the remaining models) and restores healthy fallback capacity (such as the `2.5` series while it is still live alongside `3.x` and `4.x`).
- **Who It Helps**: Anyone running German grammar lookups or translations on Google Gemini who wants set-and-forget reliability when one model endpoint is slow, congested (`503`), rate-limited (`429`) or temporarily incompatible.
- **Key Value**: Fast, silent recovery across the active Gemini models, a bounded worst-case wait per lookup, no repeated 30s penalties from a model that is known to be down, and a clear distinction in Settings between your saved **Default** and the **checkmarked** last working model.

---

## 2. User Experience & Visual Design

- **Key User Flows**:
  1. **Choosing Your Default Gemini Model**
     - Open AI Settings and tap a Gemini model from the live dropdown list.
     - That model becomes your **Default** (clean Material 3 `Default` badge) and also the active model (`✓`). Tapping a model is the only way the Default changes.
  2. **Automatic Failover During a Lookup**
     - A lookup starts with your saved **Default** model, unless it is in cooldown (R2), in which case it starts with the next candidate.
     - If a model fails (`503`, `30s` timeout, `429`, `404`, other `5xx`, empty or unparseable output, or an unhealed `400`), the engine switches to the next candidate in the deterministic order of section 4.
     - The moment any model succeeds, **the grammar result renders immediately with zero popups, toasts or failover banners.** Any earlier error banner is cleared when a new lookup starts and again on success.
  3. **State in Settings**
     - The Default model keeps its `Default` badge. The model that last succeeded shows the **`✓` checkmark**. When they are the same model, that one row shows both.
     - When the Default succeeds again, the checkmark returns to it.
     - If the saved Default is no longer in Google's live list, it is **not** silently replaced. Settings shows a small "Default model unavailable" line, lookups skip it, and the active model keeps working until you pick a new Default.
  4. **Total Exhaustion Error State**
     - Only when the lookup budget (R1) is spent or every eligible model has failed does the existing collapsible `GenerationErrorBanner` appear, with a plain-language cause, `Retry` / `Settings` actions (`48dp` minimum targets), a **Details** expander listing each attempt (model, status, short message) and a **Copy diagnostics** button (API key redacted). `Retry` continues with the models not yet tried.

---

## 3. Key Product Decisions & Trade-Offs

- **Decision 1 — Fix Timeout Classification & Timeout Failover**
  - *Chosen Approach*: Configure OkHttp with `connectTimeout = 10s`, `readTimeout = 30s`, `writeTimeout = 15s`, `callTimeout = 30s`. Classify by exception type, not by `ConnectivityManager`:
    - `SocketTimeoutException` and `InterruptedIOException("timeout")` = **model timeout**: fail over to the next candidate.
    - `UnknownHostException`, `ConnectException`, `NoRouteToHostException`, TLS handshake failures = **network down**: stop (R3).
    - A user cancel (`CancellationException`, `IOException("Canceled")`) is neither: stop silently, no banner, no cooldown.
    - Two consecutive timeouts on two different models also count as network trouble: stop sweeping and show the banner.
  - *Why*: `ConnectivityManager` can report offline on VPNs and captive portals, and can report online on a dead link. The exception type is the reliable signal.
  - *Alternatives Considered*: Keeping 15s (too short for conjugation and thinking models); retrying the same timed-out model (doubles latency on a stuck endpoint).

- **Decision 2 — Quick Failover Across the Active Gemini Pool, Bounded per Lookup (R1)**
  - *Chosen Approach*: Remove the old "3 failures and stop" cap, and replace it with a budget per lookup: **at most 6 models, 75 seconds total wall-clock**. Never start an attempt with less than 8 seconds left; the last attempt gets `min(30s, remaining)`. Failover is immediate (no same-model sleeps), with at most **one** in-place healed retry for an HTTP 400.
  - *Why*: A bounded budget keeps the "all active models" promise reachable (failed models go into cooldown, so `Retry` moves on to untried ones) without a four-minute spinner or a quota burn.
  - *Pool eligibility*: every `generateContent` model from `v1beta/models` whose ID starts with `models/gemini-`, minus retired generations (`1.x`, `2.0`, a single constant list) and non-text families, matched by dash-separated **tokens** not substrings (`embedding`, `aqa`, `imagen`, `veo`, `lyria`, `tts`, `image`, `live`, `audio`, `robotics`, `computer`, `omni`, `nano`, `banana`, `research`). A stale entry that Google still lists but rejects is handled by the 404 cooldown, so the list stays data-driven.

- **Decision 3 — Separate `Default` from Active Checkmark & Suppress Post-Success Banner**
  - *Chosen Approach*: Two preference keys per provider: `defaultGeminiModel` (written only when the user taps a model) and `activeGeminiModel` (written on every success). Failover never touches the Default. `FailoverNoticeBanner` is not emitted on success.
  - *Migration*: if the legacy single `selectedModel` exists and the new keys do not, copy it into both once.
  - *Why*: Matches your requirement that one model stays your default, backups take over automatically, the working model shows the checkmark, and nothing distracts you once results load.

- **Decision 4 — Model Cooldowns (R2)**
  - *Chosen Approach*: An in-memory, thread-safe map `modelId -> cooldownUntil`. Candidates in cooldown are skipped. If **every** candidate is in cooldown, try the one whose cooldown ends soonest. A success clears that model's cooldown. Cooldowns are not persisted: they reset when the app restarts.
  - *Why*: Without it, every search re-pays the full 30s on a Default that is known to be down.

- **Decision 5 — Generation-Aware Payloads (R5)**
  - *Chosen Approach*: Build the request from the model ID before sending, so a model is not first rejected and then healed. Parse the generation from the ID (tolerating IDs such as `gemini-4-flash` with no minor version) and apply:

| Generation | Sampling (`temperature`, `topP`, `topK`) | `candidateCount`, penalties | Thinking config |
|---|---|---|---|
| 3.0 and newer | Do not send | Do not send | `thinkingLevel: low` (never MINIMAL, never `thinkingBudget`) |
| 2.5 | Optional low temperature | Do not send | Flash / Flash-Lite: `thinkingBudget: 0`. Pro: omit |
| `-latest` alias or unknown | Do not send | Do not send | Omit |

  - Always: user turn last (no prefilled model turn), structured output through `responseMimeType` (+ schema), `maxOutputTokens` omitted or at least 8192 (thinking tokens count toward it), model ID normalized (a `models/x` entry must never become `models/models/x`), API key in the `x-goog-api-key` header, never in the URL.
  - The one healed HTTP 400 retry then parses Google's error message, removes the named field (or falls back to the minimal payload) and stores the finding per generation, so later requests skip the wasted attempt.
  - *Why*: Google documents sampling parameters as deprecated from Gemini 3.6 onward (future generations return 400), rejects `candidateCount` on Gemini 3+, and rejects `thinkingLevel: MINIMAL` and `thinkingBudget` on Gemini 3.8. Failing over across generations with one shared payload would fail on exactly the newest models. The exact `thinkingLevel` casing and valid levels are an assumption to confirm with recorded error fixtures.

---

## 4. Technical Architecture & Data Strategy *(Technical Reference)*

- **Architecture & Failover Flow**:

```text
AI Settings & Search Screen (Compose UI)
  Rows: [Default] badge on the chosen default, [✓] on the active model
  Result screen: clean result, NO post-success banner; error banner cleared on success
            │
            ▼
Selection & Catalog Repository
  Stores defaultGeminiModel (user-pinned) and activeGeminiModel (✓)
  Keeps all active Google v1beta/models text models (2.5 / 3.x / 4.x)
  Builds the candidate queue per lookup (order below), skipping cooldowns
            │
            ▼
Gemini Policy Executor (budget: 6 models / 75 s per lookup)
  OkHttp: connect=10s | read=30s | write=15s | callTimeout=30s
  Per candidate: generation-aware payload -> request -> classify
```

- **Outcome classification**:

| Outcome | Same-model retry | Next step | Cooldown |
|---|---|---|---|
| 200 valid JSON | none | Return, set active (`✓`), clear this model's cooldown, keep Default | none |
| 200 empty, truncated or unparseable | none | Next model | 2 min |
| 200 SAFETY or blocked prompt | none | **Stop**, specific message | none |
| 400 | one healed retry (strip rejected field) | Next model; R4 applies | 10 min if the heal fails |
| 401 / 403 | none | **Stop** (key rejected, name the key source) | none |
| 404 | none | Next model | 24 h |
| 429 | none | Next model | 5 min, or `Retry-After` if longer (cap 30 min) |
| 500, 502, 503, 504 | none | Next model | 2 min |
| Model timeout (30s) | none | Next model | 2 min |
| Network down | none | **Stop** (R3) | none |
| User cancel | none | **Stop** silently | none |

- **R4 rule**: if the same 400 remains after the heal on two different generations, stop and show "request format rejected" with Details, and do not try the rest of the pool.

- **Candidate order (deterministic)**:
  1. `defaultGeminiModel`, unless in cooldown or no longer listed.
  2. `activeGeminiModel`, if it differs (it worked last).
  3. The rest, sorted by: stability (stable, then preview, then `-latest` alias); then tier (Flash, Flash-Lite, Pro, others); then **a generation different from the one that just failed** (services in one generation tend to fail together); then newest version.

- **Data Model & State**:
  - **Preference keys**: `defaultGeminiModel` and `activeGeminiModel`, per provider. Selecting a model in Settings writes both; a success writes only the active one.
  - **In-memory**: `cooldowns`, the per-generation payload findings, and a per-lookup `AttemptReport` list (model, resolved `modelVersion`, HTTP status, short message, classification, duration). Reports are shown only in the total-failure banner and never contain the API key.

- **Verification Plan**:
  1. `Timeout`, `503`, `429`, `404`, other `5xx`, empty and unparseable output each trigger quick failover until a backup succeeds, across `2.5`, `3.x` and `4.x` fixtures.
  2. `OkHttpClient` enforces `readTimeout = 30s` and `callTimeout = 30s`; a hung model hands off at 30s, not later.
  3. A lookup never exceeds 6 attempts or 75s, never starts an attempt with under 8s left, and `Retry` continues with the models not yet tried.
  4. Cooldowns: a failed Default is skipped on the next lookup; a success clears the cooldown; if every candidate is cooling down, the soonest-expiring one is tried.
  5. `UnknownHostException` / `ConnectException` stop immediately; two consecutive timeouts on different models stop; a user cancel produces no banner and no cooldown.
  6. Payload golden tests per generation: no sampling, `candidateCount` or prefill for `3.x`+, aliases and unknown IDs; `thinkingLevel` never MINIMAL and `thinkingBudget` never sent to `3.x`; `models/x` never becomes `models/models/x`; the key is never in a URL or in diagnostics.
  7. A recorded 400 triggers exactly one healed retry; the same 400 on two generations stops the sweep (R4).
  8. The Default stays unchanged after failover while the succeeding backup becomes active and `failoverNotice` stays `null`; when the Default succeeds again the checkmark returns to it.
  9. A Default missing from the live list is not overwritten and shows the "unavailable" line; legacy `selectedModel` migrates into both keys once.
  10. An earlier error banner is cleared when a new lookup starts and on success.
  11. `ApiKeyDialog` Compose test: the `Default` badge stays on the chosen default while the `✓` highlights the automatically switched working model, in DE, EN and AR (RTL).
- **Suggested rollout order**: (1) timeout configuration and classification, (2) generation-aware payloads and the healed retry, (3) the budgeted failover loop with cooldowns, (4) the Default/active split and Settings UI, (5) banner behavior and diagnostics.
