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

## Monitor remote services from the hosted workbench

Run the Java monitor on a server that can reach the endpoints you want to check. Configure its targets in `config.txt` and keep the monitor and collector running under your service manager. A collector reads the Java monitor's database in read-only mode and sends bounded snapshots over HTTPS.

1. Provision an Upstash Redis database. In Vercel, set `UPSTASH_REDIS_REST_URL` and `UPSTASH_REDIS_REST_TOKEN` from the database's REST credentials.
2. Set distinct, randomly generated `PULSE_VIEW_TOKEN` and `PULSE_INGEST_TOKEN` values. Generate each with `python3 -c 'import secrets; print(secrets.token_urlsafe(32))'`. Set `PULSE_COLLECTORS` to the comma-separated IDs you intend to use. The default ID is `primary`. Redeploy with these environment variables.
3. Supply only `PULSE_INGEST_TOKEN` to the collector's service environment. On the monitoring host, run the collector with your deployment origin and the path from the monitor's `db_path`:

   ```bash
   python3 -m pulsebench.collector --database /var/lib/pulse/pulse.db \
     --url https://your-project.vercel.app --id primary
   ```

   Add `--once` to verify a single upload. Use one collector process per configured ID.

4. Open **Monitor** on the deployed workbench and enter the viewer token. Search for an endpoint, filter by reachability or freshness, and select a row to see its latency and state changes.

The hosted workspace has one viewer credential and one ingest credential for the deployment. Redis stores the latest window of up to 48 probes per service, with up to 64 services per collector. Snapshots expire after 24 hours without an upload. A probe older than 60 seconds appears as stale, even if the collector can still upload. Fault Lab and Benchmarks remain available without a token and use synthetic inputs.

For a loopback-only monitor, start the Java writer with `java -jar pulse-server.jar config.txt`. In another terminal in the same directory, run `python3 -m pulsebench.server --config config.txt --port 0` and open the printed Local Collectors URL. The workbench uses the Java config's `db_path` and waits for the writer to initialize it. Pass `--database PATH` when opening an existing file directly.

## Hosted HTTPS monitoring

Hosted Checks runs HTTP probes from the deployment and stores the results in Redis. It works without Java, SQLite, or a collector. Use a public HTTPS health endpoint that you operate. The checker requires an IPv4 hostname, makes one GET request on port 443, expects HTTP 2xx, and records DNS, TLS, HTTP or timeout failures. It does not follow redirects.

1. Set `UPSTASH_REDIS_REST_URL` and `UPSTASH_REDIS_REST_TOKEN` in Vercel from your Upstash database. Use a dedicated database for the workspace.
2. Generate an operator token with `python3 -c 'import secrets; print(secrets.token_urlsafe(32))'`. Set it as `PULSE_MONITOR_TOKEN` in Vercel and redeploy. This token grants access to configure, run and remove checks in this deployment.
3. Open **Hosted checks**, enter the operator token, then select **Add an endpoint**. Enter a public HTTPS URL, such as your service's `/health` endpoint. Pulse immediately runs the first check and displays its response, latency, and history.

### Schedule checks with the browser closed

Set a second random token as `CRON_SECRET` in Vercel and redeploy. In the GitHub repository, set the Actions variable `PULSE_DEPLOYMENT_URL` to your production HTTPS origin and the Actions secret `PULSE_CRON_SECRET` to the exact same value as `CRON_SECRET`. The included **Run hosted HTTPS checks** workflow triggers the deployment every ten minutes on the default branch. You can also trigger it manually from the Actions tab to confirm setup. GitHub may delay scheduled jobs. If developing locally with a Python installation that lacks CA certificates, configure the Python trust store or point `SSL_CERT_FILE` at a trusted PEM bundle. Other schedulers can send a GET or POST to `/api/schedule` with `Authorization: Bearer <CRON_SECRET>`.

Each deployment supports one workspace, up to 12 HTTPS endpoints, and the most recent 96 results per endpoint. A check can run at most once per minute per endpoint. Results reflect the deployment region and record observed success across those samples.
