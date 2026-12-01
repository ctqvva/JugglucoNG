# Factory parameters and detector configuration

The transmitter's packed little-endian device block is 446 bytes. The Kotlin
engine reads `slope100`, `vref` and `eapp` at offsets 5, 434 and 438. The
reference's comparison bounds are inclusive. Its ordered comparisons leave
NaN outside the out-of-range rejection path. The lot boundary is `eapp < 0.075`.

The archived survey changed 89 device field elements in isolation, with
212 distinct perturbations applied to nine synthetic cases. The emitted
traces of exercised bits 1, 2, 4, 16, 32 and 64 stayed the same. This bounds
the observed configuration sensitivity for the tested values and reference
binary. Field interactions, other factory blocks, and the unobserved bits 8
and 128 still lack coverage.
[Full survey and controls](https://github.com/ctqvva/JugglucoNG/blob/34a35f29fe611ad95df63e95e45eefacbcc71ba9/docs/caresens-air-handoff/device-parameters.md)
