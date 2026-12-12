# Sibionics V3 Unicorn oracle

Executes functions from the vendor `libcxm_protocol.so` (arm64) under
[Unicorn](https://www.unicorn-engine.org/) so protocol behaviour can be
verified against the real vendor code instead of only static analysis.
This is how the vectors in `docs/sibionics-gs1pro-protocol.md`,
`tools/sibionics-gs1pro-v3-reference.py` and the Kotlin
`SibionicsV3ProtocolTest` were produced/checked.

The vendor binary is **not** in this repository (proprietary). Supply its
path on the command line.

## Requirements

- Python 3 with `unicorn` and `lief` (`pip install unicorn lief`)
- `objdump` on `PATH` (LLVM or GNU binutils) — used once per library to
  map PLT stub addresses to symbol names; the disassembly is cached in
  the system temp dir keyed by the library's SHA-256.

## Usage

```sh
python3 tools/sibionics-v3-oracle/regenerate_vectors.py \
    /path/to/lib/arm64-v8a/libcxm_protocol.so
```

Exits non-zero if any emulated result disagrees with the expected vector.
Expect a few `[ctor]` / `[imp-missing]` log lines on stderr/stdout from
the harness while it initialises the library constructors.

## How it works

`sibionics_v3_oracle.Emu`:

- maps the ELF LOAD segments at VA 0 and applies RELATIVE /
  defined-symbol relocations; undefined-symbol GOT and data slots are
  pointed at their PLT stubs;
- intercepts calls to imported libc/liblog functions with Python
  implementations (memcpy/memset/strlen family, malloc bump allocator,
  and the printf family with real AArch64 `va_list` decoding — needed
  because the bundled cJSON formats numbers through `__vsprintf_chk`);
- internal functions (including the vendor AES/OFB code) execute for
  real; `.init_array` constructors are run first, as the Android linker
  would.

Extend `regenerate_vectors.py` with new probes (builder calls,
`sdk_spilt_data` inputs) when reversing further vendor libraries;
keep expected values in the script so regressions are obvious.
