#!/usr/bin/env python3
"""Fit the completeness classifier and conditional reranker on IncompleteTraining's numeric output."""
import argparse
import hashlib
from pathlib import Path

import numpy as np
from scipy.optimize import minimize
from scipy.special import expit, logsumexp

FORMAT = "PreludeIncomplete1"
BEAM = 16


def dataset(path):
    routes, labels, positions, beams = [], [], [], []
    with path.open(encoding="ascii") as rows:
        name, nr, nf = next(rows).rstrip().split("\t")
        if name != FORMAT or (int(nr), int(nf)) != (11, 20):
            raise ValueError("incompatible features, regenerate with IncompleteTraining")
        n, size = int(nr), int(nf) + 1
        for line in rows:
            values = np.fromstring(line, sep="\t")
            if len(values) < n + 2 or not np.isfinite(values).all():
                raise ValueError("invalid features")
            label, target = values[:2]
            group = values[2+n:].reshape(-1, size)
            if (label not in (0, 1) or len(group) > BEAM or target != int(target)
                    or not ((target == -1 and not len(group)) or 0 <= target < len(group))):
                raise ValueError("invalid group or target")
            labels.append(label)
            routes.append(values[2:2+n])
            if target >= 0:
                beam = np.zeros((BEAM, size))
                beam[:, 0] = -1.e6  # missing candidates have zero softmax probability
                beam[:len(group)] = group
                beams.append(beam)
                positions.append(int(target))
    if len(set(labels)) != 2 or not positions:
        raise ValueError("need positive and negative route labels and at least one complete beam")
    return np.array(routes), np.array(labels), np.array(beams), np.array(positions)


def fit(terms, fun):
    result = minimize(fun, np.zeros(terms), method="L-BFGS-B", jac=True,
                      options={"ftol": 1e-12, "maxiter": 300})
    if not result.success or not np.isfinite(result.x).all() or np.max(np.abs(result.x)) > 16:
        raise RuntimeError(result.message)
    return result.x


def classifier(x, y):
    # Most single syllables and typos were handled by the parser. Balance the
    # remaining ambiguous negatives against the many synthetic abbreviations.
    weights = np.where(y == 1, 1., y.sum() / (y == 0).sum())

    def objective(w):
        logit = x @ w
        loss = (weights * np.logaddexp(0, (1 - 2*y) * logit)).sum()
        grad = x.T @ ((expit(logit) - y) * weights)
        return loss + 5 * (w @ w), grad + 10 * w

    return fit(x.shape[1], objective)


def ranker(beam, positions):
    # Conditional softmax over each actual decoder beam. Preserve the old model
    # as a fixed offset. Unaligned and corrected alternatives cannot earn a bonus.
    ordinary = beam[:, :, 0]
    x = np.ascontiguousarray(beam[:, :, 1:])
    flat = x.reshape(-1, x.shape[-1])
    index = np.arange(len(positions)), positions
    # Give more weight to examples where the ordinary model should have won.
    weights = np.where(x[index][:, 0] == 0, 3.5, 1.)
    penalty = 200.

    def objective(w):
        scores = ordinary + (flat @ w).reshape(ordinary.shape)
        normalizer = logsumexp(scores, axis=1)
        loss = weights @ (normalizer - scores[index])
        probabilities = np.exp(scores - normalizer[:, None])
        probabilities[index] -= 1
        grad = flat.T @ (probabilities * weights[:, None]).ravel()
        return loss + .5 * penalty * (w @ w), grad + penalty * w

    return fit(x.shape[-1], objective)


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("features", type=Path)
    ap.add_argument("model", type=Path, help="write to a temporary path, compare before bundling")
    args = ap.parse_args()
    x, labels, beams, positions = dataset(args.features)
    result = [FORMAT]
    for name, terms in [("route", classifier(x, labels)), ("rank", ranker(beams, positions))]:
        result.append("\t".join([name] + [f"{term:.6f}" for term in terms]))
    data = ("\n".join(result) + "\n").encode("ascii")
    args.model.write_bytes(data)
    print("routed", len(x), "negative", int((labels == 0).sum()), "ranked", len(beams))
    print(len(data), "bytes", hashlib.sha256(data).hexdigest())


if __name__ == "__main__":
    main()
