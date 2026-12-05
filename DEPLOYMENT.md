# Deploy Pulse

The Java daemon listens for TCP subscribers, peer traffic and dashboard requests. Run it on a trusted network. The classic dashboard and peer endpoints require network access controls before exposure beyond that network. The Python workbench binds to loopback.

## Java monitor in Docker

```bash
docker build -t pulse-monitor .
docker run --rm --name pulse-monitor \
  -p 127.0.0.1:8080:8080 -p 127.0.0.1:9000:9000 pulse-monitor
```

The image starts with `config.example.txt` installed as `/app/config.txt`. For custom monitoring, bind-mount your own configuration there. Set its `db_path` to a path in a mounted volume to retain telemetry across container restarts. The `PORT` environment variable controls the dashboard listener. The subscriber and peer ports are configured in the file.

## Python workbench

Run the benchmark and workbench from the repository root. To inspect container telemetry, point `--database` at the mounted SQLite database on the host. The workbench reads recent probe rows and opens SQLite in read-only mode. Serve the workbench through an authenticated reverse proxy if it must be accessible remotely.

## Public demo on Vercel

Import the Pulse repository into Vercel with the Root Directory set to the repository root. The checked-in `vercel.json` serves `lab/` and discovers the Python functions in `api/`. The functions load the bundled synthetic report, so the build needs no training step or environment variables.

After deploying, open the deployment URL shown on the latest Ready deployment. The root page should load the dashboard. Confirm that `/api/report` and `/api/replay?seed=300&tick=18` return JSON. Live telemetry stays local to the monitor.

Regenerate the bundled report with `python3 -m pulsebench.pipeline --output deploy/vercel` when benchmark inputs or the feature schema change. Commit the updated synthetic report with the code.
