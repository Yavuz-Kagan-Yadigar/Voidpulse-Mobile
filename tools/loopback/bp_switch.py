#!/usr/bin/env python3
"""Read one boolean out of the app's DataStore file on stdin.

The audit's verdicts only mean something when the switch under test is on, and
a run with it off looks like a clean sheet: every row takes Media3's AudioTrack
path, no bit-perfect stream is ever opened, and the table has nothing to
compare the hardware against. So the state is read from the preferences file
rather than assumed.
"""
import sys


def varint(b, i):
    shift = result = 0
    while True:
        x = b[i]
        i += 1
        result |= (x & 0x7F) << shift
        shift += 7
        if not x & 0x80:
            return result, i


def fields(b):
    i = 0
    while i < len(b):
        key, i = varint(b, i)
        num, wire = key >> 3, key & 7
        if wire == 2:
            n, i = varint(b, i)
            yield num, b[i:i + n]
            i += n
        elif wire == 0:
            v, i = varint(b, i)
            yield num, v
        elif wire == 5:
            yield num, b[i:i + 4]
            i += 4
        elif wire == 1:
            yield num, b[i:i + 8]
            i += 8
        else:
            return


def main():
    want = sys.argv[1] if len(sys.argv) > 1 else "bit_perfect_output"
    data = sys.stdin.buffer.read()
    for num, entry in fields(data):
        if num != 1 or not isinstance(entry, bytes):
            continue
        key = value = None
        for sub, val in fields(entry):
            if sub == 1 and isinstance(val, bytes):
                key = val.decode("utf8", "replace")
            elif sub == 2 and isinstance(val, bytes):
                value = val
        if key == want and value is not None:
            for vnum, vval in fields(value):
                if vnum == 1:  # the proto's `boolean` field
                    print("on" if vval else "off")
                    return
    print("unknown")


if __name__ == "__main__":
    main()
