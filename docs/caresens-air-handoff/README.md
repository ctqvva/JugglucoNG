# CareSens Air technical guide

Use the [calculation specification](../caresens-air-open-calibration.md) for
the pipeline and recovered rules, [state format 11](state-format.md) for
checkpoint compatibility, and the [acceptance report](acceptance-audit.md)
for the frozen test corpus and latest verification. The
[oracle guide](../../tools/caresens-oracle/README.md) gives exact setup and
commands. The [black-box methodology](black-box-methodology.md) distills the
experiments into a reusable workflow.

The full accepted research tree, including historical documentation, probe
notebooks, prototype Kotlin and datasets, is preserved at tag
`research/caresens-air-34a35f29f`. [Archive](https://github.com/ctqvva/JugglucoNG/tree/34a35f29fe611ad95df63e95e45eefacbcc71ba9)

## Offline acceptance scope

Keep the established seeds, fixture specs, run counts, matching rules and
reference digest in `caresens-air-format11-v1`. Current coverage is limited to
the measured outputs and tested state transitions of the pinned reference.
New investigation requires a concrete discrepancy, captured physical-sensor
evidence or a new request. The vendor library is the frozen reference for
those checks. See the [managed collector report](../caresens-air-experimental.md)
for production integration and migration.
