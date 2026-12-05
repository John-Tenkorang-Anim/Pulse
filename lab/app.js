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
  checks: ["Cloud workspace", "Service monitor", "Watch the availability of your public HTTPS services."],
  replay: ["Simulation", "Incident replay", "Inject a fault and follow the evidence as it reaches upstream services."],
  models: ["Synthetic benchmark", "Forecast evaluation", "Inspect how the forecasters performed on held-out simulation data."],
  live: ["Checking source", "Collectors", "Inspect TCP probes recorded by a Pulse agent."],
};
const colors = {latency: "#5943d7", comparison: "#8966ab", outage: "#bb3243",
  grid: "#e1e6ed", text: "#576679"};
const readFault = () => ({
  service: byId("fault-service").value,
  pattern: byId("fault-pattern").value,
  severity: byId("severity").value,
});
let view = "checks";
let viewerToken = "";
let liveData;
let waitingForDatabase = false;
let activeLiveService;
const liveStatus = (service) => service.stale ? "stale" : service.latency_spike ? "slow" : service.status.toLowerCase();
const localTime = (time, seconds = true) => new Date(time).toLocaleTimeString([], {
  hour: "numeric", minute: "2-digit", ...(seconds ? {second: "2-digit"} : {}),
});
const impactOrder = {down: 0, stale: 1, slow: 2, up: 3};
const statusNames = {down: "Unreachable", stale: "Stale", slow: "Latency spike", up: "Reachable"};
let seed = byId("seed").value;
let fault = readFault();
let signal = "latency";
let selectedService = fault.service || undefined;
let selectedModel;
let playback;
let playbackGeneration = 0;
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
  const right = width - 26;
  const top = 12;
  const x = (value) => left + value / spec.xMax * (right - left);
  const y = (value) => bottom - value / spec.yMax * (bottom - top);
  ctx.font = "11px system-ui, sans-serif";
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
  if (spec.cursor != null) {
    ctx.strokeStyle = colors.text;
    ctx.setLineDash([2, 4]);
    ctx.beginPath();
    ctx.moveTo(x(spec.cursor), top);
    ctx.lineTo(x(spec.cursor), bottom);
    ctx.stroke();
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

function serviceView(service, data, isReplay) {
  const panel = element("section", undefined, "panel padded signal");
  const latest = service.series.at(-1);
  const useRisk = isReplay && signal === "risk";
  const riskName = data.model === "health_heuristic" ? "Heuristic risk" : "Forecast risk";
  const metric = useRisk ? riskName.toLowerCase() : "latency";
  const head = heading(isReplay ? `${service.name} / ${metric}` : service.name, useRisk
    ? `${names[data.model]} · ${data.horizon}-tick horizon`
    : isReplay ? "Probe latency observed so far" : "TCP probe latency · newest observations on the right");
  const toolbar = element("div", undefined, "signal-tools");
  const status = liveStatus(service);
  toolbar.append(element("span", statusNames[status], `badge ${status}`));
  if (isReplay) {
    const selector = element("select");
    selector.setAttribute("aria-label", "Signal to chart");
    for (const [value, label] of [["latency", "Latency"], ["risk", riskName]]) {
      const option = element("option", label);
      option.value = value;
      selector.append(option);
    }
    selector.value = signal;
    selector.addEventListener("change", () => {
      signal = selector.value;
      renderReplay(data);
      content.querySelector(".signal select").focus({preventScroll: true});
    });
    toolbar.append(selector);
  }
  head.append(toolbar);
  const values = useRisk ? service.risk_history : service.series;
  const observed = values.filter((value) => value !== null);
  const peak = Math.max(1, ...observed);
  const scale = peak > 100 ? 50 : peak > 20 ? 10 : 5;
  const xMax = isReplay ? Number(tickInput.max) : Math.max(1, service.series.length - 1);
  const series = [{color: colors.latency, points: values.map((value, index) => [index, value]),
    markers: observed.length < 3}];
  const legendItems = [[useRisk ? riskName : "Latency (ms)", colors.latency],
    ["Unreachable probe", colors.outage]];
  if (useRisk) {
    series.unshift({color: colors.comparison, dashed: true, points: [[0, data.threshold], [xMax, data.threshold]]});
    legendItems.push([`Benchmark threshold (${percent(data.threshold)})`, colors.comparison]);
  }
  const measurement = useRisk
    ? (service.risk === null ? "No forecast at this tick." : `Current risk ${percent(service.risk)}.`)
    : latest === null ? "Latest probe unreachable." : `Latest probe ${latest.toFixed(1)} milliseconds.`;
  panel.append(head, chart({
    xMax, yMax: useRisk ? 1 : Math.ceil(peak / scale) * scale,
    xLabel: isReplay ? Math.round
      : (index) => service.timestamps[Math.round(index)]
        ? localTime(service.timestamps[Math.round(index)], false)
        : "",
    yLabel: useRisk ? (y) => `${Math.round(y * 100)}%` : Math.round,
    series, cursor: isReplay ? values.length - 1 : null,
    outages: service.series.flatMap((value, index) => value === null ? [index] : []),
  }, `${service.name} ${metric}. ${measurement}`), legend(legendItems));
  if (service.observed_at) {
    panel.append(element("p",
      `Latest probe ${localTime(service.observed_at)} · ${service.series.length} samples · ${percent(service.success_rate)} reachable in this window`));
    panel.append(element("p", service.baseline_ms === null
      ? "The latency baseline needs at least eight prior successful probes."
      : `Recent latency baseline ${service.baseline_ms.toFixed(1)} ms (median)`));
  }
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
  if (data.truth) {
    const truth = element("div", undefined, "truth");
    truth.append(element("strong", `${data.truth.root} failed at tick ${data.truth.failure}`));
    truth.append(element("div", data.truth.lead_ticks === null
      ? `No warning in the ${data.horizon}-tick forecast window`
      : `Forecast crossed threshold ${data.truth.lead_ticks} ticks before failure`));
    panel.append(truth);
  }
  panel.append(element("h3", "Service dependencies", "mini-heading"));
  const topology = element("div", undefined, "dependencies");
  for (const [caller, dependencies] of Object.entries(data.dependencies)) {
    for (const dependency of dependencies) topology.append(element("span", `${caller} → ${dependency}`));
  }
  panel.append(topology);
  if (data.ranking.length) panel.append(element("p", `Dependency walk · ${data.ranking.slice(0, 3).join(" → ")}`));
  return panel;
}

function eventLog(data) {
  const panel = element("section", undefined, "panel padded");
  panel.append(heading("Event stream", "Jump to an observation or a forecast threshold crossing."));
  const labels = {outage: "Probe failed", recovery: "Probe recovered", threshold: "Risk crossed threshold"};
  const list = element("ol", undefined, "events");
  for (const event of data.events.slice(0, 8)) {
    const item = element("li");
    const time = element("button", `T+${String(event.tick).padStart(2, "0")}`, "secondary");
    time.type = "button";
    time.addEventListener("click", () => {
      stop();
      selectedService = event.service;
      tickInput.value = event.tick;
      tickInput.focus({preventScroll: true});
      updateTick();
    });
    item.append(time, element("strong", event.service), element("span", labels[event.kind]),
      element("span", event.risk === undefined ? "" : percent(event.risk)));
    list.append(item);
  }
  panel.append(data.events.length ? list : element("p", "No events observed yet. Play or scrub forward."));
  return panel;
}

function renderReplay(data) {
  const services = [...data.services].sort((a, b) =>
    (b.risk ?? -1) - (a.risk ?? -1) || a.name.localeCompare(b.name));
  const selected = services.find((service) => service.name === selectedService) || services[0];
  selectedService = selected.name;
  const unavailable = services.filter((service) => service.status === "DOWN").length;
  const topRisk = services[0].risk;
  const peak = Math.max(...services.map((service) => service.anomaly));
  const summary = metrics([
    ["Services", services.length],
    ["Unreachable", unavailable, unavailable ? "Latest probes failed" : "All latest probes succeeded"],
    ["Peak anomaly", peak.toFixed(2)],
    [data.model === "health_heuristic" ? "Highest heuristic risk" : "Highest forecast risk",
      topRisk === null ? "—" : percent(topRisk), `${names[data.model]} · ${data.horizon} ticks`],
  ]);
  const primary = serviceView(selected, data, true);
  const riskLabel = data.model === "health_heuristic" ? "Heuristic risk" : "Predicted risk";
  const inventory = serviceTable(services, selected, riskLabel, (name) => {
    selectedService = name;
    renderReplay(data);
  });
  const upper = element("div", undefined, "split");
  upper.append(primary, replayEvidence(data));
  const lower = element("div", undefined, "split");
  lower.append(inventory, eventLog(data));
  content.replaceChildren(summary, upper, lower);
}

function thresholdExplorer(report) {
  const panel = element("section", undefined, "panel padded explorer");
  const initialModel = selectedModel || report.active_model;
  const form = element("form", undefined, "threshold-form");
  const modelLabel = element("label", "Forecast model");
  const model = element("select");
  model.id = "policy-model";
  modelLabel.htmlFor = model.id;
  for (const [name, label] of Object.entries(names)) {
    const option = element("option", label);
    option.value = name;
    model.append(option);
  }
  model.value = initialModel;
  const thresholdLabel = element("label", "Warning threshold");
  const threshold = element("input");
  threshold.id = "warning-threshold";
  thresholdLabel.htmlFor = threshold.id;
  threshold.type = "range";
  threshold.min = 0;
  threshold.max = 100;
  threshold.value = Math.round(report.forecast[initialModel].threshold * 100);
  const value = element("output");
  value.htmlFor = threshold.id;
  const showValue = () => { value.textContent = `${threshold.value}%`; };
  showValue();
  threshold.addEventListener("input", showValue);
  thresholdLabel.append(value, threshold);
  modelLabel.append(model);
  const run = element("button", "Evaluate threshold", "primary");
  form.append(modelLabel, thresholdLabel, run);
  const result = element("div");
  result.setAttribute("role", "status");
  function showResult(policy) {
    const missed = Math.round((1 - policy.recall) * policy.incidents);
    result.replaceChildren(metrics([
      ["Alerts", policy.alerts],
      ["Missed outages", missed],
      ["Precision", policy.alerts ? percent(policy.precision) : "—"],
      ["False alerts / scenario", policy.false_alerts_per_scenario.toFixed(2)],
    ]));
  }
  showResult(report.forecast[initialModel].policy);
  form.addEventListener("submit", async (event) => {
    event.preventDefault();
    run.disabled = true;
    const query = new URLSearchParams({model: model.value, threshold: Number(threshold.value) / 100});
    result.textContent = "Evaluating on the policy cohort…";
    try {
      const response = await fetch(`/api/report?${query}`);
      if (!response.ok) throw new Error("Could not evaluate this threshold.");
      showResult(await response.json());
    } catch (error) {
      result.textContent = error.message;
    } finally {
      run.disabled = false;
    }
  });
  panel.append(heading("Test an alert threshold", "Compare alert volume and missed outages on the policy cohort."), form, result);
  return panel;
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
  const calibration = element("section", undefined, "panel padded signal");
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
  content.replaceChildren(summary, thresholdExplorer(report), split, performance);
}

function renderLive(data) {
  const query = byId("service-search").value.trim().toLowerCase();
  const status = byId("status-filter").value;
  const services = [...data.services].sort((a, b) =>
    impactOrder[liveStatus(a)] - impactOrder[liveStatus(b)] || a.name.localeCompare(b.name));
  const visible = services.filter((service) => {
    const state = liveStatus(service);
    return (status === "all" || status === state || (status === "attention" && state !== "up"))
      && `${service.name} ${service.collector || ""}`.toLowerCase().includes(query);
  });
  const count = (state) => services.filter((service) => liveStatus(service) === state).length;
  const summary = metrics([
    ["Endpoints reporting", services.length],
    ["Unreachable", count("down")],
    ["Latency spikes", count("slow")],
    ["Stale", count("stale"), "No probe in 60 seconds"],
  ]);
  const selected = visible.find((service) => service.id === activeLiveService) || visible[0];
  const focused = document.activeElement?.dataset?.serviceId;
  const inventory = element("section", undefined, "panel padded");
  inventory.append(heading("Endpoints", `${visible.length} of ${services.length} shown`));
  if (!selected) {
    const waiting = data.collectors?.filter((collector) => !collector.received).map((collector) => collector.id);
    inventory.append(element("p", services.length
      ? "No endpoints match these filters."
      : waiting?.length ? `Waiting for the first upload from ${waiting.join(", ")}.` : "Waiting for persisted TCP probes."));
    content.replaceChildren(summary, inventory);
    return;
  }
  activeLiveService = selected.id;
  const tabs = new Map();
  const rows = visible.map((service) => {
    const state = liveStatus(service);
    const button = element("button", service.name, "service-link");
    button.type = "button";
    button.dataset.serviceId = service.id;
    tabs.set(service.id, button);
    button.setAttribute("aria-pressed", String(service.id === selected.id));
    button.addEventListener("click", () => {
      activeLiveService = service.id;
      renderLive(data);
    });
    const latest = service.series.at(-1);
    return [button, element("span", statusNames[state], `badge ${state}`), service.collector || "Local",
      latest === null ? "—" : `${latest.toFixed(1)} ms`, localTime(service.observed_at)];
  });
  const listing = table(["Endpoint", "State", "Collector", "Last latency", "Last probe"], rows);
  listing.querySelectorAll("tbody tr")[visible.indexOf(selected)]?.classList.add("selected");
  inventory.append(listing);
  const evidence = element("section", undefined, "panel padded");
  evidence.append(heading("State changes", "Changes observed in the selected endpoint’s recent probe window."));
  if (selected.events.length) {
    evidence.append(table(["Time", "Observation"], [...selected.events].reverse().slice(0, 8).map((event) =>
      [localTime(event.at), event.kind === "outage" ? "Became unreachable" : "Recovered"])));
  } else evidence.append(element("p", "No reachability changes in this window."));
  const split = element("div", undefined, "split");
  split.append(serviceView(selected, {}, false), evidence);
  content.replaceChildren(summary, inventory, split);
  if (focused) tabs.get(focused)?.focus({preventScroll: true});
}

function monitorSetup(issue) {
  const {code, error} = issue;
  const panel = element("section", undefined, "panel setup");
  const hostedLink = () => {
    const button = element("button", "Open Hosted Checks", "secondary");
    button.type = "button";
    button.addEventListener("click", () => byId("checks").click());
    return button;
  };
  if (code === "token_required") {
    panel.append(heading("Connect to this workspace", "Use the viewer token configured on this Pulse deployment."));
    const form = element("form", undefined, "connect-form");
    const label = element("label", "Viewer token");
    label.htmlFor = "viewer-token";
    const input = element("input");
    input.id = "viewer-token";
    input.type = "password";
    input.required = true;
    const submit = element("button", "Connect", "primary");
    form.append(label, input, submit);
    form.addEventListener("submit", (event) => {
      event.preventDefault();
      viewerToken = input.value.trim();
      load();
    });
    panel.append(form);
    if (error && error.includes("rejected")) panel.append(element("p", error, "inline-error"));
  } else if (code === "not_configured") {
    panel.append(heading("Connect a telemetry source", "Monitor your own endpoints by connecting a collector that records TCP probes."));
    const link = element("a", "Set up remote monitoring", "help-link");
    link.href = "https://github.com/John-Tenkorang-Anim/Pulse/blob/main/DEPLOYMENT.md";
    const command = element("code", "python3 -m pulsebench.server --config config.txt");
    const help = element("p");
    help.append(document.createTextNode("Already running the Java monitor? Open its database locally with "), command);
    panel.append(link, help, hostedLink());
  } else if (code?.startsWith("database_")) {
    const headingText = {
      database_missing: "Waiting for the local monitor",
      database_uninitialized: "Waiting for Pulse probe tables",
      database_busy: "Probe database is busy",
      database_unavailable: "Check the local database path",
    };
    panel.append(heading(headingText[code], error));
    const path = element("p");
    path.append(document.createTextNode("Database: "), element("code", issue.database));
    panel.append(path);
    if (code === "database_missing" || code === "database_uninitialized") {
      panel.append(element("p", "From the repository root, start the Java monitor in another terminal:"),
        element("pre", issue.start_command, "setup-command"));
    } else if (code === "database_unavailable") {
      panel.append(element("p", "Launch the workbench with --config pointing to the Java monitor's configuration, or use --database to select its SQLite file."));
    }
    if (issue.retry) panel.append(element("p", "This page will pick up the probes automatically."));
    panel.append(hostedLink());
  } else {
    panel.append(heading("Telemetry unavailable", error || "Check the telemetry source and try again."));
    const retry = element("button", "Retry connection", "secondary");
    retry.addEventListener("click", () => load());
    panel.append(retry);
  }
  content.replaceChildren(panel);
}

function pollLive() {
  clearInterval(liveRefresh);
  liveRefresh = setInterval(() => {
    if (view === "live" && (liveData || waitingForDatabase) && !request) load();
  }, 15_000);
}

async function load() {
  request?.abort();
  const controller = new AbortController();
  request = controller;
  const current = view;
  const query = new URLSearchParams({seed, tick: tickInput.value});
  if (fault.service) {
    for (const [key, value] of Object.entries(fault)) query.set(key, value);
  }
  const endpoint = {replay: `replay?${query}`,
    models: "report", live: "live"}[current];
  try {
    const headers = current === "live" && viewerToken ? {Authorization: `Bearer ${viewerToken}`} : {};
    const response = await fetch(`/api/${endpoint}`, {signal: controller.signal, headers});
    const data = await response.json();
    if (controller.signal.aborted) return;
    if (!response.ok) {
      byId("error").textContent = data.error;
      byId("error").hidden = false;
      if (current === "live") {
        waitingForDatabase = data.retry === true;
        byId("source-label").textContent = data.code === "token_required" ? "Locked"
          : waitingForDatabase ? "Waiting for local probes" : "Disconnected";
        if (response.status === 401 || !liveData || data.code === "not_configured") {
          if (response.status === 401) viewerToken = "";
          liveData = undefined;
          byId("monitor-controls").hidden = true;
          byId("error").hidden = true;
          monitorSetup(data);
        } else {
          byId("refresh-status").textContent = "Refresh failed · showing last received data";
        }
        return;
      }
      throw new Error(data.error);
    }
    byId("error").hidden = true;
    if (current === "models") renderReport(data);
    else if (current === "replay") renderReplay(data);
    else {
      waitingForDatabase = false;
      liveData = data;
      byId("source-label").textContent = data.source === "remote" ? "Remote collectors" : "Local SQLite";
      byId("monitor-controls").hidden = false;
      byId("disconnect").hidden = data.source !== "remote";
      byId("refresh-status").textContent = `Updated ${localTime(Date.now())}`;
      renderLive(data);
    }
  } catch (error) {
    if (controller.signal.aborted) return;
    byId("error").textContent = error.message;
    byId("error").hidden = false;
    if (current === "live") {
      byId("source-label").textContent = "Disconnected";
      if (liveData) byId("refresh-status").textContent = "Refresh failed · showing last received data";
      else {
        byId("error").hidden = true;
        monitorSetup({code: "network_error", error: error.message});
      }
    } else content.replaceChildren();
  } finally {
    if (request === controller) request = undefined;
    if (!controller.signal.aborted) content.setAttribute("aria-busy", "false");
  }
}

function stop() {
  clearTimeout(playback);
  playback = undefined;
  playbackGeneration++;
  byId("play").textContent = "▶ Play";
}

function updateTick() {
  byId("clock").textContent = `Tick ${tickInput.value} of ${tickInput.max}`;
  return load();
}

for (const [id, labels] of Object.entries(views)) {
  byId(id).addEventListener("click", () => {
    if (id === view) return;
    hostedWorkspace.stop();
    request?.abort();
    view = id;
    selectedService = fault.service || undefined;
    stop();
    clearInterval(liveRefresh);
    for (const key of Object.keys(views)) byId(key).removeAttribute("aria-current");
    byId(id).setAttribute("aria-current", "page");
    ["source-label", "title", "description"].forEach((key, index) => {
      byId(key).textContent = labels[index];
    });
    byId("controls").hidden = id !== "replay";
    byId("scenario").hidden = id !== "replay";
    byId("monitor-controls").hidden = true;
    byId("error").hidden = true;
    content.setAttribute("aria-busy", "true");
    content.replaceChildren(element("p", "Loading workspace…", "notice"));
    if (id === "checks") hostedWorkspace.start();
    else load();
    if (id === "live") {
      liveData = undefined;
      waitingForDatabase = false;
      pollLive();
    }
  });
}

function play() {
  const generation = ++playbackGeneration;
  byId("play").textContent = "Ⅱ Pause";
  const next = async () => {
    tickInput.stepUp();
    await updateTick();
    if (generation !== playbackGeneration) return;
    if (tickInput.value === tickInput.max) stop();
    else playback = setTimeout(next, 450);
  };
  playback = setTimeout(next, 450);
}

byId("play").addEventListener("click", () => {
  if (playback) return stop();
  if (tickInput.value === tickInput.max) {
    tickInput.value = tickInput.min;
    updateTick();
  }
  play();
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
byId("severity").addEventListener("input", () => {
  byId("severity-value").textContent = byId("severity").value;
});
byId("fault-service").addEventListener("change", () => {
  const benchmark = !byId("fault-service").value;
  byId("fault-pattern").disabled = benchmark;
  byId("severity").disabled = benchmark;
});
byId("scenario").addEventListener("submit", (event) => {
  event.preventDefault();
  stop();
  selectedService = undefined;
  seed = byId("seed").value;
  fault = readFault();
  selectedService = fault.service || undefined;
  tickInput.value = tickInput.min;
  updateTick();
  play();
});
for (const control of ["service-search", "status-filter"]) {
  byId(control).addEventListener("input", () => {
    if (liveData) renderLive(liveData);
  });
}
byId("refresh-live").addEventListener("click", () => load());
byId("disconnect").addEventListener("click", () => {
  viewerToken = "";
  liveData = undefined;
  activeLiveService = undefined;
  byId("monitor-controls").hidden = true;
  content.replaceChildren();
  load();
});
if (location.hash === "#collectors") byId("live").click();
else hostedWorkspace.start();
