"use strict";

const byId = (id) => document.getElementById(id);
const content = byId("content");
const tickInput = byId("tick");
const names = {
  health_heuristic: "Health heuristic",
  logistic: "Logistic regression",
  calibrated_logistic: "Calibrated logistic",
};
const views = {
  replay: ["Fault Lab", "Simulation", "Incident replay", "Follow a held-out incident and inspect the evidence as it arrives."],
  models: ["Model Lab", "Held-out evaluation", "Model performance", "Compare the alert policies and calibration used to choose the replay model."],
  live: ["Live telemetry", "SQLite telemetry", "Service health", "Inspect recent TCP probes and rolling anomaly scores from your Pulse monitor."],
};
const colors = {latency: "#69ead9", comparison: "#ad9aff", outage: "#ff909e", grid: "#303b50", text: "#aab7cd"};
let view = "replay";
let seed = byId("seed").value;
let selectedService;
let selectedModel;
let playback;
let liveRefresh;
let request;
let currentChart;
const percent = (value) => `${(value * 100).toFixed(1)}%`;

function element(tag, value, className) {
  const node = document.createElement(tag);
  if (value !== undefined) node.textContent = value;
  if (className) node.className = className;
  return node;
}

function heading(title, detail) {
  const head = element("div", undefined, "panel-head");
  const text = element("div");
  text.append(element("h2", title));
  if (detail) text.append(element("p", detail));
  head.append(text);
  return head;
}

function metrics(items) {
  const grid = element("div", undefined, "metrics");
  for (const [label, value, detail] of items) {
    const card = element("div", undefined, "panel metric");
    card.append(element("span", label), element("strong", value));
    if (detail) card.append(element("p", detail));
    grid.append(card);
  }
  return grid;
}

function table(headers, rows) {
  const container = element("div", undefined, "overflow");
  const result = element("table");
  const head = result.createTHead().insertRow();
  for (const title of headers) {
    const cell = element("th", title);
    cell.scope = "col";
    head.append(cell);
  }
  const body = result.createTBody();
  for (const values of rows) {
    const row = body.insertRow();
    for (const value of values) {
      const cell = row.insertCell();
      if (value instanceof Node) cell.append(value);
      else cell.textContent = value;
    }
  }
  container.append(result);
  return container;
}

function plot(canvas, spec) {
  if (!canvas.isConnected) return;
  const {width, height} = canvas.getBoundingClientRect();
  const ratio = window.devicePixelRatio || 1;
  canvas.width = Math.round(width * ratio);
  canvas.height = Math.round(height * ratio);
  const ctx = canvas.getContext("2d");
  ctx.scale(ratio, ratio);
  const left = 38;
  const bottom = height - 26;
  const right = width - 12;
  const top = 12;
  const x = (value) => left + value / spec.xMax * (right - left);
  const y = (value) => bottom - value / spec.yMax * (bottom - top);
  ctx.font = "10px monospace";
  for (let step = 0; step <= 4; step++) {
    const fraction = step / 4;
    const yy = y(fraction * spec.yMax);
    ctx.strokeStyle = colors.grid;
    ctx.beginPath();
    ctx.moveTo(left, yy);
    ctx.lineTo(right, yy);
    ctx.stroke();
    ctx.fillStyle = colors.text;
    ctx.textAlign = "right";
    ctx.fillText(spec.yLabel(fraction * spec.yMax), left - 6, yy + 3);
    ctx.textAlign = "center";
    ctx.fillText(spec.xLabel(fraction * spec.xMax), x(fraction * spec.xMax), bottom + 18);
  }
  for (const series of spec.series) {
    ctx.lineWidth = series.dashed ? 1 : 2;
    ctx.strokeStyle = series.color;
    ctx.fillStyle = series.color;
    ctx.setLineDash(series.dashed ? [4, 5] : []);
    ctx.beginPath();
    let connected = false;
    for (const [xx, yy] of series.points) {
      if (yy === null) {
        connected = false;
        continue;
      }
      if (connected) ctx.lineTo(x(xx), y(yy));
      else ctx.moveTo(x(xx), y(yy));
      connected = true;
    }
    ctx.stroke();
    if (series.markers) {
      for (const [xx, yy] of series.points) {
        if (yy === null) continue;
        ctx.beginPath();
        ctx.arc(x(xx), y(yy), 3.5, 0, 2 * Math.PI);
        ctx.fill();
      }
    }
  }
  for (const tick of spec.outages || []) {
    ctx.fillStyle = colors.outage;
    ctx.fillRect(x(tick) - 1, bottom - 5, 3, 5);
  }
  ctx.setLineDash([]);
}

function chart(spec, description) {
  const canvas = element("canvas", undefined, "chart");
  canvas.setAttribute("role", "img");
  canvas.setAttribute("aria-label", description);
  const draw = () => plot(canvas, spec);
  currentChart = draw;
  requestAnimationFrame(draw);
  return canvas;
}

function legend(entries) {
  const labels = element("div", undefined, "legend");
  for (const [label, color] of entries) {
    const item = element("span");
    const dot = element("i");
    dot.style.setProperty("--tone", color);
    item.append(dot, document.createTextNode(label));
    labels.append(item);
  }
  return labels;
}

window.addEventListener("resize", () => currentChart?.());

function serviceView(service, isReplay) {
  const panel = element("section", undefined, "panel padded");
  const latest = service.series.at(-1);
  const head = heading(`${service.name} latency`, isReplay ? "Observed TCP latency by replay tick" : "Latest persisted probe sequence");
  head.append(element("span", service.status, `badge ${service.status === "DOWN" ? "down" : ""}`));
  const observed = service.series.filter((value) => value !== null);
  const peak = Math.max(1, ...observed);
  const scale = peak > 100 ? 50 : peak > 20 ? 10 : 5;
  panel.append(head, chart({
    xMax: isReplay ? Number(tickInput.max) : Math.max(1, service.series.length - 1),
    yMax: Math.ceil(peak / scale) * scale,
    xLabel: (x) => Math.round(x),
    yLabel: (y) => Math.round(y),
    series: [{color: colors.latency, points: service.series.map((value, index) => [index, value]),
      markers: observed.length < 3}],
    outages: service.series.flatMap((value, index) => value === null ? [index] : []),
  }, `${service.name} latency. ${latest === null ? "Latest probe unreachable." : `Latest probe ${latest.toFixed(1)} milliseconds.`}`),
  legend([["Latency (ms)", colors.latency], ["Unreachable probe", colors.outage]]));
  if (service.observed_at) panel.append(element("p", `Last observed ${service.observed_at}`));
  const terms = Object.entries(service.contributions || {}).sort((a, b) => Math.abs(b[1]) - Math.abs(a[1]));
  if (terms.length) {
    const [feature, contribution] = terms[0];
    panel.append(element("p", `Largest model contribution · ${feature.replaceAll("_", " ")} (${contribution.toFixed(2)} log-odds)`));
  }
  return panel;
}

function serviceTable(services, selected, riskLabel, choose) {
  const section = element("section", undefined, "panel padded");
  section.append(heading("Service inventory", "Select a service to inspect its probe history."));
  const rows = services.map((service) => {
    const link = element("button", service.name, "service-link");
    link.type = "button";
    link.setAttribute("aria-pressed", String(service === selected));
    link.addEventListener("click", () => {
      choose(service.name);
      content.querySelector('.service-link[aria-pressed="true"]')?.focus({preventScroll: true});
    });
    const latest = service.series.at(-1);
    const row = [link, element("span", service.status, `badge ${service.status === "DOWN" ? "down" : ""}`),
      latest === null ? "—" : `${latest.toFixed(1)} ms`, service.anomaly.toFixed(2)];
    if (riskLabel) row.push(service.risk === null ? "—" : percent(service.risk));
    return row;
  });
  const labels = ["Service", "Probe status", "Latency", "Anomaly score"];
  if (riskLabel) labels.push(riskLabel);
  const inventory = table(labels, rows);
  inventory.querySelectorAll("tbody tr")[services.indexOf(selected)]?.classList.add("selected");
  section.append(inventory);
  return section;
}

function replayEvidence(data) {
  const panel = element("section", undefined, "panel padded");
  panel.append(heading("Incident evidence", "Ranked by peak anomaly over the last four ticks."));
  const highest = [...data.services].filter((service) => service.anomaly > 0)
    .sort((a, b) => b.anomaly - a.anomaly || a.name.localeCompare(b.name));
  if (highest.length) {
    const list = element("ol", undefined, "rank");
    for (const service of highest.slice(0, 3)) {
      const row = element("li");
      row.append(element("strong", service.name), element("span", service.anomaly.toFixed(2)));
      list.append(row);
    }
    panel.append(list);
  } else panel.append(element("p", "No anomaly evidence at this tick."));
  if (data.truth) panel.append(element("div", `Recorded cause: ${data.truth.root} · onset ${data.truth.onset} · failure ${data.truth.failure}`, "truth"));
  panel.append(element("h3", "Service dependencies", "mini-heading"));
  for (const [caller, dependencies] of Object.entries(data.dependencies)) {
    if (dependencies.length) panel.append(element("div", `${caller} → ${dependencies.join(", ")}`, "dependencies"));
  }
  if (data.ranking.length) panel.append(element("p", `Dependency walk · ${data.ranking.slice(0, 3).join(" → ")}`));
  return panel;
}

function renderServices(data, isReplay) {
  if (!data.services.length) {
    content.replaceChildren(element("p", "Waiting for persisted probes.", "notice"));
    return;
  }
  const services = [...data.services].sort((a, b) => isReplay
    ? (b.risk ?? -1) - (a.risk ?? -1) || a.name.localeCompare(b.name)
    : b.anomaly - a.anomaly || a.name.localeCompare(b.name));
  const selected = services.find((service) => service.name === selectedService) || services[0];
  selectedService = selected.name;
  const unavailable = services.filter((service) => service.status === "DOWN").length;
  const topRisk = services[0].risk;
  const peak = Math.max(...services.map((service) => service.anomaly));
  const summary = metrics([
    ["Services", services.length],
    ["Unreachable", unavailable, unavailable ? "Latest probes failed" : "All latest probes succeeded"],
    ["Peak anomaly", peak.toFixed(2)],
    isReplay ? [data.model === "health_heuristic" ? "Highest heuristic risk" : "Highest forecast risk",
      topRisk === null ? "—" : percent(topRisk), `${names[data.model]} · ${data.horizon} ticks`]
      : ["Refresh interval", "5 s", "Read-only probe history"],
  ]);
  const primary = serviceView(selected, isReplay);
  const riskLabel = isReplay
    ? (data.model === "health_heuristic" ? "Heuristic risk" : "Predicted risk")
    : null;
  const inventory = serviceTable(services, selected, riskLabel, (name) => {
    selectedService = name;
    renderServices(data, isReplay);
  });
  if (isReplay) {
    const split = element("div", undefined, "split");
    split.append(primary, replayEvidence(data));
    content.replaceChildren(summary, split, inventory);
  } else {
    const stack = element("div", undefined, "stack");
    stack.append(primary, inventory);
    content.replaceChildren(summary, stack);
  }
}

function renderReport(report) {
  const current = report.forecast[selectedModel] || report.forecast[report.active_model];
  const active = report.forecast[report.active_model];
  const summary = metrics([
    ["Replay model", names[report.active_model], report.promotion_gate_passed ? "Passed the simulation gate" : "Baseline retained"],
    ["Alert precision", active.test.alerts ? percent(active.test.precision) : "—"],
    ["Outage recall", percent(active.test.recall)],
    ["Median lead time", active.test.median_lead_ticks === null ? "—" : `${active.test.median_lead_ticks} ticks`],
  ]);
  const performance = element("section", undefined, "panel padded");
  const rows = Object.entries(report.forecast).map(([name, value]) => {
    const test = value.test;
    return [names[name], test.alerts ? percent(test.precision) : "No alerts", percent(test.recall),
      test.false_alerts_per_scenario.toFixed(2), test.median_lead_ticks ?? "—",
      value.calibration.brier.toFixed(4), value.calibration.ece.toFixed(4)];
  });
  performance.append(heading("Forecast comparison", `${report.horizon_ticks}-tick horizon · Budget of ${report.false_alert_budget} false alerts per scenario`),
    table(["Model", "Precision", "Recall", "False alerts / scenario", "Lead (ticks)", "Brier", "ECE"], rows));
  const calibration = element("section", undefined, "panel padded");
  const head = heading("Reliability diagram", "Observed failure frequency vs. predicted probability");
  const select = element("select");
  select.setAttribute("aria-label", "Model for reliability diagram");
  for (const [name, label] of Object.entries(names)) {
    const option = element("option", label);
    option.value = name;
    select.append(option);
  }
  select.value = selectedModel || report.active_model;
  select.addEventListener("change", () => {
    selectedModel = select.value;
    renderReport(report);
    content.querySelector("select").focus({preventScroll: true});
  });
  head.append(select);
  calibration.append(head, chart({
    xMax: 1, yMax: 1, xLabel: (x) => `${Math.round(x * 100)}%`, yLabel: (y) => `${Math.round(y * 100)}%`,
    series: [
      {color: colors.comparison, dashed: true, points: [[0, 0], [1, 1]]},
      {color: colors.latency, markers: true, points: current.calibration.reliability.map((bin) => [bin.confidence, bin.frequency])},
    ],
  }, `${names[select.value]} reliability diagram with ${current.calibration.reliability.length} populated bins`),
  legend([["Selected model", colors.latency], ["Perfect calibration", colors.comparison]]));
  const diagnostic = element("section", undefined, "panel padded");
  diagnostic.append(heading("Detection and localization", `${report.rca.incidents} labeled incidents`), table(["Metric", "Result"], [
    ["Anomaly event F1", report.anomaly.event_f1.toFixed(3)],
    ["Median detection delay", `${report.anomaly.median_delay_ticks ?? "—"} ticks`],
    ["Anomaly ranking top-1", percent(report.rca.raw_top1)],
    ["Dependency walk top-1", percent(report.rca.walk_top1)],
    ["Dependency walk top-3", percent(report.rca.walk_top3)],
  ]));
  const split = element("div", undefined, "split");
  split.append(calibration, diagnostic);
  content.replaceChildren(summary, split, performance);
}

async function load() {
  request?.abort();
  const controller = new AbortController();
  request = controller;
  const current = view;
  const endpoint = {replay: `replay?seed=${encodeURIComponent(seed)}&tick=${tickInput.value}`,
    models: "report", live: "live"}[current];
  try {
    const response = await fetch(`/api/${endpoint}`, {signal: controller.signal});
    const data = await response.json();
    if (controller.signal.aborted) return;
    if (!response.ok) {
      byId("error").textContent = data.error;
      byId("error").hidden = false;
      if (current === "live" && response.status === 503) {
        const help = element("div", undefined, "notice");
        help.append(element("h2", "Connect a Pulse database"),
          element("p", "Start the workbench with the SQLite path configured in your Java monitor."),
          element("pre", "python3 -m pulsebench.server --database pulse.db"));
        content.replaceChildren(help);
        return;
      }
      throw new Error(data.error);
    }
    byId("error").hidden = true;
    if (current === "models") renderReport(data);
    else renderServices(data, current === "replay");
  } catch (error) {
    if (controller.signal.aborted) return;
    byId("error").textContent = error.message;
    byId("error").hidden = false;
    content.replaceChildren();
  } finally {
    if (!controller.signal.aborted) content.setAttribute("aria-busy", "false");
  }
}

function stop() {
  clearInterval(playback);
  playback = undefined;
  byId("play").textContent = "▶ Play";
}

function updateTick() {
  byId("clock").textContent = `Tick ${tickInput.value} of ${tickInput.max}`;
  load();
}

for (const [id, labels] of Object.entries(views)) {
  byId(id).addEventListener("click", () => {
    if (id === view) return;
    view = id;
    selectedService = undefined;
    stop();
    clearInterval(liveRefresh);
    for (const key of Object.keys(views)) byId(key).removeAttribute("aria-current");
    byId(id).setAttribute("aria-current", "page");
    ["breadcrumb", "source-label", "title", "description"].forEach((key, index) => {
      byId(key).textContent = labels[index];
    });
    byId("controls").hidden = id !== "replay";
    byId("scenario").hidden = id !== "replay";
    byId("error").hidden = true;
    content.setAttribute("aria-busy", "true");
    content.replaceChildren(element("p", "Loading workspace…", "notice"));
    load();
    if (id === "live") {
      liveRefresh = setInterval(() => {
        if (!content.contains(document.activeElement)) load();
      }, 5000);
    }
  });
}

byId("play").addEventListener("click", () => {
  if (playback) return stop();
  if (tickInput.value === tickInput.max) {
    tickInput.value = tickInput.min;
    updateTick();
  }
  byId("play").textContent = "Ⅱ Pause";
  playback = setInterval(() => {
    tickInput.stepUp();
    updateTick();
    if (tickInput.value === tickInput.max) stop();
  }, 650);
});
byId("reset").addEventListener("click", () => {
  stop();
  tickInput.value = tickInput.min;
  updateTick();
});
tickInput.addEventListener("input", () => {
  stop();
  updateTick();
});
byId("scenario").addEventListener("submit", (event) => {
  event.preventDefault();
  stop();
  selectedService = undefined;
  seed = byId("seed").value;
  tickInput.value = tickInput.defaultValue;
  updateTick();
});
load();
