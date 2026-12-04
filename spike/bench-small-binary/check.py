#!/usr/bin/env python3
"""Safety checks for the #565 harness; no compiler or daemon is launched."""

import contextlib
import io
import json
import tempfile
import importlib.util
from pathlib import Path
from unittest.mock import patch

spec = importlib.util.spec_from_file_location('bench', Path(__file__).with_name('run.py'))
bench = importlib.util.module_from_spec(spec)
spec.loader.exec_module(bench)

own = ['java', '-cp', str(bench.DAEMON_JAR), 'kolt.nativedaemon.MainKt', '--socket', bench.SOCKET]
foreign = own.copy()
foreign[-1] = 'another-project.sock'
assert bench.own_daemon(own)
assert not bench.own_daemon(foreign)

table = {100: (1, ['python3', 'run.py']), 101: (100, ['java', 'compiler']),
         102: (1, own), 103: (102, ['clang']), 104: (1, foreign),
         105: (1, ['go', 'test', './...']), 106: (1, ['custom.kexe', 'test'])}
assert set(bench.foreign_builds(table, 100)) == {104, 105, 106}
assert bench.build_process(['node', 'node_modules/vitest/vitest.mjs', 'run'])
assert not bench.build_process(['node', 'language-server.js'])
assert bench.summarize_jobs(
    '9 example/private#42 implement claude running 2 private-session-token - -\n'
    '10 snicmakino/kolt#565 implement codex running 1 own-session-token - -\n'
    '11 example/private#43 implement codex waiting_human 1 old-session-token - -'
) == '9 <other project> running\n10 snicmakino/kolt#565 running'

assert '/tmp/' not in bench.display('/tmp/session/bin/kolt --version')
assert str(bench.ROOT) not in bench.display(bench.ROOT / 'build')

# A matching jar/socket alone must not authorize killing a pre-existing daemon.
with patch.object(bench, 'processes', return_value={102: (1, own)}), patch.object(bench.os, 'kill') as kill:
    assert bench.stop_owned()
    kill.assert_not_called()

print('Process ownership, foreign-build detection, and path redaction checks passed')

# Foreign work that ends before the final checkpoint must still invalidate a series.
for series, retain, expected_rows in [('cold-daemon', False, 1),
                                      ('cold-daemon', True, 2), ('noop', True, 2)]:
    with tempfile.TemporaryDirectory() as directory:
        work = Path(directory)
        (work / 'source-commit').write_text('fixture-commit\n')
        out = work / 'result.json'
        argv = ['run.py', series, '--rounds', '1', '--output', str(out)]
        if retain:
            argv.append('--record-under-load')
        before = {'bosun_exit': 0, 'foreign_builds': {}, 'uptime': 'fixture'}
        samples = [dict(wall_s=1.0, link_s=.5, exit=0, error=None, daemon_seen=True,
                        foreign_builds={999: 'foreign compiler'}),
                   *[dict(wall_s=1.0, link_s=.5, exit=0, error=None, daemon_seen=True,
                          foreign_builds={}) for _ in range(6)]]
        with (patch('sys.argv', argv), patch.object(bench, 'WORK', work),
              patch.object(bench, 'checkpoint', return_value=before),
              patch.object(bench, 'processes', return_value={}),
              patch.object(bench.os, 'getloadavg', return_value=(0, 0, 0)),
              patch.object(bench, 'measure', side_effect=samples),
              patch.object(bench, 'stop_owned', return_value=True),
              contextlib.redirect_stdout(io.StringIO())):
            assert bench.main() == 2
        result = json.loads(out.read_text())
        assert not result['valid']
        assert len(result['rows']) == expected_rows

print('Discard and retain-under-load validity checks passed')
