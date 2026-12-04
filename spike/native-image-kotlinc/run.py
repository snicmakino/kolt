#!/usr/bin/env python3
import hashlib
import json
import os
import platform
import re
import shutil
import statistics
import subprocess
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
BUILD = HERE / 'build'
WORK = BUILD / 'work'
RESULTS = HERE / 'results.json'
JAVA_HOME = os.environ.get('JAVA_HOME')
if not JAVA_HOME or not (Path(JAVA_HOME) / 'bin/java').is_file():
    print('Set JAVA_HOME to a JDK 25 installation')
    exit(1)
ENV = {k: v for k, v in os.environ.items() if k not in (
    'JAVA_OPTS', 'JAVA_TOOL_OPTIONS', '_JAVA_OPTIONS', 'JDK_JAVA_OPTIONS',
    'KOTLIN_RUNNER', 'KOTLIN_COMPILER', 'CLASSPATH',
)}
ENV.update(NO_COLOR='1', LC_ALL='C.UTF-8')
COMPILERS = {
    'jvm': BUILD / 'kotlinc/bin/kotlinc',
    'image': BUILD / 'kotlin-compiler-graalvm-native-image-linux-x86_64-2.5.0/bin/kotlinc-native-image.sh',
}
JARS = [BUILD / f'kotlinx-serialization-{kind}-jvm-1.7.3.jar' for kind in ('core', 'json')]
STDLIB = BUILD / 'kotlinc/lib/kotlin-stdlib.jar'
PLUGIN = BUILD / 'serialization-plugin.jar'
REPLACEMENTS = [(str(HERE.parent.parent), '<repo>'), (JAVA_HOME, '<jdk>')]


def clean(text):
    for original, replacement in REPLACEMENTS:
        text = text.replace(original, replacement)
    return text


def execute(argv):
    start = time.perf_counter_ns()
    process = subprocess.run([str(a) for a in argv], cwd=WORK, env=ENV,
                             capture_output=True, text=True)
    return process, round((time.perf_counter_ns() - start) / 1e9, 6)


def argv_for(name, with_plugin=True):
    sources = sorted((WORK / name).glob('**/*.kt'))
    args = []
    if name == 'serialization':
        args += ['-cp', ':'.join(str(p) for p in [*JARS, STDLIB])]
    args += [str(p) for p in sources]
    args += ['-jvm-target', '25']
    if name == 'serialization' and with_plugin:
        args += ['-Xplugin=' + str(PLUGIN)]
    args += ['-module-name', name, '-d', str(WORK / 'classes')]
    return args


def compile_one(name, variant, with_plugin=True):
    shutil.rmtree(WORK / 'classes', ignore_errors=True)
    args = argv_for(name, with_plugin)
    process, seconds = execute([COMPILERS[variant], *args])
    result = dict(seconds=seconds, exit_code=process.returncode,
                  stdout=clean(process.stdout), stderr=clean(process.stderr))
    if process.returncode == 0:
        main_class = 'SerializationKt' if name == 'serialization' else 'bench.MainKt'
        runtime_cp = ':'.join(str(p) for p in [WORK / 'classes', STDLIB, *JARS])
        if name in ('small', 'medium', 'serialization'):
            runtime, _ = execute([Path(JAVA_HOME) / 'bin/java', '-cp', runtime_cp, main_class])
            result['runtime'] = dict(exit_code=runtime.returncode,
                                     stdout=clean(runtime.stdout), stderr=clean(runtime.stderr))
    return result, (process.stdout, process.stderr)


def load_snapshot():
    uptime = subprocess.run(['uptime'], capture_output=True, text=True).stdout.strip()
    # Keep only uptime's load numbers, never host names or process listings (#566).
    load = re.search(r'load average[s]?:\s*(.*)', uptime)
    return dict(load_average=load[1] if load else 'unavailable',
                other_builds_seen=os.environ.get('OTHER_BUILDS_SEEN', 'yes'),
                shared_host=True)


WORK.mkdir(parents=True, exist_ok=True)
for name, size in [('small', 1), ('medium', 25)]:
    target = WORK / name
    shutil.rmtree(target, ignore_errors=True)
    shutil.copytree(HERE.parent / f'bench-scaling/fixtures/2.5.0/jvm-{size}/src', target)
for name, source in [('serialization', 'Serialization.kt'), ('error', 'Error.kt'), ('warning', 'Warning.kt')]:
    target = WORK / name
    target.mkdir(exist_ok=True)
    shutil.copyfile(HERE / 'sources' / source, target / source)

java, _ = execute([Path(JAVA_HOME) / 'bin/java', '-version'])
result = dict(date=time.strftime('%Y-%m-%d'), platform=platform.system(),
              architecture=platform.machine(), kernel=platform.release(),
              logical_cpus=os.cpu_count(), jdk=clean(java.stderr),
              rounds=10, cold='fresh process; no daemon; OS page cache retained',
              versions={}, hashes={}, argv={}, probes={}, series={})
for path in [STDLIB, PLUGIN, *JARS, *BUILD.glob('*.zip'), *BUILD.glob('kotlin-*.tar.gz')]:
    result['hashes'][path.name] = hashlib.sha256(path.read_bytes()).hexdigest()
for variant, executable in COMPILERS.items():
    version, _ = execute([executable, '-version'])
    result['versions'][variant] = clean(version.stdout + version.stderr)
for name in ('small', 'medium', 'serialization', 'error', 'warning'):
    result['argv'][name] = [clean(a) for a in argv_for(name)]
    raw = {}
    result['probes'][name] = {}
    for variant in COMPILERS:
        probe, raw[variant] = compile_one(name, variant)
        result['probes'][name][variant] = probe
    result['probes'][name]['exact_diagnostic_match_before_redaction'] = raw['jvm'] == raw['image']
    RESULTS.write_text(json.dumps(result, indent=2) + '\n')
    print('Probe:', name, {v: result['probes'][name][v]['exit_code'] for v in COMPILERS},
          'diagnostics equal:', raw['jvm'] == raw['image'], flush=True)
for variant in COMPILERS:
    probe, _ = compile_one('serialization', variant, with_plugin=False)
    result['probes']['serialization_without_plugin_' + variant] = probe
for name in ('small', 'medium', 'serialization'):
    series = dict(before=load_snapshot(), samples=[])
    result['series'][name] = series
    for round_number in range(1, 11):
        order = ['jvm', 'image'] if round_number % 2 else ['image', 'jvm']
        for variant in order:
            sample, _ = compile_one(name, variant)
            sample.update(round=round_number, variant=variant)
            series['samples'].append(sample)
            RESULTS.write_text(json.dumps(result, indent=2) + '\n')
            print(name, round_number, variant, sample['seconds'], sample['exit_code'], flush=True)
    series['after'] = load_snapshot()
    series['summary'] = {}
    for variant in COMPILERS:
        samples = [s for s in series['samples'] if s['variant'] == variant]
        successful = all(s['exit_code'] == 0 and s.get('runtime', {}).get('exit_code') == 0
                         for s in samples)
        times = [s['seconds'] for s in samples]
        series['summary'][variant] = dict(successful=successful, median=statistics.median(times),
                                         min=min(times), max=max(times), raw=times)
    jvm, image = (series['summary'][v] for v in COMPILERS)
    series['image_faster_outside_spread'] = (jvm['successful'] and image['successful']
                                            and image['max'] < jvm['min'])
    RESULTS.write_text(json.dumps(result, indent=2) + '\n')
