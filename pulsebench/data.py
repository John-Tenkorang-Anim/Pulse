"""Reproducible simulated incidents and point-in-time forecast examples."""
from dataclasses import dataclass
from random import Random
from statistics import mean

VERSION = "0.1"
WINDOW = 8
HORIZON = 5
DURATION = 64
FEATURES = ("latency_mean", "latency_delta", "latency_jitter", "loss_rate", "last_latency")
SPLITS = {"train": range(0, 180), "calibration": range(180, 240),
          "policy": range(240, 300), "test": range(300, 400)}
GRAPHS = (
    {"gateway": ("auth", "search"), "auth": ("cache",), "search": ("db",),
     "cache": (), "db": ()},
    {"gateway": ("search",), "search": ("auth", "cache"), "auth": ("db",),
     "cache": (), "db": ()},
)


@dataclass(frozen=True)
class Scenario:
    id: int
    graph: dict[str, tuple[str, ...]]
    telemetry: dict[str, tuple[float | None, ...]]
    root: str | None
    onset: int
    failure: int
    recovery: int


@dataclass(frozen=True)
class Fault:
    service: str
    pattern: str
    severity: int


def simulate(seed: int, fault: Fault | None = None) -> Scenario:
    rng = Random(seed)
    graph = GRAPHS[int(seed >= SPLITS["test"].start)]
    root = rng.choice(tuple(graph)[1:]) if rng.random() < 0.75 else None
    onset = rng.randrange(21, 36)
    failure = onset + rng.randrange(5, 13)
    recovery = failure + rng.randrange(5, 10)
    abrupt = rng.random() < 0.25
    transient = rng.randrange(10, 52)
    if fault:
        root = fault.service
        abrupt = fault.pattern == "abrupt"
        onset = 20
        failure = onset + (1 if abrupt else 10)
        recovery = failure + 6 + fault.severity // 10

    def distance(service):
        if service == root:
            return 0
        return 1 + min(map(distance, graph[service]), default=99)

    telemetry = {}
    for service in graph:
        hops = distance(service)
        baseline = rng.uniform(18, 90)
        amplitude = rng.uniform(28, 115)
        if fault:
            amplitude *= fault.severity / 50
        samples = []
        for tick in range(DURATION):
            latency = max(1, rng.gauss(baseline, 5))
            if transient <= tick < transient + 3:
                latency += rng.uniform(10, 50)
            start = onset + 2 * hops
            down = failure + hops
            if start <= tick < recovery and (not abrupt or tick >= down):
                latency += amplitude * min(1, (tick - start + 1) / (failure - onset))
            if down <= tick < recovery:
                latency = None
            samples.append(latency)
        telemetry[service] = tuple(samples)
    return Scenario(seed, graph, telemetry, root, onset, failure, recovery)


def features(history):
    """Compute features from a window ending at the prediction timestamp."""
    if len(history) != WINDOW:
        raise ValueError(f"expected {WINDOW} observations")
    ok = [value for value in history if value is not None]
    middle = WINDOW // 2
    early = [value for value in history[:middle] if value is not None]
    late = [value for value in history[middle:] if value is not None]
    return (
        mean(ok) if ok else 0,
        mean(late) - mean(early) if early and late else 0,
        mean(abs(a - b) for a, b in zip(ok, ok[1:])) if len(ok) > 1 else 0,
        1 - len(ok) / WINDOW,
        history[-1] if history[-1] is not None else 0,
    )


def examples(scenario):
    for service, series in scenario.telemetry.items():
        for tick in range(WINDOW - 1, len(series) - HORIZON):
            if series[tick] is not None:
                future = series[tick + 1:tick + HORIZON + 1]
                yield service, tick, features(series[tick - WINDOW + 1:tick + 1]), int(None in future)
