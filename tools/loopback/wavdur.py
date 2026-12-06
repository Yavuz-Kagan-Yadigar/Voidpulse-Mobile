#!/usr/bin/env python3
"""Length of a WAV in seconds, or 0 when it cannot be read.

Its own file rather than an inline snippet so `run.sh` does not have to nest a
heredoc inside a heredoc, and so a truncated capture reports 0 instead of an
exception in the middle of a measurement run.
"""
import sys
import wave

try:
    with wave.open(sys.argv[1]) as w:
        print(round(w.getnframes() / w.getframerate(), 1))
except Exception:
    print(0)
