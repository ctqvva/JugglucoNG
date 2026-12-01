"""Deterministic case selection shared by the frozen detector probes."""
import itertools
import random

from sc import np
import differential as df


def first(mask):
    indices = np.flatnonzero(mask)
    return int(indices[0]) if len(indices) else None


def sweep_cases(seed, takeover):
    rng = random.Random(seed)
    for index in itertools.count():
        spec = df.random_spec(rng)
        start = rng.randrange(2, spec['readings'] - 10) if takeover else None
        yield f'sweep {seed} run {index} (takeover {start})', spec, start


def sweep_case(seed, index, takeover):
    _, spec, start = next(itertools.islice(sweep_cases(seed, takeover), index, None))
    return spec, start
