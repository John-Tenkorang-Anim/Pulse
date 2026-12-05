"""Train, calibrate, select thresholds and evaluate on disjoint cohorts."""
import argparse
from dataclasses import asdict
import json
from pathlib import Path
from statistics import mean, median

from .data import HORIZON, SPLITS, VERSION, examples, simulate
from .diagnostics import anomaly, rank
from .model import fit, pack

BUDGET = 0.35
COOLDOWN = HORIZON


def heuristic(values):
    latency, _, _, loss, _ = values
    latency_health = max(0, 1 - latency / 200)
    return 1 - (0.5 * (1 - loss) + 0.3 * latency_health + 0.2)


def alert_metrics(groups, threshold):
    alerts = false_alerts = incidents = detected = 0
    lead_times = []
    for scenario, rows in groups:
        last_alert = {}
        first_failure = {name: series.index(None) for name, series in scenario.telemetry.items()
                         if None in series}
        incidents += len(first_failure)
        detected_services = set()
        for service, tick, probability, label in rows:
            if probability < threshold or tick - last_alert.get(service, -COOLDOWN) < COOLDOWN:
                continue
            alerts += 1
            last_alert[service] = tick
            if not label:
                false_alerts += 1
            elif service not in detected_services:
                detected_services.add(service)
                lead_times.append(first_failure[service] - tick)
        detected += len(detected_services)
    return {"precision": (alerts - false_alerts) / max(1, alerts),
            "recall": detected / max(1, incidents),
            "false_alerts_per_scenario": false_alerts / len(groups),
            "median_lead_ticks": median(lead_times) if lead_times else None,
            "alerts": alerts, "incidents": incidents}


def choose_threshold(groups):
    candidates = (i / 100 for i in range(101))
    results = [(threshold, alert_metrics(groups, threshold)) for threshold in candidates]
    return max(((threshold, result) for threshold, result in results
                if result["false_alerts_per_scenario"] <= BUDGET),
               key=lambda pair: (pair[1]["recall"], pair[1]["precision"], pair[0]))


def calibration(rows):
    bins = [[] for _ in range(10)]
    for p, label in rows:
        bins[min(9, int(p * 10))].append((p, label))
    reliability = [{"count": len(bucket), "confidence": mean(p for p, _ in bucket),
                    "frequency": mean(label for _, label in bucket)}
                   for bucket in bins if bucket]
    return {"brier": mean((p - label) ** 2 for p, label in rows),
            "ece": sum(b["count"] * abs(b["confidence"] - b["frequency"])
                       for b in reliability) / len(rows),
            "reliability": reliability}


def diagnostics(scenarios):
    top1 = top3 = raw_top1 = count = tp = fp = fn = 0
    delays = []
    for scenario in scenarios:
        detected = [tick for tick in range(8, len(next(iter(scenario.telemetry.values()))))
                    if any(anomaly(series, tick) >= 5 for series in scenario.telemetry.values())]
        # Collapse adjacent flags into alerts, then match at most one alert per incident.
        starts = [tick for i, tick in enumerate(detected)
                  if i == 0 or detected[i - 1] != tick - 1]
        matches = [tick for tick in starts
                   if scenario.root and scenario.onset <= tick < scenario.recovery]
        tp += bool(matches)
        fp += len(starts) - bool(matches)
        fn += bool(scenario.root and not matches)
        if scenario.root is None:
            continue
        if matches:
            delays.append(matches[0] - scenario.onset)
        # RCA is evaluated at the first confirmed outage, including missed detections.
        evidence = {name: max(anomaly(series, tick)
                              for tick in range(scenario.failure - 3, scenario.failure + 1))
                    for name, series in scenario.telemetry.items()}
        ranking = rank(scenario.graph, evidence)
        raw_top1 += min(evidence, key=lambda name: (-evidence[name], name)) == scenario.root
        top1 += ranking[0] == scenario.root
        top3 += scenario.root in ranking[:3]
        count += 1
    return {"anomaly": {"event_f1": 2 * tp / max(1, 2 * tp + fp + fn),
                        "median_delay_ticks": median(delays) if delays else None,
                        "tp": tp, "fp": fp, "fn": fn},
            "rca": {"raw_top1": raw_top1 / count, "walk_top1": top1 / count,
                    "walk_top3": top3 / count, "incidents": count}}


def run():
    datasets = {name: [(s, list(examples(s))) for s in map(simulate, seeds)]
                for name, seeds in SPLITS.items()}
    forecaster = fit([(values, label) for _, rows in datasets["train"]
                      for _, _, values, label in rows])
    calibrator = fit([((forecaster.logit(values),), label)
                      for _, rows in datasets["calibration"] for _, _, values, label in rows])
    methods = {
        "health_heuristic": heuristic,
        "logistic": forecaster.probability,
        "calibrated_logistic": lambda values: calibrator.probability((forecaster.logit(values),)),
    }
    report = {}
    for name, predict in methods.items():
        def score(split):
            return [(scenario, [(service, tick, predict(values), label)
                                for service, tick, values, label in rows])
                    for scenario, rows in datasets[split]]
        policy_rows = score("policy")
        threshold, policy = choose_threshold(policy_rows)
        policy_brier = calibration([(p, label) for _, rows in policy_rows
                                    for _, _, p, label in rows])["brier"]
        test = score("test")
        report[name] = {"threshold": threshold, "policy": policy, "policy_brier": policy_brier,
                        "test": alert_metrics(test, threshold),
                        "calibration": calibration([(p, label) for _, rows in test
                                                    for _, _, p, label in rows])}
    candidate = min(("logistic", "calibrated_logistic"), key=lambda name: report[name]["policy_brier"])
    challenger = report[candidate]["test"]
    baseline = report["health_heuristic"]["test"]
    passes = (challenger["false_alerts_per_scenario"] <= BUDGET
              and challenger["precision"] > baseline["precision"]
              and challenger["recall"] >= baseline["recall"]
              and (challenger["median_lead_ticks"] or 0) > 0)
    return {"version": VERSION, "horizon_ticks": HORIZON, "false_alert_budget": BUDGET,
            "splits": {name: [seeds.start, seeds.stop - 1] for name, seeds in SPLITS.items()},
            "promotion_gate_passed": passes, "candidate": candidate,
            "active_model": candidate if passes else "health_heuristic", "forecast": report,
            **diagnostics([s for s, _ in datasets["test"]]), "model": pack(forecaster, calibrator)}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, default=Path("artifacts"))
    parser.add_argument("--dataset", action="store_true", help="also export labeled scenarios as JSONL")
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=True)
    report = run()
    (args.output / "report.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    if args.dataset:
        with (args.output / "scenarios.jsonl").open("w", encoding="utf-8") as output:
            for split, seeds in SPLITS.items():
                for seed in seeds:
                    output.write(json.dumps({"split": split, **asdict(simulate(seed))}) + "\n")
    print(json.dumps({key: value for key, value in report.items() if key != "model"}, indent=2))


if __name__ == "__main__":
    main()
