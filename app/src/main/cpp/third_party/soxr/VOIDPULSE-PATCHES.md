# Local changes to libsoxr 0.1.3

Upstream: https://sourceforge.net/projects/soxr/ — `soxr-0.1.3-Source.tar.xz`.

Only the files the constant-rate 32-bit engines need are vendored; the rest of
the distribution (tests, examples, LSR bindings, the variable-rate engine and
the 64-bit engines) is not copied.

## `src/soxr-config.h` — new file

Upstream generates this from `soxr-config.h.in` through its own CMake, which
also builds a coefficient generator that has to *run* on the build machine.
Cross-compiling cannot do that, so the header is written by hand. Which engines
it enables, and why, is documented in the file itself.

## `src/pffft.c` — one line

The SIMD dispatch tests `defined(__arm__)`, which is false on arm64-v8a.
Without a match pffft fell back to scalar and left `INTERLEAVE2`/`UNINTERLEAVE2`
undefined, so `util-simd.c` failed to compile for that ABI. The condition now
also accepts `__aarch64__`; the NEON intrinsics in that block are all valid
there unchanged.
