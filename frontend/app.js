/* =====================================================================
   Cooldown — Vanilla JavaScript Frontend
   No React, no bundler, no external libraries.
   All rate-limiting decisions come directly from the Java 21 backend.
   ===================================================================== */

// Backend URL: automatically uses localhost:8080 when opened locally.
// To point a deployed static site at a different backend URL, set window.COOLDOWN_API_URL
// before loading this script, or update the fallback URL below.
const API_BASE =
  window.COOLDOWN_API_URL ||
  (window.location.hostname === "localhost" || window.location.hostname === "127.0.0.1"
    ? "http://127.0.0.1:8080/api"
    : "https://cooldown-java-backend-production.up.railway.app/api");

const ALGO_META = {
  "fixed-window": {
    label: "Fixed Window",
    full: "Fixed Window Counter",
    pillClass: "algo-fixed",
    color: "#64748b",
  },
  "sliding-window-counter": {
    label: "Sliding Window",
    full: "Sliding Window Counter",
    pillClass: "algo-sliding",
    color: "#2563eb",
  },
  "token-bucket": {
    label: "Token Bucket",
    full: "Token Bucket",
    pillClass: "algo-bucket",
    color: "#334155",
  },
  "naive-sliding-window-log": {
    label: "Naive Log",
    full: "Naive Sliding Window Log",
    pillClass: "algo-naive",
    color: "#94a3b8",
  },
};

const BENCHMARK_PRESETS = {
  boundary: {
    label: "Boundary stress",
    requestCount: 1000,
    clientCount: 1,
    pattern: "boundary-clustered",
    limit: 5,
    windowMs: 10000,
    seed: 42,
    tokenBucketCapacity: 5,
    tokenBucketRefillRatePerSecond: 0.5,
  },
  spike: {
    label: "Spike 100 players",
    requestCount: 10000,
    clientCount: 100,
    pattern: "spike",
    limit: 5,
    windowMs: 10000,
    seed: 42,
    tokenBucketCapacity: 5,
    tokenBucketRefillRatePerSecond: 0.5,
  },
  many: {
    label: "Many clients 1k",
    requestCount: 20000,
    clientCount: 1000,
    pattern: "boundary-clustered",
    limit: 5,
    windowMs: 10000,
    seed: 42,
    tokenBucketCapacity: 5,
    tokenBucketRefillRatePerSecond: 0.5,
  },
};

// Simple single state object so data flow is easy to follow.
const state = {
  serverReady: false,
  apis: [],
  activeApiId: "matchmaking",
  feed: [], // Unified list of manual + simulated requests (newest first)
  feedSeq: 0,
  feedFilter: "all", // "all" | "manual" | "simulated"
  busy: false,

  // Boundary Burst replay state
  boundaryData: null,
  replayTimer: null,
  replayIndex: 0,

  // Benchmark state
  selectedPreset: "boundary",
};

// Tiny helper for DOM lookups
const $ = (id) => document.getElementById(id);

// Show a brief toast notification
let toastTimer = null;
function showToast(msg) {
  const el = $("toast");
  el.textContent = msg;
  el.classList.remove("hidden");
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => el.classList.add("hidden"), 2600);
}

// Escape text before injecting into HTML
function escapeHtml(str) {
  return String(str)
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;");
}

// Format quota/tokens clearly for window, sliding-window, and token-bucket algorithms.
function formatQuotaText(decision) {
  if (!decision) return "-";
  if (decision.algorithm === "token-bucket" && typeof decision.tokensRemaining === "number") {
    const left = decision.tokensRemaining.toFixed(1).replace(/\.0$/, "");
    if (!decision.allowed) {
      const waitSec = Math.max(1, Math.ceil((decision.retryAfterMs || 1000) / 1000));
      return `${left} tokens left (refills in ${waitSec}s)`;
    }
    return `${left} / ${decision.limit} tokens left`;
  }
  if (decision.algorithm === "sliding-window-counter" && typeof decision.estimatedCount === "number") {
    const value = decision.allowed ? decision.estimatedCount : decision.estimatedCount + 1;
    // Use 2 decimals only if a blocked value is barely over the limit (e.g. 5.04 vs 5.0).
    const nearEdge = !decision.allowed && value > decision.limit && value < decision.limit + 0.05;
    const est = (nearEdge ? value.toFixed(2) : value.toFixed(1)).replace(/\.0+$/, "");
    if (!decision.allowed) {
      const waitSec = Math.max(1, Math.ceil((decision.retryAfterMs || 1000) / 1000));
      return `${est}/${decision.limit} (wait ${waitSec}s)`;
    }
    return `${est}/${decision.limit} est`;
  }
  const used = Math.max(0, decision.limit - decision.remaining);
  if (!decision.allowed) {
    const waitSec = Math.max(1, Math.ceil((decision.retryAfterMs || 1000) / 1000));
    return `${used}/${decision.limit} (wait ${waitSec}s)`;
  }
  return `${used}/${decision.limit} used`;
}

// Short readable timestamp like 22:44:19.3
function formatTimeShort(ms) {
  if (!ms) return "-";
  const d = new Date(ms);
  const hh = String(d.getHours()).padStart(2, "0");
  const mm = String(d.getMinutes()).padStart(2, "0");
  const ss = String(d.getSeconds()).padStart(2, "0");
  const tenths = Math.floor(d.getMilliseconds() / 100);
  return `${hh}:${mm}:${ss}.${tenths}`;
}

function getActiveApi() {
  return state.apis.find((a) => a.preset.id === state.activeApiId) || state.apis[0] || null;
}

function setActionButtonsDisabled(disabled) {
  [
    "send-one-btn",
    "send-burst-btn",
    "run-isolation-btn",
    "run-real-boundary-btn",
    "save-policy-btn",
    "boundary-run-btn",
    "bench-run-btn",
    "reset-all-btn",
  ].forEach((id) => {
    const el = $(id);
    if (el) el.disabled = disabled;
  });
}

/* =====================================================================
   1. Backend Health Check & Cold-Start Wake-Up Loop
   ===================================================================== */
async function checkBackendHealth(maxWaitMs = 90000) {
  const pill = $("backend-status");
  const statusText = $("backend-status-text");
  const banner = $("wakeup-banner");
  const wakeupText = $("wakeup-text");
  const retryBtn = $("wakeup-retry-btn");

  const start = Date.now();
  let attempt = 0;

  setActionButtonsDisabled(true);
  pill.className = "status-pill status-checking";
  statusText.textContent = "Checking server…";
  retryBtn.classList.add("hidden");

  while (Date.now() - start < maxWaitMs) {
    attempt++;
    try {
      const controller = new AbortController();
      const timeoutId = setTimeout(() => controller.abort(), 8000);
      const res = await fetch(`${API_BASE}/health`, { signal: controller.signal });
      clearTimeout(timeoutId);

      if (res.ok) {
        const data = await res.json();
        state.serverReady = true;
        pill.className = "status-pill status-online";
        statusText.textContent = `Connected · ${data.runtimeVersion || "Java"}`;
        banner.classList.add("hidden");
        setActionButtonsDisabled(false);
        await loadApis();
        return true;
      }
    } catch {
      // Server may still be waking up on free-tier hosting.
    }

    if (attempt >= 1) {
      banner.classList.remove("hidden");
      const elapsedSec = Math.round((Date.now() - start) / 1000);
      wakeupText.textContent = `Waking up the server (${elapsedSec}s)… first visit can take up to a minute.`;
      statusText.textContent = "Waking up…";
    }

    await new Promise((r) => setTimeout(r, 4000));
  }

  state.serverReady = false;
  pill.className = "status-pill status-offline";
  statusText.textContent = "Server offline";
  banner.classList.remove("hidden");
  wakeupText.textContent = `Could not reach backend at ${API_BASE}. Make sure the Java server is running.`;
  retryBtn.classList.remove("hidden");
  return false;
}

/* =====================================================================
   2. Tab Navigation
   ===================================================================== */
function initTabs() {
  document.querySelectorAll(".tab-btn").forEach((btn) => {
    btn.addEventListener("click", () => {
      const target = btn.dataset.tab;
      document.querySelectorAll(".tab-btn").forEach((b) => {
        const active = b.dataset.tab === target;
        b.classList.toggle("active", active);
        b.setAttribute("aria-selected", String(active));
      });
      document.querySelectorAll(".tab-panel").forEach((panel) => {
        panel.classList.toggle("active", panel.id === `panel-${target}`);
      });

      // Auto-run Boundary Burst the first time the tab is opened
      if (target === "boundary" && !state.boundaryData && state.serverReady) {
        runBoundaryDemo(true);
      }
    });
  });
}

/* =====================================================================
   3. Gaming APIs & Policy Editor
   ===================================================================== */
async function loadApis() {
  const res = await fetch(`${API_BASE}/game/apis`);
  if (!res.ok) throw new Error("Failed to load APIs");
  const data = await res.json();
  state.apis = data.apis || [];
  renderApiTabs();
  renderActiveApiDetails();
}

function renderApiTabs() {
  const wrap = $("api-tabs");
  wrap.innerHTML = state.apis
    .map((api) => {
      const meta = ALGO_META[api.algorithm] || ALGO_META["fixed-window"];
      const active = api.preset.id === state.activeApiId;
      const rule =
        api.algorithm === "token-bucket"
          ? `cap ${api.config.capacity} · ${api.config.refillRatePerSecond}/s`
          : `${api.config.limit} / ${api.config.windowMs / 1000}s`;
      return `
        <button
          type="button"
          class="api-tab ${active ? "active" : ""}"
          role="tab"
          aria-selected="${active}"
          data-api-id="${escapeHtml(api.preset.id)}"
        >
          <span class="api-tab-name">${escapeHtml(api.preset.shortName || api.preset.name)}</span>
          <span class="api-tab-meta">${escapeHtml(meta.label)} · ${escapeHtml(rule)}</span>
        </button>
      `;
    })
    .join("");

  wrap.querySelectorAll(".api-tab").forEach((btn) => {
    btn.addEventListener("click", () => {
      state.activeApiId = btn.dataset.apiId;
      renderApiTabs();
      renderActiveApiDetails();
    });
  });
}

function syncPolicyFieldVisibility() {
  const isBucket = $("policy-algo").value === "token-bucket";
  $("window-fields").classList.toggle("hidden", isBucket);
  $("bucket-fields").classList.toggle("hidden", !isBucket);
}

function renderActiveApiDetails() {
  const api = getActiveApi();
  if (!api) return;
  const meta = ALGO_META[api.algorithm] || ALGO_META["fixed-window"];

  $("active-api-name").textContent = api.preset.name;
  $("active-api-method").textContent = api.preset.method;
  $("active-api-endpoint").textContent = api.preset.endpoint;

  const pill = $("active-api-algo-pill");
  pill.textContent = meta.label;
  pill.className = `algo-pill ${meta.pillClass}`;

  $("active-api-policy-text").textContent =
    api.algorithm === "token-bucket"
      ? `Cap ${api.config.capacity}, +${api.config.refillRatePerSecond}/s`
      : `${api.config.limit} req / ${api.config.windowMs / 1000}s`;

  $("active-api-reason").textContent = `Recommended: ${
    (ALGO_META[api.preset.recommendedAlgorithm] || meta).label
  } — ${api.preset.recommendationReason}`;

  // Sync policy editor fields
  $("policy-algo").value = api.algorithm;
  $("policy-limit").value = api.config.limit;
  $("policy-window").value = Math.max(1, Math.round(api.config.windowMs / 1000));
  $("policy-capacity").value = api.config.capacity;
  $("policy-refill").value = api.config.refillRatePerSecond;
  $("policy-feedback").textContent = "";
  syncPolicyFieldVisibility();
}

async function handleSavePolicy(event) {
  event.preventDefault();
  const api = getActiveApi();
  if (!api) return;

  const algorithm = $("policy-algo").value;
  const limit = Math.max(1, parseInt($("policy-limit").value, 10) || 5);
  const windowSec = Math.max(1, parseInt($("policy-window").value, 10) || 10);
  const capacity = Math.max(1, parseInt($("policy-capacity").value, 10) || 5);
  const refillRatePerSecond = Math.max(0.1, parseFloat($("policy-refill").value) || 0.5);

  const payload = {
    algorithm,
    config: {
      limit,
      windowMs: windowSec * 1000,
      capacity,
      refillRatePerSecond,
    },
  };

  try {
    const res = await fetch(`${API_BASE}/game/apis/${api.preset.id}`, {
      method: "PATCH",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(payload),
    });
    const data = await res.json();
    if (!res.ok) {
      throw new Error(data.error?.message || "Failed to update policy");
    }
    await loadApis();
    $("policy-feedback").textContent = "Saved & reset.";
    showToast(`${api.preset.name} updated.`);
  } catch (err) {
    $("policy-feedback").textContent = err.message;
    showToast(`Error: ${err.message}`);
  }
}

/* =====================================================================
   4. Sending Real Requests (Manual, Burst, and Bot Isolation Test)
   ===================================================================== */
async function sendOneToApi(api, playerId, simulated = false) {
  const isGet = api.preset.method.toUpperCase() === "GET";
  const url = isGet
    ? `${API_BASE}${api.preset.endpoint.replace("/api", "")}?playerId=${encodeURIComponent(playerId)}`
    : `${API_BASE}${api.preset.endpoint.replace("/api", "")}`;

  const headers = {
    "x-player-id": playerId,
  };
  if (simulated) {
    headers["x-cooldown-simulated"] = "true";
  }
  if (!isGet) {
    headers["Content-Type"] = "application/json";
  }

  const res = await fetch(url, {
    method: api.preset.method,
    headers,
    body: isGet ? undefined : JSON.stringify({ playerId }),
  });

  const body = await res.json();
  const entry = {
    seq: ++state.feedSeq,
    apiId: api.preset.id,
    apiName: api.preset.shortName || api.preset.name,
    playerId,
    algorithm: body.decision?.algorithm || api.algorithm,
    allowed: Boolean(body.decision?.allowed),
    status: res.status,
    timestampMs: body.decision?.timestampMs || Date.now(),
    windowStartMs: body.decision?.windowStartMs ?? null,
    decision: body.decision,
    simulated,
    headers: {
      limit: res.headers.get("RateLimit-Limit") ?? String(body.decision?.limit ?? "-"),
      remaining: res.headers.get("RateLimit-Remaining") ?? String(body.decision?.remaining ?? "-"),
      reset: res.headers.get("RateLimit-Reset") ?? "-",
      retryAfter: res.headers.get("Retry-After") ?? "—",
    },
  };

  state.feed.push(entry);
  state.feed.sort((a, b) => a.timestampMs - b.timestampMs || a.seq - b.seq);
  if (state.feed.length > 200) state.feed.shift();
  return entry;
}

function renderLastResult(entry) {
  const card = $("last-result-card");
  const badge = $("last-result-badge");
  const title = $("last-result-title");
  const reason = $("last-result-reason");
  const headersGrid = $("last-headers");

  if (!entry) {
    card.className = "card result-card result-empty";
    badge.className = "decision-badge badge-idle";
    badge.textContent = "READY";
    title.textContent = "No request sent yet";
    reason.textContent = "Click Send 1 Request or Send Burst to inspect a live decision.";
    headersGrid.classList.add("hidden");
    return;
  }

  card.className = `card result-card ${entry.allowed ? "result-allowed" : "result-blocked"}`;
  badge.className = `decision-badge ${entry.allowed ? "badge-allowed" : "badge-blocked"}`;
  badge.textContent = entry.allowed ? "ALLOWED 200" : "BLOCKED 429";
  title.textContent = `${entry.playerId} → ${entry.apiName} (${(ALGO_META[entry.algorithm] || {}).label || entry.algorithm})`;
  reason.textContent = formatQuotaText(entry.decision);

  $("hdr-limit").textContent = entry.headers.limit;
  $("hdr-remaining").textContent = entry.headers.remaining;
  $("hdr-reset").textContent = entry.headers.reset;
  $("hdr-retry").textContent = entry.headers.retryAfter === "—" ? "—" : `${entry.headers.retryAfter}s`;
  headersGrid.classList.remove("hidden");
}

function renderFeed() {
  const filtered = state.feed.filter((item) => {
    if (state.feedFilter === "manual") return !item.simulated;
    if (state.feedFilter === "simulated") return item.simulated;
    return true;
  });

  const total = filtered.length;
  const allowed = filtered.filter((r) => r.allowed).length;
  const blocked = total - allowed;
  const rate = total === 0 ? 0 : Math.round((blocked / total) * 100);

  $("stat-total").textContent = total;
  $("stat-allowed").textContent = allowed;
  $("stat-blocked").textContent = blocked;
  $("stat-rate").textContent = `${rate}%`;

  const tbody = $("feed-tbody");
  if (filtered.length === 0) {
    tbody.innerHTML = `<tr class="empty-row"><td colspan="7">Press <strong>Send Burst</strong> to watch the rate limiter kick in.</td></tr>`;
    return;
  }

  // Track window resets chronologically per player + API so a subtle "new window" tag appears.
  const lastWindowByKey = new Map();
  const annotated = filtered.map((r, idx) => {
    const key = `${r.apiId}:${r.playerId}`;
    const prevWin = lastWindowByKey.get(key);
    const isNewWindow =
      r.windowStartMs != null && prevWin != null && r.windowStartMs !== prevWin;
    if (r.windowStartMs != null) lastWindowByKey.set(key, r.windowStartMs);
    return { ...r, displayNum: idx + 1, isNewWindow };
  });

  // Show newest requests at the top.
  tbody.innerHTML = annotated
    .slice()
    .reverse()
    .slice(0, 60)
    .map((r) => {
      const meta = ALGO_META[r.algorithm] || ALGO_META["fixed-window"];
      const simTag = r.simulated ? ` <span class="sim-chip">SIM</span>` : "";
      const resetTag = r.isNewWindow ? ` <span class="win-tag">new window</span>` : "";
      const decisionBadge = r.allowed
        ? `<span class="badge-sm ok">ALLOWED 200</span>`
        : `<span class="badge-sm no">BLOCKED 429</span>`;
      return `
        <tr>
          <td>#${r.displayNum}</td>
          <td class="time-cell">${escapeHtml(formatTimeShort(r.timestampMs))}${resetTag}</td>
          <td>${escapeHtml(r.playerId)}${simTag}</td>
          <td>${escapeHtml(r.apiName)}</td>
          <td><span class="algo-pill ${meta.pillClass}">${escapeHtml(meta.label)}</span></td>
          <td>${decisionBadge}</td>
          <td>${escapeHtml(formatQuotaText(r.decision))}</td>
        </tr>
      `;
    })
    .join("");
}

async function handleSendOne() {
  const api = getActiveApi();
  if (!api || state.busy) return;
  const playerId = ($("player-id-input").value || "player-1").trim();

  state.busy = true;
  try {
    const entry = await sendOneToApi(api, playerId, false);
    renderLastResult(entry);
    renderFeed();
  } catch (err) {
    showToast(`Request failed: ${err.message}`);
  } finally {
    state.busy = false;
  }
}

async function handleSendBurst() {
  const api = getActiveApi();
  if (!api || state.busy) return;
  const playerId = ($("player-id-input").value || "player-1").trim();
  const count = Math.min(30, Math.max(1, parseInt($("burst-count-input").value, 10) || 10));
  $("burst-count-input").value = count;

  state.busy = true;
  setActionButtonsDisabled(true);
  try {
    // Send concurrently so burst requests hit the backend within the same second.
    const results = await Promise.all(
      Array.from({ length: count }, () => sendOneToApi(api, playerId, false))
    );
    const allowed = results.filter((r) => r.allowed).length;
    const blocked = results.length - allowed;
    const latest = results.reduce((a, b) => (b.timestampMs >= a.timestampMs ? b : a));
    renderLastResult(latest);
    renderFeed();
    showToast(`Burst done: ${allowed} allowed, ${blocked} blocked.`);
  } catch (err) {
    showToast(`Burst failed: ${err.message}`);
  } finally {
    state.busy = false;
    setActionButtonsDisabled(false);
  }
}

  // Per-player isolation test: 1 abusive bot vs 3 normal players through the real endpoints
async function handleRunRealBoundaryBurst() {
  const api = getActiveApi();
  if (!api || state.busy) return;
  const limit = api.config.limit;
  const windowMs = api.config.windowMs;
  if (limit > 20) {
    showToast("Set request limit to 20 or lower for the real-time boundary test.");
    return;
  }

  const playerId = ($("player-id-input").value || "player-1").trim();
  const statusEl = $("real-boundary-status");
  statusEl.classList.remove("hidden");

  const waitUntil = (targetMs, label) =>
    new Promise((resolve) => {
      const tick = () => {
        const leftMs = targetMs - Date.now();
        if (leftMs <= 0) {
          resolve();
          return;
        }
        statusEl.textContent = `${label} (${(leftMs / 1000).toFixed(1)}s)`;
        setTimeout(tick, Math.min(120, leftMs));
      };
      tick();
    });

  state.busy = true;
  setActionButtonsDisabled(true);
  try {
    // Align our countdown to the backend's clock so requests straddle the real window edge.
    const t0 = Date.now();
    const healthRes = await fetch(`${API_BASE}/health`);
    const health = await healthRes.json();
    const rtt = Date.now() - t0;
    const serverOffsetMs = health.timestampMs + rtt / 2 - Date.now();

    const serverNow = Date.now() + serverOffsetMs;
    let boundaryMs = Math.ceil(serverNow / windowMs) * windowMs;
    // Leave at least 3.8s before the reset so Burst 1 completes inside Window 1 even over remote RTT.
    if (boundaryMs - serverNow < 3800) {
      boundaryMs += windowMs;
    }

    const burst1Local = boundaryMs - 3200 - serverOffsetMs;
    const burst2Local = boundaryMs + 500 - serverOffsetMs;

    // Reset only this player on the active API so prior clicks don't affect the test.
    await fetch(`${API_BASE}/reset`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ scope: "player", apiId: api.preset.id, playerId, clearTelemetry: false }),
    });

    await waitUntil(burst1Local, "Waiting for window edge");
    statusEl.textContent = `Sending burst 1 (${limit} req) just before reset…`;
    const burst1 = await Promise.all(
      Array.from({ length: limit }, () => sendOneToApi(api, playerId, false))
    );
    renderFeed();

    await waitUntil(burst2Local, "Waiting to cross reset boundary");
    statusEl.textContent = `Sending burst 2 (${limit} req) right after reset…`;
    const burst2 = await Promise.all(
      Array.from({ length: limit }, () => sendOneToApi(api, playerId, false))
    );

    const all = [...burst1, ...burst2];
    const allowed = all.filter((r) => r.allowed).length;
    const blocked = all.length - allowed;
    const spanSec = (
      (Math.max(...all.map((r) => r.timestampMs)) - Math.min(...all.map((r) => r.timestampMs))) /
      1000
    ).toFixed(1);

    const latest = all.reduce((a, b) => (b.timestampMs >= a.timestampMs ? b : a));
    renderLastResult(latest);
    renderFeed();

    const msg = `Done: ${allowed} allowed, ${blocked} blocked in ${spanSec}s (limit ${limit} / ${windowMs / 1000}s).`;
    statusEl.textContent = msg;
    showToast(msg);
  } catch (err) {
    statusEl.textContent = `Error: ${err.message}`;
    showToast(`Boundary burst failed: ${err.message}`);
  } finally {
    state.busy = false;
    setActionButtonsDisabled(false);
  }
}

async function handleRunIsolation() {
  const api = getActiveApi();
  if (!api || state.busy) return;

  state.busy = true;
  setActionButtonsDisabled(true);
  try {
    // Reset only these test players on the active API so every click starts cleanly.
    const plan = [
      { playerId: "bot-x99", role: "bot", count: 12 },
      { playerId: "kael", role: "normal", count: 4 },
      { playerId: "mira", role: "normal", count: 4 },
      { playerId: "nova", role: "normal", count: 4 },
    ];

    await Promise.all(
      plan.map((p) =>
        fetch(`${API_BASE}/reset`, {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ scope: "player", apiId: api.preset.id, playerId: p.playerId, clearTelemetry: false }),
        })
      )
    );

    const perPlayer = {};
    let lastEntry = null;

    await Promise.all(
      plan.map(async (p) => {
        const resList = await Promise.all(
          Array.from({ length: p.count }, () => sendOneToApi(api, p.playerId, true))
        );
        perPlayer[p.playerId] = { role: p.role, results: resList };
        lastEntry = resList[resList.length - 1];
      })
    );

    renderLastResult(lastEntry);
    renderFeed();
    renderIsolationResults(plan, perPlayer);
    showToast("Isolation test complete.");
  } catch (err) {
    showToast(`Isolation test failed: ${err.message}`);
  } finally {
    state.busy = false;
    setActionButtonsDisabled(false);
  }
}

function renderIsolationResults(plan, perPlayer) {
  const card = $("isolation-results-card");
  const grid = $("isolation-grid");
  const summary = $("isolation-summary");

  const bot = perPlayer["bot-x99"];
  const botBlocked = bot.results.filter((r) => !r.allowed).length;
  const normalsBlocked = ["kael", "mira", "nova"].reduce(
    (sum, id) => sum + perPlayer[id].results.filter((r) => !r.allowed).length,
    0
  );

  summary.textContent =
    normalsBlocked === 0
      ? `bot-x99 was blocked ${botBlocked} times, while all 3 normal players had 0 blocks — state is strictly isolated per player.`
      : `bot-x99 was blocked ${botBlocked} times; normal players saw ${normalsBlocked} block(s) because this API's limit is lower than 4 requests.`;

  grid.innerHTML = plan
    .map((p) => {
      const list = perPlayer[p.playerId].results;
      const ok = list.filter((r) => r.allowed).length;
      const no = list.length - ok;
      const dots = list
        .map((r) => `<span class="mini-dot ${r.allowed ? "ok" : "no"}" title="${r.allowed ? "Allowed" : "Blocked"}"></span>`)
        .join("");
      return `
        <div class="player-card ${p.role === "bot" ? "is-bot" : ""}">
          <div class="player-card-head">
            <span>${escapeHtml(p.playerId)}</span>
            <span class="role-tag ${p.role === "bot" ? "bot" : ""}">${p.role === "bot" ? "BOT" : "PLAYER"}</span>
          </div>
          <div class="small">
            <span class="text-green">${ok} allowed</span> ·
            <span class="text-red">${no} blocked</span>
          </div>
          <div class="mini-dots">${dots}</div>
        </div>
      `;
    })
    .join("");

  card.classList.remove("hidden");
}

/* =====================================================================
   5. Boundary Burst Demo (Zoomed 7.5s–10.5s Timeline + Replay)
   ===================================================================== */
async function runBoundaryDemo(autoReplay = true) {
  stopReplay();
  const takeaway = $("boundary-takeaway");
  takeaway.textContent = "Running the 10 timestamps through all 3 backend algorithms…";

  try {
    const res = await fetch(`${API_BASE}/simulate`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ mode: "boundary-burst" }),
    });
    if (!res.ok) throw new Error("Boundary simulation failed");
    const data = await res.json();
    state.boundaryData = data;
    renderBoundaryChips(data.results);

    const fixed = data.results.find((r) => r.algorithm === "fixed-window");
    const maxIn = fixed ? fixed.rollingWindow.maxInWindow : 10;
    takeaway.textContent = `Fixed Window let ${maxIn} requests through in 2.4 seconds — the limit was ${data.scenario.limit}.`;

    if (autoReplay) {
      startReplay();
    } else {
      state.replayIndex = data.scenario.timestampsMs.length;
      renderBoundaryTimeline(state.replayIndex);
    }
  } catch (err) {
    takeaway.textContent = `Error: ${err.message}`;
  }
}

function renderBoundaryChips(results) {
  $("boundary-chips").innerHTML = results
    .map((r) => {
      const key =
        r.algorithm === "fixed-window"
          ? "fixed"
          : r.algorithm === "sliding-window-counter"
          ? "sliding"
          : "bucket";
      const excess = r.rollingWindow.excess;
      const note =
        r.algorithm === "token-bucket" && excess > 0
          ? `+${excess} over (refill over 2s, by design)`
          : excess > 0
          ? `+${excess} over the limit of ${r.configuredLimit}`
          : `0 over — stayed within ${r.configuredLimit}`;
      return `
        <div class="result-chip ${key}">
          <div class="result-chip-title">${escapeHtml(r.name)}</div>
          <div class="result-chip-value">${r.allowed} allowed · ${r.blocked} blocked</div>
          <div class="result-chip-note">${escapeHtml(note)}</div>
        </div>
      `;
    })
    .join("");
}

function stopReplay() {
  if (state.replayTimer) {
    clearInterval(state.replayTimer);
    state.replayTimer = null;
  }
}

function startReplay() {
  if (!state.boundaryData) {
    runBoundaryDemo(true);
    return;
  }
  stopReplay();
  state.replayIndex = 0;
  renderBoundaryTimeline(0);

  const total = state.boundaryData.scenario.timestampsMs.length;
  state.replayTimer = setInterval(() => {
    state.replayIndex++;
    renderBoundaryTimeline(state.replayIndex);
    if (state.replayIndex >= total) {
      stopReplay();
    }
  }, 320);
}

// Zoom the horizontal axis to 7500ms..10600ms so there is no empty 0s..8s gap.
function renderBoundaryTimeline(visibleCount) {
  const data = state.boundaryData;
  if (!data) return;

  const minMs = 7600;
  const maxMs = 10700;
  const toPct = (ms) => ((ms - minMs) / (maxMs - minMs)) * 100;
  const resetPct = toPct(10000);

  const rowsHtml = data.results
    .map((algo, rowIdx) => {
      const nodes = algo.decisions
        .map((dec, i) => {
          const left = toPct(dec.timestampMs);
          // Slight alternating vertical offset so tightly spaced dots (#1-#5 and #6-#10) never overlap.
          const top = i % 2 === 0 ? 18 : 36;
          const cls = i < visibleCount ? (dec.allowed ? "allowed" : "blocked") : "pending";
          const tip = `#${i + 1} at ${(dec.timestampMs / 1000).toFixed(1)}s — ${
            dec.allowed ? "Allowed" : "Blocked"
          }`;
          return `<span class="req-node ${cls}" style="left:${left.toFixed(2)}%; top:${top}px" title="${tip}">${
            i + 1
          }</span>`;
        })
        .join("");

      const resetTag =
        rowIdx === 0 ? `<span class="reset-line-tag">RESET 10.0s</span>` : "";

      return `
        <div class="timeline-row">
          <div class="timeline-label">
            ${escapeHtml(algo.shortName)}
            <span class="timeline-sub">Peak in 10s: ${algo.rollingWindow.maxInWindow}</span>
          </div>
          <div class="timeline-track">
            <div class="reset-line" style="left:${resetPct.toFixed(2)}%">${resetTag}</div>
            ${nodes}
          </div>
        </div>
      `;
    })
    .join("");

  const axisTicks = [8000, 8400, 9000, 9500, 10000, 10400]
    .map((ms) => `<span style="left:${toPct(ms).toFixed(2)}%">${(ms / 1000).toFixed(1)}s</span>`)
    .join("");

  $("boundary-timeline").innerHTML = `
    ${rowsHtml}
    <div class="timeline-axis">
      <div></div>
      <div class="axis-ticks">${axisTicks}</div>
    </div>
  `;
}

/* =====================================================================
   6. Benchmark Lab (vs O(n) Naive Log + Pure CSS Bar Charts)
   ===================================================================== */
async function runBenchmark() {
  const preset = BENCHMARK_PRESETS[state.selectedPreset];
  const btn = $("bench-run-btn");
  const status = $("bench-status");

  btn.disabled = true;
  status.textContent = `Running ${preset.label}…`;

  try {
    const res = await fetch(`${API_BASE}/benchmark/run`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        requestCount: preset.requestCount,
        clientCount: preset.clientCount,
        pattern: preset.pattern,
        limit: preset.limit,
        windowMs: preset.windowMs,
        seed: preset.seed,
        tokenBucketCapacity: preset.tokenBucketCapacity,
        tokenBucketRefillRatePerSecond: preset.tokenBucketRefillRatePerSecond,
        includeNaiveBaseline: true,
      }),
    });
    if (!res.ok) throw new Error("Benchmark run failed");
    const data = await res.json();
    renderBenchmarkResults(data);
    status.textContent = `Finished (${preset.requestCount.toLocaleString()} req, ${preset.clientCount} player${preset.clientCount > 1 ? "s" : ""}).`;
  } catch (err) {
    status.textContent = `Error: ${err.message}`;
    showToast(`Benchmark failed: ${err.message}`);
  } finally {
    btn.disabled = false;
  }
}

function renderBenchmarkResults(data) {
  const results = data.results || [];
  const limit = data.config.limit;
  $("bench-timing-label").textContent = "1 warm-up + median of 5 runs (System.nanoTime)";

  const naive = results.find((r) => r.isBaseline);
  const fixed = results.find((r) => r.algorithm === "fixed-window");
  const takeaway = $("bench-takeaway");
  if (naive && fixed) {
    takeaway.textContent = `Naive Log stores ${naive.memory.avgEntriesPerClient.toFixed(1)} timestamps per player while Fixed Window stores ${fixed.memory.avgEntriesPerClient.toFixed(1)}.`;
    takeaway.classList.remove("hidden");
  }

  $("bench-tbody").innerHTML = results
    .map((r) => {
      const meta = ALGO_META[r.algorithm] || ALGO_META["fixed-window"];
      const acc = r.accuracyVsNaive == null ? "100% (ref)" : `${r.accuracyVsNaive.toFixed(1)}%`;
      const speed = r.speedupVsNaive == null ? "1.0× (ref)" : `${r.speedupVsNaive.toFixed(2)}×`;
      return `
        <tr>
          <td><span class="algo-pill ${meta.pillClass}">${escapeHtml(meta.label)}</span></td>
          <td class="text-green"><strong>${r.allowed.toLocaleString()}</strong></td>
          <td class="text-red">${r.blocked.toLocaleString()}</td>
          <td>${r.rollingWindow.maxInWindow.toLocaleString()}</td>
          <td>${r.rollingWindow.excess > 0 ? `+${r.rollingWindow.excess}` : "0"}</td>
          <td><strong>${r.memory.avgEntriesPerClient.toFixed(1)}</strong></td>
          <td>${acc}</td>
          <td>${r.execTimeMedianMs.toFixed(3)}</td>
          <td>${speed}</td>
        </tr>
      `;
    })
    .join("");

  // Pure CSS horizontal bar charts
  renderBarChart(
    "chart-allowed",
    results.map((r) => ({
      name: (ALGO_META[r.algorithm] || {}).label || r.shortName,
      value: r.allowed,
      display: r.allowed.toLocaleString(),
      color: (ALGO_META[r.algorithm] || {}).color || "#64748b",
    })),
    null
  );

  renderBarChart(
    "chart-peak",
    results.map((r) => ({
      name: (ALGO_META[r.algorithm] || {}).label || r.shortName,
      value: r.rollingWindow.maxInWindow,
      display: `${r.rollingWindow.maxInWindow} / ${limit}`,
      color: (ALGO_META[r.algorithm] || {}).color || "#64748b",
    })),
    limit
  );

  renderBarChart(
    "chart-memory",
    results.map((r) => ({
      name: (ALGO_META[r.algorithm] || {}).label || r.shortName,
      value: r.memory.avgEntriesPerClient,
      display: `${r.memory.avgEntriesPerClient.toFixed(1)} entries`,
      color: (ALGO_META[r.algorithm] || {}).color || "#64748b",
    })),
    null
  );

  $("bench-charts").classList.remove("hidden");
}

function renderBarChart(containerId, items, limitMarker) {
  const maxVal = Math.max(
    1,
    limitMarker || 0,
    ...items.map((item) => item.value)
  );

  $(containerId).innerHTML = items
    .map((item) => {
      const pct = Math.min(100, (item.value / maxVal) * 100);
      const markerHtml =
        limitMarker != null
          ? `<div class="bar-limit-line" style="left:${Math.min(100, (limitMarker / maxVal) * 100).toFixed(1)}%" title="Limit: ${limitMarker}"></div>`
          : "";
      return `
        <div class="bar-row">
          <div class="bar-row-head">
            <span class="bar-row-name">${escapeHtml(item.name)}</span>
            <span class="muted">${escapeHtml(item.display)}</span>
          </div>
          <div class="bar-track">
            <div class="bar-fill" style="width:${pct.toFixed(1)}%; background:${item.color}"></div>
            ${markerHtml}
          </div>
        </div>
      `;
    })
    .join("");
}

/* =====================================================================
   7. Global Reset (inline confirm, no browser popup)
   ===================================================================== */
async function handleConfirmResetAll() {
  $("reset-confirm-bar").classList.add("hidden");
  try {
    const res = await fetch(`${API_BASE}/admin/reset`, { method: "POST" });
    if (!res.ok) throw new Error("Reset failed");
    state.feed = [];
    state.feedSeq = 0;
    state.boundaryData = null;
    stopReplay();
    renderLastResult(null);
    renderFeed();
    $("isolation-results-card").classList.add("hidden");
    $("real-boundary-status").classList.add("hidden");
    $("real-boundary-status").textContent = "";
    $("boundary-chips").innerHTML = "";
    $("boundary-timeline").innerHTML = `<p class="muted empty-pad">Results will appear here after running the demo.</p>`;
    $("boundary-takeaway").textContent = "Click Run Demo to test 10 requests clustered around the 10.0s window reset.";
    $("bench-takeaway").classList.add("hidden");
    $("bench-charts").classList.add("hidden");
    $("bench-tbody").innerHTML = `<tr class="empty-row"><td colspan="9">Pick a preset and click <strong>Run Benchmark</strong> to measure real Java backend runs.</td></tr>`;
    await loadApis();
    showToast("All backend state and history cleared.");
  } catch (err) {
    showToast(`Reset error: ${err.message}`);
  }
}

/* =====================================================================
   8. Wire Up Events & Start
   ===================================================================== */
function init() {
  initTabs();

  // Playground events
  $("send-one-btn").addEventListener("click", handleSendOne);
  $("send-burst-btn").addEventListener("click", handleSendBurst);
  $("run-isolation-btn").addEventListener("click", handleRunIsolation);
  $("run-real-boundary-btn").addEventListener("click", handleRunRealBoundaryBurst);
  $("player-id-input").addEventListener("keydown", (e) => {
    if (e.key === "Enter") {
      e.preventDefault();
      handleSendOne();
    }
  });
  $("burst-count-input").addEventListener("input", () => {
    const n = Math.min(30, Math.max(1, parseInt($("burst-count-input").value, 10) || 10));
    $("send-burst-btn").textContent = `Send Burst (${n})`;
  });

  // Policy form
  $("policy-algo").addEventListener("change", syncPolicyFieldVisibility);
  $("policy-form").addEventListener("submit", handleSavePolicy);

  // Feed filters
  document.querySelectorAll(".filter-btn").forEach((btn) => {
    btn.addEventListener("click", () => {
      state.feedFilter = btn.dataset.filter;
      document.querySelectorAll(".filter-btn").forEach((b) => {
        b.classList.toggle("active", b.dataset.filter === state.feedFilter);
      });
      renderFeed();
    });
  });

  // Boundary Burst events
  $("boundary-run-btn").addEventListener("click", () => runBoundaryDemo(true));
  $("boundary-replay-btn").addEventListener("click", startReplay);
  $("boundary-skip-btn").addEventListener("click", () => {
    if (!state.boundaryData) {
      runBoundaryDemo(false);
      return;
    }
    stopReplay();
    state.replayIndex = state.boundaryData.scenario.timestampsMs.length;
    renderBoundaryTimeline(state.replayIndex);
  });

  // Benchmark events
  document.querySelectorAll(".preset-btn").forEach((btn) => {
    btn.addEventListener("click", () => {
      state.selectedPreset = btn.dataset.preset;
      document.querySelectorAll(".preset-btn").forEach((b) => {
        b.classList.toggle("active", b.dataset.preset === state.selectedPreset);
      });
    });
  });
  $("bench-run-btn").addEventListener("click", runBenchmark);

  // Reset & retry events
  $("reset-all-btn").addEventListener("click", () => {
    $("reset-confirm-bar").classList.toggle("hidden");
  });
  $("reset-confirm-no").addEventListener("click", () => {
    $("reset-confirm-bar").classList.add("hidden");
  });
  $("reset-confirm-yes").addEventListener("click", handleConfirmResetAll);
  $("wakeup-retry-btn").addEventListener("click", () => checkBackendHealth(90000));

  // Initial server health check
  checkBackendHealth(90000);
}

init();
