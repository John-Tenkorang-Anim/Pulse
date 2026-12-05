# Pulse

**Self-hosted TCP monitoring with a reproducible reliability ML workbench.**

Pulse pairs a Java monitoring daemon with PulseBench, a CPU-runnable benchmark for predicting service failures, detecting anomalies, and ranking possible root causes. The workbench replays held-out failures, compares evaluation results, and reads the monitor's SQLite probe history locally.

## Run the workbench

From the repository root with Python 3.10 or newer:

```bash
python3 -m pulsebench.pipeline --dataset
python3 -m pulsebench.server
```

Open [Pulse Workbench](http://127.0.0.1:8090). Choose a scenario and press **Play**, or scrub the timeline to inspect a specific tick. Fault Lab displays the observations available at that tick and reveals the recorded root cause once the failure occurs. Model Lab shows held-out metrics and the model selected for replay.

The pipeline writes `artifacts/report.json` with the model, feature schema hash, thresholds and results. The optional `--dataset` flag writes the 400 labeled scenarios to `artifacts/scenarios.jsonl`. Training uses the Python standard library and runs locally.

## PulseBench 0.1 results

The test cohort contains 100 simulated scenarios, including 74 incidents and 227 affected-service outages, on a dependency topology held out from training. Each model gets the same policy budget of 0.35 false alerts per scenario. Lead time is measured in simulation ticks.

| Forecast method | Precision | Outage recall | False alerts / scenario | Median lead | Brier |
|---|---:|---:|---:|---:|---:|
| Health heuristic | No alerts | 0.0% | 0.00 | — | 0.0513 |
| Logistic regression | 72.3% | 32.2% | 0.28 | 3 ticks | 0.0339 |
| Platt-calibrated logistic regression | 73.0% | 32.2% | 0.27 | 2 ticks | 0.0341 |

The replay uses logistic regression, which had the lowest Brier score on the policy cohort and passed the held-out promotion gate. The rolling anomaly detector achieved **0.617 event F1** with **4.5 ticks** median detection delay. Anomaly ranking achieved **97.3% top-1** localization at the first confirmed outage. The dependency walk achieved **77.0% top-1** and **97.3% top-3**. PulseBench currently measures performance on synthetic scenarios. [Dataset card](docs/pulsebench.md) · [ML problem specification](docs/ml-problem-spec.md)

## Run the TCP monitor

With Java 21:

```bash
cp config.example.txt config.txt
bash build.sh
java -jar pulse-server.jar config.txt
```

The example monitors the daemon's web port at `localhost:8080`. Edit the endpoint list before monitoring your own services. Open the Java dashboard at [localhost:8080](http://localhost:8080) or subscribe to newline-delimited alert events with `nc localhost 9000`. The Java runtime includes peer coordination, a terminal dashboard, anomaly scoring, and SQLite persistence. See the [monitor deployment notes](DEPLOYMENT.md).

Open the workbench's **Live telemetry** view by starting it with the same database path:

```bash
python3 -m pulsebench.server --database pulse.db
```

Live telemetry refreshes every five seconds and reads the most recent persisted probes. Failure probabilities are served in Fault Lab, where the training distribution and evaluation horizon are defined.

## Contribute

```bash
python3 -m unittest discover -s tests -v
bash test.sh
```

The Python and Java suites run in CI. Benchmark contributions should include the scenario split, metric definition and result for the simpler baseline. [Contribution guide](CONTRIBUTING.md) · [Roadmap](docs/roadmap.md) · [Apache-2.0 license](LICENSE)
