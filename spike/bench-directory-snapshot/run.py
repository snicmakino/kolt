#!/usr/bin/env python3
import argparse
import hashlib
import json
import os
from pathlib import Path
import socket
import statistics
import struct
import subprocess
import tempfile
import threading
import time


def exchange(address, message):
    with socket.socket(socket.AF_UNIX) as connection:
        connection.settimeout(120)
        connection.connect(str(address))
        payload = json.dumps(message).encode()
        connection.sendall(struct.pack('>I', len(payload)) + payload)
        if message['type'] == 'Shutdown':
            return
        def read(size):
            data = b''
            while len(data) < size:
                chunk = connection.recv(size - len(data))
                assert chunk, 'daemon closed before reply'
                data += chunk
            return data
        reply = json.loads(read(struct.unpack('>I', read(4))[0]))
        assert reply['type'] == 'CompileResult' and reply['exitCode'] == 0, 'compile failed'


def output_state(project):
    return {
        str(file.relative_to(project)): (file.stat().st_size, file.stat().st_mtime_ns,
                                         hashlib.sha256(file.read_bytes()).hexdigest())
        for file in sorted((project / 'build').rglob('*')) if file.is_file()
    }


def series(args, jar, label, root):
    project = root / 'project'
    project.mkdir()
    sources = project / 'src'
    sources.mkdir()
    for number in range(50):
        source = sources / f'Main{number}.kt'
        source.write_text(f'package fixture; class Main{number} {{ fun value(): Int = {number} }}\n')
        os.utime(source, (1700000000, 1700000000))
    caller = project / 'Caller.kt'
    caller.write_text('package fixture; fun call(): Int = ' +
                      ' + '.join(f'Main{i}().value()' for i in range(50)) + '\n')
    os.utime(caller, (1700000000, 1700000000))
    address = root / 'daemon.sock'
    impl = sorted((args.runtime / 'kolt-bta-impl').glob('*.jar'))
    deps = sorted((args.runtime / 'kolt-jvm-compiler-daemon' / 'deps').glob('*.jar'))
    stdlib = next(file for file in impl if file.name.startswith('kotlin-stdlib-'))
    annotations = next(file for file in impl if file.name.startswith('annotations-'))
    command = [str(args.java), '-Xmx1g', '-cp', os.pathsep.join(map(str, [jar] + deps)),
               'kolt.daemon.MainKt', '--socket', str(address), '--ic-root', str(root / 'ic'),
               '--compiler-jars', os.pathsep.join(map(str, impl)),
               '--bta-impl-jars', os.pathsep.join(map(str, impl)), '--jvm-target', '25']
    events = []
    process = subprocess.Popen(command, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, text=True)
    def collect():
        for line in process.stderr:
            if line.startswith('kolt-ic-metric '):
                events.append(json.loads(line.removeprefix('kolt-ic-metric ')))
    reader = threading.Thread(target=collect)
    reader.start()
    try:
        deadline = time.monotonic() + 30
        while True:
            assert process.poll() is None and time.monotonic() < deadline, 'daemon did not start'
            with socket.socket(socket.AF_UNIX) as probe:
                try:
                    probe.connect(str(address))
                    break
                except (FileNotFoundError, ConnectionRefusedError):
                    time.sleep(0.02)
        def build():
            start = time.perf_counter_ns()
            for scope, files, output, classpath in [
                ('Main', sorted(sources.glob('*.kt')), project / 'build/classes', [stdlib, annotations]),
                ('Test', [caller], project / 'build/test-classes',
                 [stdlib, annotations, project / 'build/classes']),
            ]:
                exchange(address, {'type': 'Compile', 'workingDir': str(project),
                                   'sources': list(map(str, files)), 'outputPath': str(output),
                                   'classpath': list(map(str, classpath)), 'moduleName': 'snapshot-bench',
                                   'compileScope': scope})
            return round((time.perf_counter_ns() - start) / 1_000_000, 3)
        for _ in range(6):
            build()
        before = output_state(project)
        samples = [build() for _ in range(args.runs)]
        assert before == output_state(project), 'no-change output state changed'
        exchange(address, {'type': 'Shutdown'})
        assert process.wait(timeout=10) == 0
        reader.join(timeout=10)
        successes = sum(event['value'] for event in events if event['name'] == 'ic.success')
        assert successes == 2 * (6 + args.runs), 'not all requests reached BTA'
        assert not any(event['name'] == 'ic.self_heal' for event in events), 'self-heal invalidates samples'
        def measured_pairs(name):
            values = [event['value'] for event in events if event['name'] == name][-2 * args.runs:]
            assert len(values) == 2 * args.runs
            return [sum(values[index:index + 2]) for index in range(0, len(values), 2)]
        print(json.dumps({'variant': label, 'wall_ms': samples, 'median_ms': statistics.median(samples),
                          'snapshot_ms': measured_pairs('ic.classpath_snapshot_ms'),
                          'bta_ms': measured_pairs('ic.wall_ms'),
                          'daemon_successes': successes, 'output_files': len(before),
                          'output_unchanged': True}), flush=True)
    finally:
        if process.poll() is None:
            process.terminate()
            process.wait(timeout=10)
        reader.join(timeout=10)
        process.stderr.close()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--java', type=Path, required=True)
    parser.add_argument('--runtime', type=Path, required=True)
    parser.add_argument('--before', type=Path, required=True)
    parser.add_argument('--after', type=Path, required=True)
    parser.add_argument('--runs', type=int, default=5)
    args = parser.parse_args()
    args.runtime = args.runtime.resolve()
    assert args.runs >= 5
    for round_number, variants in enumerate((('before', 'after'), ('after', 'before')), 1):
        for variant in variants:
            with tempfile.TemporaryDirectory(prefix='kolt-snapshot-bench-') as directory:
                series(args, getattr(args, variant).resolve(), f'{variant}-{round_number}', Path(directory))


if __name__ == '__main__':
    main()
