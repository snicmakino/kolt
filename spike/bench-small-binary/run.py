#!/usr/bin/env python3
"""Issue #565: alternate release-link flags and runtime binaries on one source tree."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import signal
import statistics
import subprocess
import threading
import time

ROOT = Path(__file__).resolve().parents[2]
HERE = Path(__file__).resolve().parent
WORK = ROOT / 'build/bench-small-binary'
PROJECT = WORK / 'project'
DAEMON_JAR = WORK / 'daemon/kolt-native-compiler-daemon.jar'
OWNED_PIDS = set()
SOCKET = str(Path.home() / '.kolt/daemon' /
             hashlib.sha256(str(PROJECT).encode()).hexdigest()[:16] /
             '2.5.0/native-compiler-daemon.sock')


def display(value):
    value = str(value).replace(str(ROOT), '<repo>').replace(str(Path.home()), '~')
    return re.sub(r'/tmp/[^\s:]+', '<temporary-path>', value)


def processes():
    result = {}
    for entry in Path('/proc').iterdir():
        if not entry.name.isdigit():
            continue
        try:
            argv = (entry / 'cmdline').read_bytes().decode(errors='replace').split('\0')[:-1]
            stat = (entry / 'stat').read_text().rsplit(')', 1)[1].split()
        except (OSError, ProcessLookupError):
            continue
        if argv:
            result[int(entry.name)] = (int(stat[1]), argv)
    return result


def own_daemon(argv):
    return ('kolt.nativedaemon.MainKt' in argv and SOCKET in argv and
            '-cp' in argv and argv[argv.index('-cp') + 1].split(':')[0] == str(DAEMON_JAR))


def build_process(argv):
    name = Path(argv[0]).name
    if name.endswith('.kexe') and any(arg in ('build', 'test', 'check') for arg in argv[1:]):
        return True
    if re.fullmatch(r'(java|kolt(?:\.kexe)?|konanc|kotlinc|gradle|cargo|rustc|go|make|ninja|ctest|pytest|clang(?:\+\+)?|ld.lld|cc1)', name):
        return True
    return name in ('node', 'npm', 'pnpm', 'bun', 'python', 'python3') and any(
        re.search(r'(^|[/ :])(test|build|pytest|vitest|jest)([/ .:]|$)', arg)
        for arg in argv[1:])


def foreign_builds(table, owner):
    owned = {owner} | {pid for pid, (_, argv) in table.items() if own_daemon(argv)}
    while True:
        expanded = owned | {pid for pid, (parent, _) in table.items() if parent in owned}
        if expanded == owned:
            break
        owned = expanded
    return {pid: display(' '.join(argv)) for pid, (_, argv) in table.items()
            if pid not in owned and build_process(argv)}


def stop_owned():
    for pid, (_, argv) in processes().items():
        if pid in OWNED_PIDS and own_daemon(argv):
            try:
                os.kill(pid, signal.SIGTERM)
            except ProcessLookupError:
                pass
    for _ in range(50):
        if not any(pid in OWNED_PIDS and own_daemon(argv)
                   for pid, (_, argv) in processes().items()):
            return True
        time.sleep(.1)
    return False


def summarize_jobs(output):
    rows = []
    for line in output.splitlines():
        fields = line.split()
        if len(fields) < 5 or fields[4] != 'running':
            continue
        project = fields[1] if fields[1].startswith('snicmakino/kolt#') else '<other project>'
        rows.append(f'{fields[0]} {project} {fields[4]}')
    return '\n'.join(rows)


def checkpoint():
    jobs = subprocess.run(['bosun', 'ls'], capture_output=True, text=True)
    return {'at': time.strftime('%Y-%m-%dT%H:%M:%S%z'),
            'uptime': subprocess.check_output(['uptime'], text=True).strip(),
            'bosun_active': summarize_jobs(jobs.stdout),
            'bosun_exit': jobs.returncode,
            'foreign_builds': foreign_builds(processes(), os.getpid())}


def measure(binary, mode, release, noop, log):
    if not noop:
        if not stop_owned():
            return {'error': 'Owned daemon did not stop'}
        shutil.rmtree(PROJECT / 'build', ignore_errors=True)
    env = dict(os.environ, KOLT_NATIVE_DAEMON_JAR=str(DAEMON_JAR))
    args = [str(binary), 'build']
    if release:
        args.append('--release')
    if mode == 'subprocess':
        args.append('--no-daemon')
    contamination = foreign_builds(processes(), os.getpid())
    daemon_seen = set()
    done = threading.Event()

    def monitor():
        while not done.wait(.25):
            table = processes()
            contamination.update(foreign_builds(table, os.getpid()))
            daemon_seen.update(pid for pid, (_, argv) in table.items() if own_daemon(argv))
            OWNED_PIDS.update(daemon_seen)

    thread = threading.Thread(target=monitor)
    thread.start()
    start = time.perf_counter()
    proc = subprocess.Popen(args, cwd=PROJECT, env=env, stdout=subprocess.PIPE,
                            stderr=subprocess.STDOUT, text=True)
    lines = []
    link = None
    for line in proc.stdout:
        now = time.perf_counter()
        lines.append(line)
        if line.startswith('linking kolt (native)'):
            link = now
    rc = proc.wait()
    end = time.perf_counter()
    done.set()
    thread.join()
    contamination.update(foreign_builds(processes(), os.getpid()))
    output = ''.join(lines)
    log.write_text(display(output))
    error = None
    if rc:
        error = f'Build exit {rc}'
    elif noop and ('is up to date' not in output or link is not None):
        error = 'Expected a no-op'
    elif not noop and link is None:
        error = 'No link boundary observed'
    elif mode == 'daemon' and not noop and (not daemon_seen or 'subprocess' in output):
        error = 'Daemon path was not verified'
    return {'wall_s': round(end - start, 6),
            'link_s': round(end - link, 6) if link else None,
            'exit': rc, 'error': error, 'foreign_builds': contamination,
            'daemon_seen': bool(daemon_seen)}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('series', choices=['link-subprocess', 'link-daemon', 'cold-daemon', 'cold-subprocess', 'noop'])
    parser.add_argument('--rounds', type=int, default=3)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--reuse-noop-build', action='store_true',
                        help='Require the existing Debug build to be up to date during all no-op priming calls')
    parser.add_argument('--record-under-load', action='store_true',
                        help='After waiting up to 15 minutes, retain all samples but mark load-affected series unreliable')
    args = parser.parse_args()
    if args.output.exists():
        print('Output already exists; use a new file')
        return 1
    before = checkpoint()
    result = {'series': args.series, 'before': before, 'rows': [], 'valid': False,
              'source_commit': (WORK / 'source-commit').read_text().strip(),
              'record_under_load': args.record_under_load, 'reuse_noop_build': args.reuse_noop_build,
              'preflight_load': list(os.getloadavg())}
    def save():
        args.output.write_text(json.dumps(result, indent=2) + '\n')
    save()
    if (before['bosun_exit'] or any(own_daemon(argv) for _, argv in processes().values())
            or (not args.record_under_load and (before['foreign_builds'] or os.getloadavg()[0] > 2))):
        result['stop_reason'] = 'Preflight: foreign build, existing fixture daemon, bosun failure, or load1 > 2'
        save()
        return 2
    is_link = args.series.startswith('link-')
    noop = args.series == 'noop'
    mode = 'subprocess' if args.series.endswith('subprocess') else 'daemon'
    binaries = {v: WORK / (f'driver-{v}.kexe' if is_link else f'{v}.kexe')
                for v in ['baseline', 'small']}
    if noop:
        result['priming'] = []
        for i in range(5):
            warm = measure(binaries['baseline' if i % 2 == 0 else 'small'], mode,
                           False, i > 0 or args.reuse_noop_build, WORK / f'noop-warm-{i}.log')
            result['priming'].append(warm)
            if warm['error'] or (warm['foreign_builds'] and not args.record_under_load):
                result['warmup_failure'] = warm
                save()
                return 2
    if noop:
        if not stop_owned():
            result['stop_reason'] = 'Owned daemon did not stop after no-op priming'
            save()
            return 2
        result['after_priming'] = checkpoint()
    for r in range(1, args.rounds + 1):
        order = ['baseline', 'small'] if r % 2 else ['small', 'baseline']
        for variant in order:
            sample = measure(binaries[variant], mode, is_link, noop,
                             WORK / f'{args.output.stem}-{r}-{variant}.log')
            sample.update(round=r, variant=variant)
            if is_link and not sample['error']:
                artifact = PROJECT / 'build/release/linuxX64/kolt.kexe'
                sample['bytes'] = artifact.stat().st_size
                sample['sha256'] = hashlib.sha256(artifact.read_bytes()).hexdigest()
                shutil.copy2(artifact, WORK / f'{variant}.kexe')
            result['rows'].append(sample)
            save()
            print(json.dumps({k: v for k, v in sample.items() if k != 'foreign_builds'} |
                             {'foreign_pids': list(sample['foreign_builds'])}), flush=True)
            if sample['error'] or (sample['foreign_builds'] and not args.record_under_load):
                result['stop_reason'] = 'Discard entire series: failed or contaminated sample'
                result['after'] = checkpoint()
                stop_owned()
                save()
                return 2
    result['after'] = checkpoint()
    result['valid'] = not (before['foreign_builds'] or result['preflight_load'][0] > 2
                           or result['after']['foreign_builds']
                           or any(row['foreign_builds'] for row in result['rows'])
                           or any(row['foreign_builds'] for row in result.get('priming', []))
                           or result.get('after_priming', {}).get('foreign_builds'))
    result['summary'] = {}
    for variant in binaries:
        rows = [r for r in result['rows'] if r['variant'] == variant]
        values = [r['link_s' if is_link else 'wall_s'] for r in rows]
        result['summary'][variant] = dict(median=statistics.median(values),
                                         min=min(values), max=max(values), raw=values)
    result['owned_daemon_stopped'] = stop_owned()
    save()
    return 0 if result['valid'] and result['owned_daemon_stopped'] else 2


if __name__ == '__main__':
    try:
        raise SystemExit(main())
    finally:
        stop_owned()
