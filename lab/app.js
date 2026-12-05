"use strict";

const byId = (id) => document.getElementById(id);
const content = byId("content");
let view = "replay";
let playback;
let request;
let liveRefresh;
const names = {
  health_heuristic: "Health heuristic",
  logistic: "Logistic regression",
  calibrated_logistic: "Calibrated logistic regression",
};
const percent = (value) => `${(value * 100).toFixed(1)}%`;

function element(tag, value, className) {
  const node = document.createElement(tag);
  if (value !== undefined) node.textContent = value;
  if (className) node.className = className;
  return node;
}

function sparkline(values) {
  const canvas = element("canvas");
  canvas.width = 420;
  canvas.height = 90;
  const observed = values.filter((value) => value !== null);
  canvas.setAttribute("role", "img");
  canvas.setAttribute("aria-label", observed.length
    ? `Latency ranged from ${Math.min(...observed).toFixed(1)} to ${Math.max(...observed).toFixed(1)} milliseconds`
    : "No successful probe latency in this window");
  const ctx = canvas.getContext("2d");
  ctx.strokeStyle = "#75ebc5";
  ctx.fillStyle = "#ffbe80";
  ctx.lineWidth = 2;
  const max = Math.max(1, ...observed);
  let connected = false;
  for (const [index, value] of values.entries()) {
    const x = 4 + 412 * index / Math.max(1, values.length - 1);
    if (value === null) {
      ctx.fillRect(x, 80, 3, 6);
      connected = false;
      continue;
    }
    const y = 80 - 74 * value / max;
    if (!connected) {
      ctx.beginPath();
      ctx.moveTo(x, y);
      ctx.fillStyle = "#75ebc5";
      ctx.fillRect(x, y, 2, 2);
      ctx.fillStyle = "#ffbe80";
    } else {
      ctx.lineTo(x, y);
      ctx.stroke();
    }
    connected = true;
  }
  return canvas;
}

function serviceCards(services, model, horizon) {
  const grid = element("div", undefined, "grid");
  for (const service of services) {
    const card = element("article", undefined, "card");
    const heading = element("div", undefined, "summary");
    heading.append(element("h3", service.name),
      element("span", service.status, service.status === "DOWN" ? "status down" : "status"));
    card.append(heading);
    if (service.risk !== null) {
      const label = model === "health_heuristic" ? "Heuristic risk" : `Failure risk / ${horizon} ticks`;
      card.append(element("p", `${label} · ${percent(service.risk)}`, "value"));
    }
    const latest = service.series.at(-1);
    card.append(element("p", `${latest === null ? "Unreachable" : `${latest.toFixed(1)} ms`} · Anomaly ${service.anomaly.toFixed(2)}`),
      sparkline(service.series));
    if (service.observed_at) card.append(element("p", `Observed ${service.observed_at}`));
    const terms = Object.entries(service.contributions || {}).sort((a, b) => Math.abs(b[1]) - Math.abs(a[1]));
    if (terms.length) {
      const [feature, contribution] = terms[0];
      card.append(element("p", `Largest logit term · ${feature.replaceAll("_", " ")} ${contribution.toFixed(2)}`));
    }
    grid.append(card);
  }
  return grid;
}

function renderReplay(data) {
  const services = [...data.services].sort((a, b) => (b.risk ?? -1) - (a.risk ?? -1));
  const panel = element("section", undefined, "panel");
  panel.append(element("h2", "Incident evidence"));
  const strongest = [...data.services].sort((a, b) => b.anomaly - a.anomaly || a.name.localeCompare(b.name))[0];
  panel.append(element("p", strongest.anomaly > 0
    ? `Highest anomaly score · ${strongest.name} (${strongest.anomaly.toFixed(2)})`
    : "Waiting for enough probe history to rank evidence."));
  if (data.ranking.length) panel.append(element("p", `Dependency walk · ${data.ranking.slice(0, 3).join(" → ")}`));
  for (const [caller, dependencies] of Object.entries(data.dependencies)) {
    if (dependencies.length) panel.append(element("p", `${caller} calls ${dependencies.join(", ")}`));
  }
  if (data.truth) panel.append(element("p",
    `Recorded cause · ${data.truth.root} · Degradation began at tick ${data.truth.onset} · Failed at tick ${data.truth.failure}`));
  content.replaceChildren(serviceCards(services, data.model, data.horizon), panel);
}

function renderReport(report) {
  const performance = element("section", undefined, "panel overflow");
  const table = element("table");
  const head = table.createTHead().insertRow();
  for (const title of ["Model", "Precision", "Recall", "False alerts / scenario", "Lead time", "Brier", "ECE"]) {
    const th = element("th", title);
    th.scope = "col";
    head.append(th);
  }
  const body = table.createTBody();
  for (const [name, metrics] of Object.entries(report.forecast)) {
    const test = metrics.test;
    const row = body.insertRow();
    for (const value of [names[name], test.alerts ? percent(test.precision) : "No alerts", percent(test.recall),
      test.false_alerts_per_scenario.toFixed(2), test.median_lead_ticks === null ? "—" : `${test.median_lead_ticks} ticks`,
      metrics.calibration.brier.toFixed(3), metrics.calibration.ece.toFixed(3)]) {
      row.append(element("td", value));
    }
  }
  performance.append(element("h2", "Held-out forecast results"),
    element("p", `Forecast horizon: ${report.horizon_ticks} ticks. False alert budget: ${report.false_alert_budget} per scenario.`),
    table,
    element("p", `Replay model · ${names[report.active_model]} · ${report.promotion_gate_passed ? "Passed the simulation gate" : "Baseline retained"}`));
  const diagnosis = element("section", undefined, "panel");
  diagnosis.append(element("h2", "Anomaly detection and localization"),
    element("p", `Event F1 ${report.anomaly.event_f1.toFixed(3)} · Median detection delay ${report.anomaly.median_delay_ticks ?? "—"} ticks`),
    element("p", `Root cause top-1 · Anomaly ranking ${percent(report.rca.raw_top1)} · Dependency walk ${percent(report.rca.walk_top1)}`),
    element("p", `Dependency walk top-3 · ${percent(report.rca.walk_top3)} across ${report.rca.incidents} incidents`));
  content.replaceChildren(performance, diagnosis);
}

async function load() {
  request?.abort();
  const controller = new AbortController();
  request = controller;
  const current = view;
  const tick = Number(byId("tick").value);
  const endpoint = {replay: `replay?seed=${encodeURIComponent(byId("seed").value)}&tick=${tick}`,
    models: "report", live: "live"}[current];
  try {
    const response = await fetch(`/api/${endpoint}`, {signal: controller.signal});
    const data = await response.json();
    if (controller.signal.aborted) return;
    if (!response.ok) throw new Error(data.error);
    byId("error").hidden = true;
    if (current === "replay") renderReplay(data);
    if (current === "models") renderReport(data);
    if (current === "live") content.replaceChildren(data.services.length
      ? serviceCards(data.services) : element("p", "Waiting for persisted probes."));
  } catch (error) {
    if (controller.signal.aborted) return;
    byId("error").textContent = error.message;
    byId("error").hidden = false;
    content.replaceChildren();
  }
}

function stop() {
  clearInterval(playback);
  playback = undefined;
  byId("play").textContent = "Play";
}

function updateTick() {
  byId("clock").textContent = `Tick ${byId("tick").value}`;
  load();
}

const views = {
  replay: ["PULSEBENCH / SIMULATION", "Incident replay", "Replay a held-out service failure and inspect the evidence available at each tick."],
  models: ["PULSEBENCH / MODEL EVALUATION", "Model Lab", "Compare forecast policies, calibration, anomaly detection and root-cause rankings."],
  live: ["SQLITE / LIVE TELEMETRY", "Live telemetry", "Inspect recent TCP probes and rolling anomaly scores from your Pulse monitor."],
};
for (const [id, labels] of Object.entries(views)) {
  byId(id).addEventListener("click", () => {
    view = id;
    stop();
    clearInterval(liveRefresh);
    for (const item of Object.keys(views)) byId(item).setAttribute("aria-pressed", String(item === id));
    ["context", "title", "description"].forEach((key, index) => { byId(key).textContent = labels[index]; });
    byId("controls").hidden = id !== "replay";
    content.replaceChildren();
    load();
    if (id === "live") liveRefresh = setInterval(load, 5000);
  });
}

byId("play").addEventListener("click", () => {
  if (playback) return stop();
  if (byId("tick").value === "63") byId("tick").value = "0";
  if (!byId("seed").reportValidity()) return;
  updateTick();
  byId("play").textContent = "Pause";
  playback = setInterval(() => {
    byId("tick").stepUp();
    updateTick();
    if (byId("tick").value === "63") stop();
  }, 650);
});
byId("tick").addEventListener("input", updateTick);
byId("seed").addEventListener("change", () => {
  stop();
  if (byId("seed").reportValidity()) load();
});
load();
