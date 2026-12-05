"""Past-only anomaly evidence and graph-based root-cause ranking."""
from statistics import median


def reference_latencies(series, tick):
    return [value for value in series[max(0, tick - 16):tick] if value is not None]


def anomaly(series, tick):
    reference = reference_latencies(series, tick)
    if len(reference) < 8:
        return 0.0
    value = series[tick]
    if value is None:
        return 12.0
    baseline = median(reference)
    mad = median(abs(sample - baseline) for sample in reference)
    return round(min(12, max(0, (value - baseline) / max(5, 1.4826 * mad))), 3)


def rank(graph, evidence):
    """Propagate upstream evidence toward dependencies with a damped random walk."""
    scores = dict(evidence)
    for _ in range(16):
        updated = {service: 0.45 * score for service, score in evidence.items()}
        for caller, dependencies in graph.items():
            for service in dependencies or (caller,):
                updated[service] += 0.55 * scores[caller] / max(1, len(dependencies))
        scores = updated
    return sorted(scores, key=lambda service: (-scores[service], service))
