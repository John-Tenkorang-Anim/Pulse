const API_ENDPOINT = '/api/state';

// DOM Elements
const domEndpointsTable = document.querySelector('#endpoints-table tbody');
const domNodesTable = document.querySelector('#nodes-table tbody');
const domAlertsList = document.getElementById('alerts-list');
const domTotalEndpoints = document.getElementById('total-endpoints');
const domTotalProbes = document.getElementById('total-probes');
const domTotalAlerts = document.getElementById('total-alerts');
const domNavNodes = document.getElementById('nav-nodes');
const domNavTime = document.getElementById('nav-time');

// Update Clock
setInterval(() => {
    const now = new Date();
    domNavTime.textContent = now.toTimeString().split(' ')[0];
}, 1000);

// Colors and Icons mapping (Synced with Backend ANSI logic)
function getStatusColorClass(status) {
    if (['UP', 'CONNECTED', 'HEALTHY'].includes(status)) return 'status-green';
    if (['DEGRADED'].includes(status)) return 'status-yellow';
    if (['CRITICAL', 'DOWN'].includes(status)) return 'status-red';
    if (['LOST', 'SPLIT_BRAIN', 'ANOMALY'].includes(status)) return 'status-magenta';
    return 'status-dim';
}

function buildBar(score, length = 5) {
    const filled = Math.round((score / 100) * length);
    let bar = '';
    for (let i = 0; i < length; i++) {
        bar += (i < filled) ? '█' : '░';
    }
    return bar;
}

function buildSparkline(history) {
    const blocks = [' ', '▂', '▃', '▄', '▅', '▆', '▇', '█'];
    let spark = '';
    
    // Process up to last 10, align right if less
    const padded = [...history].reverse();
    for (let i = 0; i < 10; i++) {
        if (i < padded.length) {
            const probe = padded[i];
            if (!probe.reachable) {
                spark += '<span class="status-red">x</span>';
            } else {
                let lvl = Math.min(7, Math.floor(probe.latencyMs / 10));
                // simple scaling
                spark += `<span class="status-green">${blocks[lvl] || '█'}</span>`;
            }
        } else {
            spark += `<span class="opacity-dim"> </span>`;
        }
    }
    // Need to reverse back to show left-to-right chronological
    return spark;
}

async function fetchState() {
    try {
        const response = await fetch(API_ENDPOINT);
        if (!response.ok) throw new Error('API down');
        const state = await response.json();
        render(state);
    } catch (err) {
        console.error("Pulse API fetch failed", err);
        domNavNodes.textContent = "API OFFLINE";
        domNavNodes.className = "tag status-red";
    }
}

function render(state) {
    const { endpoints, nodes, alerts } = state;

    // ----- Metrics
    let totalProbes = 0;
    endpoints.forEach(e => totalProbes += e.totalProbes);

    domTotalEndpoints.textContent = endpoints.length;
    domTotalProbes.textContent = totalProbes;
    domTotalAlerts.textContent = alerts.length;
    domNavNodes.textContent = `${1 + nodes.length} Node(s)`; // 1 self + peers
    domNavNodes.className = "tag";

    // ----- Endpoints Table
    domEndpointsTable.innerHTML = '';
    endpoints.forEach(ep => {
        const statusClass = getStatusColorClass(ep.status);
        const uptime = ep.totalProbes > 0 
            ? ((ep.successfulProbes / ep.totalProbes) * 100).toFixed(1) 
            : '0.0';
        
        let anomalyTxt = ep.anomalyScore < 0.01 ? "training" : ep.anomalyScore.toFixed(3);
        let anomalyClass = ep.anomalyScore > 0.70 ? 'status-magenta' : 'status-dim';

        const tr = document.createElement('tr');
        tr.innerHTML = `
            <td>${ep.host}:${ep.port}</td>
            <td class="${statusClass}">● ${ep.status}</td>
            <td>
                <span class="${statusClass}">${buildBar(100 - ep.latencyMs, 10)}</span> 
                ${ep.latencyMs >= 0 ? ep.latencyMs + 'ms' : '---'}
            </td>
            <td>${buildSparkline(ep.history)}</td>
            <td>${uptime}%</td>
            <td>${buildBar(ep.score, 5)}</td>
            <td class="${anomalyClass}">${anomalyTxt}</td>
            <td class="status-dim">→</td>
            <td class="status-dim">●</td>
        `;
        domEndpointsTable.appendChild(tr);
    });

    // ----- Nodes Table
    domNodesTable.innerHTML = '';
    if (nodes.length === 0) {
        domNodesTable.innerHTML = `<tr><td colspan="4" class="status-dim">Standalone mode — no peers configured.</td></tr>`;
    } else {
        nodes.forEach(n => {
            const statusClass = getStatusColorClass(n.status);
            const tr = document.createElement('tr');
            tr.innerHTML = `
                <td>${n.nodeId}</td>
                <td class="${statusClass}">● ${n.status}</td>
                <td class="status-dim">${n.lastHeartbeat}</td>
                <td>${n.rttMs >= 0 ? n.rttMs + 'ms' : '---'}</td>
            `;
            domNodesTable.appendChild(tr);
        });
    }

    // ----- Alerts List
    domAlertsList.innerHTML = '';
    if (alerts.length === 0) {
        domAlertsList.innerHTML = `<p class="status-dim">No alerts yet.</p>`;
    } else {
        alerts.slice().reverse().forEach(a => {
            const el = document.createElement('div');
            el.className = `alert-item type-${a.type.replace(/\s+/g, '_')}`;
            el.innerHTML = `
                <div class="alert-time">${new Date(a.ts).toLocaleTimeString()}</div>
                <div class="alert-desc">
                    <span class="alert-host">${a.host}</span> — ${a.message}
                </div>
                <div><strong>${a.type}</strong></div>
            `;
            domAlertsList.appendChild(el);
        });
    }
}

// Start Polling Loop
fetchState();
setInterval(fetchState, 1000);
