#!/usr/bin/env python3
"""Compile and run a tiny program to check smallBinary at the baseline and floor."""

import argparse
import importlib.util
import json
import os
from pathlib import Path
import subprocess

spec = importlib.util.spec_from_file_location('bench', Path(__file__).with_name('run.py'))
bench = importlib.util.module_from_spec(spec)
spec.loader.exec_module(bench)
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('--versions', nargs='+', default=['2.5.0', '2.3.0'])
parser.add_argument('--output', type=Path, default=bench.HERE / 'option-probes.json')
options = parser.parse_args()
output = options.output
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
for version in options.versions:
    konan = Path.home() / '.kolt/toolchains/konanc' / version
    identity = subprocess.run([str(konan / 'bin/konanc'), '-version'], env=env,
                              capture_output=True, text=True)
    for variant in ['baseline', 'small']:
        artifact = work / f'{version}-{variant}'
        args = [str(konan / 'bin/konanc'), '-J--sun-misc-unsafe-memory-access=allow',
                '-J--enable-native-access=ALL-UNNAMED', '-Xkonan-data-dir=' + str(konan / 'data'),
                '-opt', '-target', 'linux_x64', str(source), '-o', str(artifact)]
        if variant == 'small':
            args.append('-Xbinary=smallBinary=true')
        compiled = subprocess.run(args, env=env, capture_output=True, text=True)
        row = dict(version=version, variant=variant, compile_exit=compiled.returncode,
                   compiler_identity=bench.display(identity.stdout + identity.stderr),
                   compiler_identity_exit=identity.returncode,
                   argv=[bench.display(arg) for arg in args],
                   stdout=bench.display(compiled.stdout), stderr=bench.display(compiled.stderr))
        if compiled.returncode == 0:
            ran = subprocess.run([str(artifact) + '.kexe'], capture_output=True, text=True)
            row.update(run_exit=ran.returncode, run_stdout=ran.stdout)
        rows.append(row)
        output.write_text(json.dumps(dict(before=before, rows=rows), indent=2) + '\n')
        if bench.foreign_builds(bench.processes(), os.getpid()):
            raise SystemExit('Foreign build appeared; stop and inspect partial probe results')
