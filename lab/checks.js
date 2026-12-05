"use strict";

const hostedWorkspace = (() => {
  let token = "";
  let data;
  let selectedId;
  let active = false;
  let refreshTimer;
  let request;
  let busy = false;

  const root = () => document.getElementById("content");
  const indicator = () => document.getElementById("source-label");
  const clock = (date) => date.toLocaleTimeString([], {hour: "numeric", minute: "2-digit"});
  const sampleClock = (at) => new Date(at).toLocaleString([], {
    month: "short", day: "numeric", hour: "numeric", minute: "2-digit",
  });

  function node(tag, label, className) {
    const result = document.createElement(tag);
    if (label !== undefined) result.textContent = label;
    if (className) result.className = className;
    return result;
  }

  function button(label, action, className = "secondary") {
    const result = node("button", label, className);
    result.type = "button";
    result.addEventListener("click", action);
    return result;
  }

  function field(label, input) {
    const wrapper = node("label", label, "field");
    wrapper.append(input);
    return wrapper;
  }

  function actionError(error, target) {
    target.textContent = error.message;
    target.hidden = false;
  }

  async function api(payload, signal) {
    const headers = token ? {Authorization: `Bearer ${token}`} : {};
    if (payload) headers["Content-Type"] = "application/json";
    const response = await fetch("/api/checks", {
      signal, headers, method: payload ? "POST" : "GET", body: payload && JSON.stringify(payload),
    });
    const value = await response.json();
    if (!response.ok) {
      const error = new Error(value.error);
      error.code = value.code;
      error.status = response.status;
      throw error;
    }
    return value;
  }

  function setup(error) {
    const panel = node("section", undefined, "start-panel");
    const copy = node("div", undefined, "start-copy");
    if (error.code === "token_required") {
      indicator().textContent = "Workspace locked";
      copy.append(node("span", "WORKSPACE ACCESS", "overline"),
        node("h2", "Open your monitoring workspace"),
        node("p", "Sign in with the workspace token. Then add a public HTTPS endpoint to check it from the cloud."));
      const input = node("input");
      input.type = "password";
      input.required = true;
      input.autocomplete = "current-password";
      input.name = "workspace-token";
      const form = node("form", undefined, "sign-in");
      const submit = node("button", "Open workspace", "primary");
      form.append(field("Workspace token", input), submit);
      form.addEventListener("submit", (event) => {
        event.preventDefault();
        token = input.value.trim();
        load();
      });
      copy.append(form);
      if (error.rejected) copy.append(node("p", "The workspace token was rejected.", "inline-error"));
    } else if (error.code === "not_configured") {
      indicator().textContent = "Setup required";
      copy.append(node("span", "DEPLOYMENT SETUP", "overline"),
        node("h2", "Enable hosted monitoring"),
        node("p", "The deployment owner needs to attach a Redis store and set a workspace token. Once enabled, add an HTTPS endpoint here to get the first result."));
      const docs = node("a", "Open setup guide ↗", "primary docs-link");
      docs.href = "https://github.com/John-Tenkorang-Anim/Pulse/blob/main/DEPLOYMENT.md#hosted-https-monitoring";
      copy.append(docs);
    } else {
      indicator().textContent = "Workspace unavailable";
      copy.append(node("h2", "The workspace couldn't be loaded"), node("p", error.message),
        button("Reload workspace", load, "secondary"));
    }
    const steps = node("ol", undefined, "setup-steps");
    for (const [title, description] of [
      ["Add an HTTPS URL", "Use the health endpoint of a service you operate."],
      ["Run the first check", "Pulse records the HTTP result and response time."],
      ["Follow changes", "Scheduled checks keep building history after you close the tab."],
    ]) {
      const row = node("li");
      row.append(node("strong", title), node("span", description));
      steps.append(row);
    }
    panel.append(copy, steps);
    root().replaceChildren(panel);
  }

  function pill(state) {
    const status = {healthy: "Operational", failing: "Failing", pending: "Pending"};
    return node("span", status[state], `check-state ${state}`);
  }

  function history(samples) {
    const strip = node("div", undefined, "history-strip");
    strip.setAttribute("role", "img");
    strip.setAttribute("aria-label", `${samples.filter((sample) => sample.ok).length} successful checks out of ${samples.length}`);
    for (const sample of samples.slice(-24)) {
      const bar = node("span", undefined, sample.ok ? "sample-ok" : "sample-fail");
      bar.title = `${sampleClock(sample.at)} · ${sample.ok ? `HTTP ${sample.status}` : sample.error}`;
      strip.append(bar);
    }
    return strip;
  }

  function openForm(check) {
    const modal = node("dialog", undefined, "check-dialog");
    const form = node("form");
    const name = node("input");
    name.maxLength = 70;
    name.placeholder = "Production API";
    const url = node("input");
    url.type = "url";
    url.required = true;
    url.maxLength = 512;
    url.placeholder = "https://api.example.com/health";
    const feedback = node("p", undefined, "inline-error");
    feedback.setAttribute("role", "alert");
    feedback.hidden = true;
    const confirm = node("button", check ? "Remove check" : "Add and run check", check ? "danger-button" : "primary");
    const actions = node("div", undefined, "dialog-actions");
    actions.append(button("Cancel", () => modal.close()), confirm);
    const heading = node("h2", check ? "Remove this check?" : "Add an HTTPS check");
    heading.id = "check-dialog-title";
    modal.setAttribute("aria-labelledby", heading.id);
    form.append(heading);
    if (check) {
      form.append(node("p", `${check.name} and its recorded check history will be removed.`));
    } else {
      form.append(node("p", "A successful check returns an HTTP 2xx response."),
        field("Display name (optional)", name), field("Health endpoint URL", url));
    }
    form.append(feedback, actions);
    form.addEventListener("submit", async (event) => {
      event.preventDefault();
      confirm.disabled = true;
      feedback.hidden = true;
      try {
        if (check) {
          await api({action: "remove", id: check.id});
          selectedId = undefined;
          modal.close();
          await load();
          document.querySelector(".check-toolbar button")?.focus();
        } else {
          const created = await api({action: "add", name: name.value, url: url.value});
          selectedId = created.id;
          modal.close();
          await load();
          await runCheck(created.id);
        }
      } catch (error) {
        actionError(error, feedback);
        confirm.disabled = false;
      }
    });
    modal.append(form);
    modal.addEventListener("close", () => modal.remove(), {once: true});
    document.body.append(modal);
    modal.showModal();
  }

  async function runCheck(id) {
    busy = true;
    request?.abort();
    draw();
    let message;
    try {
      await api({action: "run", id});
    } catch (error) {
      message = error;
    }
    busy = false;
    await load();
    if (active && message) {
      const feedback = root().querySelector(".check-feedback");
      if (feedback) actionError(message, feedback);
    }
    if (active) root().querySelector('[data-check-focus="run"]')?.focus({preventScroll: true});
  }

  function details(check) {
    const panel = node("section", undefined, "check-detail panel");
    const headline = node("div", undefined, "check-detail-head");
    const labels = node("div");
    labels.append(node("h2", check.name), node("p", check.url, "check-url"));
    const actions = node("div", undefined, "check-actions");
    const run = button(busy ? "Checking…" : "Run check", () => runCheck(check.id), "primary");
    run.dataset.checkFocus = "run";
    run.disabled = busy;
    const remove = button("Remove", () => openForm(check));
    remove.dataset.checkFocus = "remove";
    actions.append(run, remove);
    headline.append(labels, actions);
    const message = node("p", undefined, "check-feedback inline-error");
    message.setAttribute("role", "status");
    message.hidden = true;
    panel.append(headline, message);
    if (!check.samples.length) {
      panel.append(node("p", busy ? "Waiting for the first HTTPS response…" : "This endpoint has no recorded checks yet."));
      return panel;
    }
    const latest = check.samples.at(-1);
    const healthy = check.samples.filter((sample) => sample.ok).length;
    const historyHeading = node("div", undefined, "check-history-heading");
    historyHeading.append(node("h3", "Check history"),
      node("span", `${Math.round(100 * healthy / check.samples.length)}% successful · ${check.samples.length} recorded`));
    panel.append(historyHeading, history(check.samples));
    const list = node("ul", undefined, "sample-list");
    for (const sample of [...check.samples].reverse().slice(0, 8)) {
      const row = node("li");
      row.append(node("time", sampleClock(sample.at)), pill(sample.ok ? "healthy" : "failing"),
        node("span", sample.ok ? `HTTP ${sample.status}` : sample.error),
        node("span", sample.ok ? `${sample.latency_ms} ms` : "—", "measure"));
      list.append(row);
    }
    panel.append(node("p", `Last checked ${sampleClock(latest.at)}`, "last-checked"), list);
    return panel;
  }

  function draw() {
    if (!active || !data) return;
    const focus = document.activeElement?.dataset?.checkFocus;
    const restartFocus = () => {
      if (focus) root().querySelector(`[data-check-focus="${focus}"]`)?.focus({preventScroll: true});
    };
    const toolbar = node("div", undefined, "check-toolbar");
    const title = node("div");
    title.append(node("h2", "HTTPS checks"));
    title.append(node("p", data.scheduled
      ? "The scheduler can run checks while this page is closed."
      : "Run checks on demand. The deployment owner can enable a scheduler."));
    const actions = node("div", undefined, "check-actions");
    const add = button("+ Add check", () => openForm(), "primary");
    add.dataset.checkFocus = "add";
    const signOut = button("Sign out", () => {
      token = "";
      data = undefined;
      selectedId = undefined;
      load();
    });
    signOut.dataset.checkFocus = "signout";
    if (data.checks.length) actions.append(add);
    actions.append(signOut);
    toolbar.append(title, actions);
    const section = node("section", undefined, "panel check-list");
    section.append(toolbar);
    if (!data.checks.length) {
      const empty = node("div", undefined, "check-empty");
      const addFirst = button("Add an endpoint", () => openForm(), "primary");
      addFirst.dataset.checkFocus = "add-first";
      empty.append(node("div", "+", "empty-symbol"), node("h3", "Add your first endpoint"),
        node("p", "Start with a public HTTPS health URL. Pulse will make the request and show the result here."), addFirst);
      section.append(empty);
      root().replaceChildren(section);
      restartFocus();
      return;
    }
    const overview = node("div", undefined, "check-summary");
    for (const [label, value] of [
      ["Endpoints", data.checks.length],
      ["Operational", data.checks.filter((check) => check.state === "healthy").length],
      ["Failing", data.checks.filter((check) => check.state === "failing").length],
    ]) {
      const stat = node("div", undefined, "panel check-stat");
      stat.append(node("span", label), node("strong", value));
      overview.append(stat);
    }
    const selected = data.checks.find((check) => check.id === selectedId) || data.checks[0];
    selectedId = selected.id;
    const rows = node("div", undefined, "check-rows");
    for (const check of data.checks) {
      const last = check.samples.at(-1);
      const row = node("button", undefined, "check-row");
      row.type = "button";
      row.dataset.checkFocus = `check-${check.id}`;
      row.setAttribute("aria-pressed", String(check.id === selected.id));
      const label = node("span", undefined, "check-label");
      label.append(node("strong", check.name), node("small", new URL(check.url).host));
      row.append(label, pill(check.state), node("span", last?.ok ? `${last.latency_ms} ms` : "—", "measure"));
      row.addEventListener("click", () => {
        selectedId = check.id;
        draw();
        root().querySelector('.check-row[aria-pressed="true"]')?.focus({preventScroll: true});
      });
      rows.append(row);
    }
    section.append(rows);
    const grid = node("div", undefined, "check-grid");
    grid.append(section, details(selected));
    root().replaceChildren(overview, grid);
    restartFocus();
  }

  async function load(refresh = false) {
    request?.abort();
    const controller = new AbortController();
    request = controller;
    try {
      const next = await api(null, controller.signal);
      if (!active || controller.signal.aborted) return;
      data = next;
      indicator().textContent = `Updated ${clock(new Date())}`;
      draw();
    } catch (error) {
      if (!active || controller.signal.aborted) return;
      if (refresh && data && error.status !== 401) {
        indicator().textContent = "Refresh failed";
        return;
      }
      if (error.status === 401) {
        error.rejected = Boolean(token);
        token = "";
        data = undefined;
      }
      setup(error);
    } finally {
      if (request === controller) {
        request = undefined;
        root().setAttribute("aria-busy", "false");
      }
    }
  }

  function start() {
    active = true;
    load();
    refreshTimer = setInterval(() => {
      if (!busy && data && !request && !document.querySelector(".check-dialog")) load(true);
    }, 15_000);
  }

  function stop() {
    active = false;
    request?.abort();
    clearInterval(refreshTimer);
  }

  return {start, stop};
})();
