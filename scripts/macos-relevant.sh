#!/usr/bin/env bash
# Reads changed paths, one per line, and prints `true` when any of them can
# affect the macOS job (#612). The list names what cannot; anything else,
# including paths added later, counts as relevant.
set -euo pipefail

irrelevant='^(docs/|\.kiro/|spike/|src/(linux|mingw)(Main|Test)/|test/fixtures/(mingw-cinterop|windows-[^/]+)/)'
irrelevant+='|\.md$|\.ps1$'
irrelevant+='|^\.github/workflows/(self-host-smoke|release|windows-dist)\.yml$'
irrelevant+='|^scripts/assemble-windows-dist\.sh$'

relevant=$(grep -vE "$irrelevant" | grep -v '^$' || true)
if [ -n "$relevant" ]; then echo true; else echo false; fi
