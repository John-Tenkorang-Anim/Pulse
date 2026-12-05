# Roadmap

Pulse uses its Java monitor as the initial telemetry source and develops ML models against an independently reproducible benchmark. The first workbench is loopback-only and serves prognostic models on simulation data. Live observations come from a read-only SQLite connection.

1. Collect independently labeled live incidents and compare synthetic and live cohorts. Extend the simulator with multiple unseen graphs, overlapping faults, and trace-informed propagation.
2. Benchmark stronger forecasting and anomaly models. Publish calibration, coverage, lead time, and alert budgets on a fresh held-out cohort. Promote candidates that pass the preregistered gates.
3. Ingest service dependency traces, evaluate graph localization under noisy and incomplete dependencies, and add trace evidence to the workbench.
4. Evaluate evidence-linked incident summaries and a self-hosted model that can query read-only telemetry and runbooks. Measure claim support and recovery from interrupted investigations.
5. Expand into AI endpoint telemetry, registry-backed rollouts, drift monitoring, and published benchmark releases.
