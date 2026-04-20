/**
 * Pulse Dashboard App
 * Polls the backend Java WebServer at /api/state and manages the UI DOM state.
 */

const API_ENDPOINT = '/api/state';
const POLL_INTERVAL_MS = 2000;

document.addEventListener('DOMContentLoaded', () => {
    // Start Polling Loop
    setInterval(fetchState, POLL_INTERVAL_MS);
    fetchState(); // Initial fetch
});

/**
 * Fetches the global mesh state from the Java WebServer ApiHandler
 */
async function fetchState() {
    try {
        const response = await fetch(API_ENDPOINT);
        if (!response.ok) throw new Error('Network response was not ok');
        const state = await response.json();
        
        updateGlobalMetrics(state);
        renderEndpoints(state.endpoints || []);
        renderNodes(state.nodes || []);
        renderAlerts(state.alerts || []);
        
        updateStatusIndicator(true);
    } catch (error) {
        console.warn("Failed to fetch Pulse State:", error);
        updateStatusIndicator(false);
    }
}

function updateStatusIndicator(isLive) {
    const dot = document.querySelector('.status-indicator .dot');
    const text = document.querySelector('.status-indicator .status-text');
    if (isLive) {
        dot.classList.add('active');
        text.textContent = 'Mesh Live';
    } else {
        dot.classList.remove('active');
        text.textContent = 'Mesh Disconnected';
    }
}

/**
 * Aggregates endpoint data to update the top summary statistics
 */
function updateGlobalMetrics(state) {
    const endpoints = state.endpoints || [];
    
    // Total Endpoints
    document.getElementById('active-endpoints').textContent = endpoints.length;
    document.getElementById('mesh-nodes').textContent = (state.nodes || []).length;
    
    // Compute Global Score
    if (endpoints.length === 0) {
        document.getElementById('global-score').textContent = '--';
        document.getElementById('global-trend').textContent = 'Awaiting data...';
        return;
    }

    let totalScore = 0;
    endpoints.forEach(ep => totalScore += ep.pulseScore);
    const avgScore = Math.round(totalScore / endpoints.length);
    
    const scoreEl = document.getElementById('global-score');
    scoreEl.textContent = avgScore;
    
    // Decorate Global Score color
    if (avgScore >= 80) scoreEl.style.color = 'var(--status-up)';
    else if (avgScore >= 50) scoreEl.style.color = 'var(--status-degraded)';
    else scoreEl.style.color = 'var(--status-down)';

    // Trend simply mapping the first endpoint for demonstration or 'Stable'
    document.getElementById('global-trend').textContent = 'Live Aggregation';
}

/**
 * Reconciles the DOM grid of Endpoint Cards
 */
function renderEndpoints(endpoints) {
    const container = document.getElementById('endpoints-container');
    const template = document.getElementById('endpoint-template');
    
    // Clear skeletons on first load, or just fully re-render for simplicity 
    // In a reactive framework we'd use a diff API, but for vanilla we innerHTML reset
    container.innerHTML = '';
    
    endpoints.forEach(ep => {
        const clone = template.content.cloneNode(true);
        
        clone.querySelector('.host-title').textContent = ep.host;
        clone.querySelector('.port-badge').textContent = `:${ep.port}`;
        
        const pill = clone.querySelector('.endpoint-status-pill');
        pill.textContent = ep.currentStatus;
        pill.className = `endpoint-status-pill status-${ep.currentStatus.toLowerCase()}`;
        
        clone.querySelector('.score-val').textContent = ep.pulseScore;
        clone.querySelector('.anomaly-val').textContent = ep.anomalyScore ? ep.anomalyScore.toFixed(3) : '0.000';
        clone.querySelector('.latency-val').textContent = ep.latencyMs >= 0 ? `${ep.latencyMs}ms` : 'ERR';
        
        // Build History Chart Mini-bars
        const chart = clone.querySelector('.history-bar-chart');
        const history = ep.history || [];
        
        // Ensure we always show empty bars if history is short to maintain layout
        const maxBars = 10;
        const displayHistory = history.slice(-maxBars);
        
        for (let i = 0; i < maxBars; i++) {
            const bar = document.createElement('div');
            bar.className = 'history-bar';
            
            if (i < displayHistory.length) {
                const res = displayHistory[i];
                if (!res.reachable) {
                    bar.classList.add('failed');
                } else {
                    // Height is inversely proportional to latency for "health", 
                    // or directly proportional? Usually smaller bar = faster.
                    // Normalize assuming 1000ms is max height
                    const h = Math.min(100, Math.max(10, (res.latencyMs / 1000) * 100));
                    bar.style.height = `${h}%`;
                }
            } else {
                bar.style.height = '0%'; // Empty
                bar.style.opacity = '0';
            }
            chart.appendChild(bar);
        }
        
        container.appendChild(clone);
    });
    
    if (endpoints.length === 0) {
        container.innerHTML = '<div style="color: var(--text-muted);">No monitored endpoints found...</div>';
    }
}

/**
 * Renders the latest System Alert Events
 */
function renderAlerts(alerts) {
    const container = document.getElementById('alerts-container');
    const badge = document.getElementById('alert-count');
    const template = document.getElementById('alert-template');
    
    badge.textContent = alerts.length;
    
    if (alerts.length === 0) {
        return; // Leave the "No Alerts" placeholder natively there
    }
    
    container.innerHTML = '';
    
    // Render top 10 most recent
    alerts.slice().reverse().slice(0, 10).forEach(alert => {
        const clone = template.content.cloneNode(true);
        const item = clone.querySelector('.alert-item');
        
        item.classList.add(alert.type); // color coding
        
        clone.querySelector('.alert-host').textContent = alert.host;
        
        // Format time
        const date = new Date(alert.timestamp);
        clone.querySelector('.alert-time').textContent = date.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit', second:'2-digit' });
        
        clone.querySelector('.alert-msg').textContent = alert.message;
        
        container.appendChild(clone);
    });
}

/**
 * Renders connected meshed nodes in the sidebar
 */
function renderNodes(nodes) {
    const container = document.getElementById('nodes-container');
    container.innerHTML = '';
    
    nodes.forEach(node => {
        const li = document.createElement('li');
        li.className = 'node-item';
        
        const dot = document.createElement('div');
        dot.className = 'node-indicator';
        
        const id = document.createElement('span');
        id.textContent = node.nodeId;
        
        const addr = document.createElement('span');
        addr.className = 'node-address';
        addr.textContent = `${node.host}:${node.port}`;
        
        li.appendChild(dot);
        li.appendChild(id);
        li.appendChild(addr);
        container.appendChild(li);
    });
    
    if (nodes.length === 0) {
        container.innerHTML = '<li class="node-item" style="opacity: 0.5;">No active mesh peers</li>';
    }
}
