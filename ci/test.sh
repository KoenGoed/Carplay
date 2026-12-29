#!/usr/bin/env bash
# Controleert of Golf gewone zinnen goed begrijpt. Een fout houdt de update tegen.
cd "$(dirname "$0")/.."
gradle testDebugUnitTest --no-daemon > test.log 2>&1 && { echo "Alle spraaktests goed"; exit 0; }
grep -E "^e: " test.log | head -20 | while IFS= read -r l; do echo "::error::$l"; done
python3 ci/testfouten.py
exit 1
