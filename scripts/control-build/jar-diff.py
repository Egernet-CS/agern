#!/usr/bin/env python3
"""Lists what differs between two jars: python3 -I jar-diff.py CI_JAR CONTROL_JAR

Both files are only read, never unpacked; names are printed without control characters.
"""
import hashlib
import sys
import zipfile

MAX_LISTED = 40
MAX_SIZE = 512 << 20


def digest(jar, info):
    h = hashlib.sha256()
    left = MAX_SIZE
    with jar.open(info) as f:
        while chunk := f.read(1 << 20):
            left -= len(chunk)
            if left < 0:
                return "too large"
            h.update(chunk)
    return h.hexdigest()


def entries(path):
    """name (with '#2' for a second entry of that name) -> (contents, everything else about it)"""
    found = {}
    with zipfile.ZipFile(path) as jar:
        for i in jar.infolist():
            name, n = i.filename, 1
            while name in found:
                n += 1
                name = f"{i.filename} #{n}"
            try:
                contents = digest(jar, i)
            except Exception as e:  # a damaged entry differs from an intact one
                contents = f"unreadable: {e}"
            found[name] = (contents, (i.date_time, i.external_attr, i.compress_type, i.extra, i.comment, i.flag_bits))
    return found


def main(ci_path, control_path):
    try:
        ci = entries(ci_path)
    except Exception as e:
        print(f"  the release's agern.jar cannot be read as a jar: {ascii(str(e))}")
        return
    control = entries(control_path)
    lines = [f"only in the release:       {ascii(n)}" for n in ci if n not in control]
    lines += [f"missing from the release:  {ascii(n)}" for n in control if n not in ci]
    both = [n for n in ci if n in control]
    lines += [f"other contents:            {ascii(n)}" for n in both if ci[n][0] != control[n][0]]
    lines += [f"other time, mode or flags: {ascii(n)}" for n in both if ci[n][0] == control[n][0] and ci[n][1] != control[n][1]]
    if not lines:
        lines = ["the entries are the same; their order, or bytes between or after them, differ"]
    for line in lines[:MAX_LISTED]:
        print("  " + line)
    if len(lines) > MAX_LISTED:
        print(f"  ... and {len(lines) - MAX_LISTED} more")


main(*sys.argv[1:])
