# Frozen acceptance probes

The [oracle guide](../README.md) gives the setup and the dependency map.
The fixed entry point is `../acceptance_baseline.py`. This directory contains
its detector and fill probes, their shared helpers, and the vendor ABI offset
map. The complete experiment notebook, exploratory scripts, intermediate data,
and Kotlin prototypes are preserved at the
[accepted research revision](https://github.com/ctqvva/JugglucoNG/tree/34a35f29fe611ad95df63e95e45eefacbcc71ba9/tools/caresens-oracle/research),
also available through tag `research/caresens-air-34a35f29f`.

`python3 tools/caresens-oracle/research/state_map.py` prints the layouts from
`air.hpp` without loading the vendor reference. The checked-in
[`state-offsets.txt`](state-offsets.txt) records the state, debug and output
layouts used by the importer and probes.
