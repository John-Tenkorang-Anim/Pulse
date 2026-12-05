# ML problem specification

| Task | Inputs at inference | Target and horizon | Evaluation | Reference |
|---|---|---|---|---|
| Failure forecasting | Eight observations ending at the current successful probe. Each records latency or an unreachable result. | At least one unreachable probe in the next five ticks. Windows without five observed future ticks are censored from evaluation. | Alert precision, outage recall, median lead time, false alerts per scenario, Brier score, and ten-bin expected calibration error. | Windowed reliability and latency health heuristic |
| Anomaly detection | Current probe and up to sixteen earlier successful latencies, requiring at least eight. | A flag at robust anomaly score ≥ 5. Adjacent flags collapse into one event per scenario. | Event F1 and median delay from fault onset. The first event beginning inside the incident interval matches the label. Extra events are false positives. | Rolling median with median absolute deviation |
| Root-cause localization | Peak anomaly evidence over the four ticks ending at the first confirmed root outage, plus the configured dependency graph for the graph method. | Rank all services by likelihood of starting the fault. | Top-1 and top-3 on the held-out topology, conditional on the incident window being supplied by the evaluator. | Rank by anomaly evidence |
| Incident investigation | Forecasts, diagnostics, traces, and infrastructure context. | Attribute the fault and support each claim with an evidence ID. | Root-cause accuracy, citation support and latency on independently labeled incidents. | Anomaly ranking plus evidence summary. Future task. |

## Forecast policy

Features include mean successful latency, difference between window halves, mean absolute consecutive successful-latency change, loss rate, and latest latency. Training fits feature normalization and an L2-regularized logistic classifier. A separate calibration cohort fits Platt scaling on the classifier's logits.

On the policy cohort, each forecast method selects a fixed threshold to maximize affected-service recall under 0.35 false alerts per scenario. The cooldown is five ticks per service. The learned variant with lower policy Brier score becomes the candidate. The untouched cohort checks the frozen policy for better precision, at least equal recall, a positive median warning time, and a false-alert rate within budget. Precision is displayed as “No alerts” for a policy that never fires. The heuristic uses the same observation window and is an approximation of the monitor's health score.

RCA evaluation starts at the true first outage for each labeled scenario. This measures localization given an incident window. The monitor's Java health score remains a heuristic. Its latency component receives 50% credit at the configured threshold.
