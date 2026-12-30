#!/usr/bin/env python3
"""Language share by code bytes.

Method: sum of file sizes for .kt under app/src/main plus .rs under rust/
(excluding target/). Share = rust / (kotlin + rust). XML resources, tests,
and generated code are excluded; this matches how the 5% first target was
set (9.22 MB Kotlin in app/src/main at 0cab836b, 0 Rust).
"""
import os
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))


def total(base, ext, skip=()):
    size = files = 0
    for dirpath, dirnames, filenames in os.walk(base):
        dirnames[:] = [d for d in dirnames if d not in skip]
        for name in filenames:
            if name.endswith(ext):
                size += os.path.getsize(os.path.join(dirpath, name))
                files += 1
    return size, files


kt, kt_files = total(os.path.join(ROOT, "app/src/main"), ".kt")
rs, rs_files = total(os.path.join(ROOT, "rust"), ".rs", skip=("target",))
share = 100.0 * rs / (kt + rs) if kt + rs else 0.0
print(f"Kotlin: {kt} bytes in {kt_files} files (app/src/main/**/*.kt)")
print(f"Rust:   {rs} bytes in {rs_files} files (rust/**/*.rs, excl. target/)")
print(f"Rust share: {share:.3f}%")
sys.exit(0)
