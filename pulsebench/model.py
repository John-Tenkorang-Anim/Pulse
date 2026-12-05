"""Standard-library logistic regression and model artifact validation."""
from dataclasses import asdict, dataclass
from hashlib import sha256
from math import exp, isfinite
from statistics import mean, pstdev

from .data import FEATURES, HORIZON, VERSION, WINDOW

FEATURE_HASH = sha256(repr((VERSION, FEATURES, WINDOW, HORIZON)).encode()).hexdigest()


def sigmoid(value):
    if value >= 0:
        return 1 / (1 + exp(-value))
    exponential = exp(value)
    return exponential / (1 + exponential)


@dataclass(frozen=True)
class Logistic:
    centers: tuple[float, ...]
    scales: tuple[float, ...]
    weights: tuple[float, ...]
    bias: float

    def terms(self, values):
        return [weight * (value - center) / scale
                for value, center, scale, weight in zip(values, self.centers, self.scales, self.weights)]

    def logit(self, values):
        return self.bias + sum(self.terms(values))

    def probability(self, values):
        return sigmoid(self.logit(values))


def fit(rows, epochs=36):
    inputs, labels = zip(*rows)
    columns = list(zip(*inputs))
    centers = tuple(map(mean, columns))
    scales = tuple(pstdev(column) or 1 for column in columns)
    normalized = [tuple((v - c) / s for v, c, s in zip(row, centers, scales)) for row in inputs]
    prevalence = mean(labels)
    if not 0 < prevalence < 1:
        raise ValueError("training requires both labels")
    from math import log
    bias = log(prevalence / (1 - prevalence))
    weights = [0.0] * len(centers)
    for _ in range(epochs):
        gradients = [0.0] * len(weights)
        intercept = 0.0
        for row, label in zip(normalized, labels):
            error = sigmoid(bias + sum(w * x for w, x in zip(weights, row))) - label
            intercept += error
            for index, value in enumerate(row):
                gradients[index] += error * value
        bias -= 0.9 * intercept / len(labels)
        weights = [w - 0.9 * (gradient / len(labels) + 0.002 * w)
                   for w, gradient in zip(weights, gradients)]
    return Logistic(centers, scales, tuple(weights), bias)


def pack(forecaster, calibrator):
    return {"feature_hash": FEATURE_HASH, "forecaster": asdict(forecaster),
            "calibrator": asdict(calibrator)}


def unpack(artifact):
    if artifact["feature_hash"] != FEATURE_HASH:
        raise ValueError("model feature schema mismatch")
    models = []
    for key, dimension in (("forecaster", len(FEATURES)), ("calibrator", 1)):
        model = Logistic(**artifact[key])
        if (any(len(vector) != dimension or not all(map(isfinite, vector))
                for vector in (model.centers, model.scales, model.weights))
                or min(model.scales) <= 0 or not isfinite(model.bias)):
            raise ValueError(f"invalid {key} parameters")
        models.append(model)
    return tuple(models)
