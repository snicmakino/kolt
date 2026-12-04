#!/usr/bin/env python3
import json
import statistics
from pathlib import Path

here = Path(__file__).resolve().parent
result = json.loads((here / 'results.json').read_text())
problems = []
for name in ('small', 'medium', 'serialization'):
    series = result['series'].get(name, {})
    samples = series.get('samples', [])
    if len(samples) != 20:
        problems.append(f'{name}: expected 20 measurements')
        continue
    for number in range(1, 11):
        order = [s['variant'] for s in samples if s['round'] == number]
        if order != (['jvm', 'image'] if number % 2 else ['image', 'jvm']):
            problems.append(f'{name}: wrong order in round {number}')
    reference = result['probes'][name]['jvm'].get('runtime')
    for variant in ('jvm', 'image'):
        selected = [s for s in samples if s['variant'] == variant]
        times = [s['seconds'] for s in selected]
        if any(s['exit_code'] != 0 or s.get('runtime') != reference for s in selected):
            problems.append(f'{name}/{variant}: compile or runtime mismatch')
        if not reference or reference['exit_code'] != 0:
            problems.append(f'{name}/{variant}: reference runtime failed')
        summary = series['summary'][variant]
        if (summary['raw'] != times or summary['median'] != statistics.median(times)
                or summary['min'] != min(times) or summary['max'] != max(times)):
            problems.append(f'{name}/{variant}: summary does not match samples')
        print(f"| {name} | {variant} | {statistics.median(times):.6f} | {min(times):.6f} | {max(times):.6f} | "
              + ', '.join(f'{t:.6f}' for t in times) + ' |')
    expected_win = (series['summary']['jvm']['successful']
                    and series['summary']['image']['successful']
                    and series['summary']['image']['max'] < series['summary']['jvm']['min'])
    if series['image_faster_outside_spread'] != expected_win:
        problems.append(f'{name}: spread conclusion does not match samples')
    print('Load before:', series['before'])
    print('Image faster outside spread:', series['image_faster_outside_spread'])
for name, exit_code, text in [('error', 1, 'error:'), ('warning', 0, 'warning:')]:
    probe = result['probes'][name]
    if not probe['exact_diagnostic_match_before_redaction']:
        problems.append(f'{name}: diagnostics differ')
    for variant in ('jvm', 'image'):
        if probe[variant]['exit_code'] != exit_code or text not in probe[variant]['stderr']:
            problems.append(f'{name}/{variant}: missing expected diagnostic')
for variant in ('jvm', 'image'):
    negative = result['probes']['serialization_without_plugin_' + variant]
    if negative['exit_code'] == 0 or "unresolved reference 'serializer'" not in negative['stderr']:
        problems.append(f'{variant}: negative plugin control failed')
print('Validation:', 'PASS' if not problems else '\n'.join(problems))
exit(bool(problems))
