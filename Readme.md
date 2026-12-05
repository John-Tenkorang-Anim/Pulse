# Pulse

**Self-hosted TCP monitoring with a reproducible reliability ML workbench.**

Pulse pairs a Java monitoring daemon with PulseBench, a CPU-runnable benchmark for predicting service failures, detecting anomalies, and ranking possible root causes. The workbench replays held-out failures, compares evaluation results, and reads the monitor's SQLite probe history locally.

## Monitor a public service

Deploy Pulse with Redis and a workspace token, then add your service's public HTTPS health URL in **Hosted checks**. Pulse records actual HTTP results and response time, and a hosted scheduler can continue checks after your browser closes. [Hosted deployment setup](DEPLOYMENT.md#hosted-https-monitoring)

## Run the workbench

From the repository root with Python 3.10 or newer:

```bash
python3 -m pulsebench.pipeline --dataset
python3 -m pulsebench.server
```

Open [Pulse Workbench](http://127.0.0.1:8090).

- **Fault Lab** lets you inject a latency ramp or an abrupt outage into a selected service, or replay an unchanged benchmark seed. Inspect latency, point-in-time risk, anomaly rankings, and a timeline of threshold crossings, outages, and recoveries. Once the root service fails, compare the model’s warning time with the forecast horizon. Custom runs are experiments outside the published benchmark.
- **Model Lab** compares alert policies and plots the reliability of each model's probabilities on held-out data.
- **Hosted checks** runs public HTTPS health checks from the deployed app. **Collectors** reads authenticated remote TCP probe windows or the Java monitor’s SQLite history on loopback.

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

With the Java monitor running, open **Collectors** from a second terminal in the same working directory. The workbench reads the monitor’s `db_path` directly from its config:

```bash
python3 -m pulsebench.server --config config.txt --port 0
```

Open the Local Collectors URL printed at startup. If the database has yet to be created, the page waits and refreshes automatically. Use `--database PATH` to open a database directly. For a hosted workspace fed by collectors on monitoring hosts, follow the [remote deployment instructions](DEPLOYMENT.md#monitor-remote-services-from-the-hosted-workbench).

## Contribute

```bash
python3 -m unittest discover -s tests -v
bash test.sh
```

The Python and Java suites run in CI. Benchmark contributions should include the scenario split, metric definition and result for the simpler baseline. [Contribution guide](CONTRIBUTING.md) · [Roadmap](docs/roadmap.md) · [Apache-2.0 license](LICENSE)


## Sharing a release

Pulse source is available under [Apache-2.0](LICENSE). When preparing a public release, review the tracked files and any commits you plan to publish for credentials, local configuration, and real telemetry. The demo runs from generated scenarios and needs no service credentials. After CI passes, tag the reviewed commit and publish a GitHub Release with the workbench quick start, benchmark version, and known limitations.
