#!/usr/bin/env python3
# Added for Resume Terminal, 2026-09-30 to 2026-10-01.
# SPDX-License-Identifier: GPL-3.0-or-later
"""Compatibility entry for the isolated single-device persistence regression."""
import os
from pathlib import Path
import sys

script = Path(__file__).resolve().parent.parent / "scripts/test-single-device.py"
os.execv(sys.executable, [sys.executable, str(script), *sys.argv[1:]])
