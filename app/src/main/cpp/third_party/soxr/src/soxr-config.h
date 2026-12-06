/* SoX Resampler Library      Copyright (c) 2007-16 robs@users.sourceforge.net
 * Licence for this file: LGPL v2.1                  See LICENCE for details. */

/* Hand-written in place of the CMake-generated header.
 *
 * VoidPulse builds only the constant-rate 32-bit engines: the player converts
 * one fixed rate to another, so the variable-rate engine is dead weight, and
 * the 64-bit engines are never selected for float32 I/O. Both the scalar and
 * the SIMD 32-bit paths are built so soxr can pick the SIMD one at runtime
 * where the CPU has it (NEON on ARM, SSE on x86). */

#if !defined soxr_config_included
#define soxr_config_included

#define AVCODEC_FOUND 0
#define AVUTIL_FOUND 0
#define WITH_PFFFT 0

#define HAVE_FENV_H 1
#define HAVE_STDBOOL_H 1
#define HAVE_STDINT_H 1
#define HAVE_LRINT 1
#define HAVE_BIGENDIAN 0

#define WITH_CR32 1
#define WITH_CR32S 1
#define WITH_CR64 0
#define WITH_CR64S 0
#define WITH_VR32 0

#define WITH_HI_PREC_CLOCK 0
#define WITH_FLOAT_STD_PREC_CLOCK 0
#define WITH_DEV_TRACE 0

#endif
