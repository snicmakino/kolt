#!/usr/bin/env python3
"""Compile and run a tiny program to check smallBinary at the baseline and floor."""

import importlib.util
import json
import os
from pathlib import Path
import subprocess

spec = importlib.util.spec_from_file_location('bench', Path(__file__).with_name('run.py'))
bench = importlib.util.module_from_spec(spec)
spec.loader.exec_module(bench)
output = bench.HERE / 'option-probes.json'
if output.exists():
    raise SystemExit('Preserve the existing option probe; choose a fresh output file')
before = bench.checkpoint()
if before['bosun_exit'] or before['foreign_builds']:
    raise SystemExit('Foreign builds or unavailable bosun; do not probe now')
work = bench.WORK / 'option-probes'
work.mkdir(parents=True, exist_ok=True)
source = work / 'Main.kt'
source.write_text('fun main() { println("smallBinary probe") }\n')
env = dict(os.environ, JAVA_HOME=str(Path.home() / '.kolt/toolchains/jdk/25'))
rows = []
for version in ['2.5.0', '2.3.0']:
    konan = Path.home() / '.kolt/toolchains/konanc' / version
    for variant in ['baseline', 'small']:
        artifact = work / f'{version}-{variant}'
        args = [str(konan / 'bin/konanc'), '-J--sun-misc-unsafe-memory-access=allow',
                '-J--enable-native-access=ALL-UNNAMED', '-Xkonan-data-dir=' + str(konan / 'data'),
                '-opt', '-target', 'linux_x64', str(source), '-o', str(artifact)]
        if variant == 'small':
            args.append('-Xbinary=smallBinary=true')
        compiled = subprocess.run(args, env=env, capture_output=True, text=True)
        row = dict(version=version, variant=variant, compile_exit=compiled.returncode,
                   stdout=bench.display(compiled.stdout), stderr=bench.display(compiled.stderr))
        if compiled.returncode == 0:
            ran = subprocess.run([str(artifact) + '.kexe'], capture_output=True, text=True)
            row.update(run_exit=ran.returncode, run_stdout=ran.stdout)
        rows.append(row)
        output.write_text(json.dumps(dict(before=before, rows=rows), indent=2) + '\n')
        if bench.foreign_builds(bench.processes(), os.getpid()):
            raise SystemExit('Foreign build appeared; stop and inspect partial probe results')
