#!/usr/bin/env python3
"""Safety checks for the #565 harness; no compiler or daemon is launched."""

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
assert '/tmp/' not in bench.display('/tmp/session/bin/kolt --version')
assert str(bench.ROOT) not in bench.display(bench.ROOT / 'build')

# A matching jar/socket alone must not authorize killing a pre-existing daemon.
with patch.object(bench, 'processes', return_value={102: (1, own)}), patch.object(bench.os, 'kill') as kill:
    assert bench.stop_owned()
    kill.assert_not_called()

print('Process ownership, foreign-build detection, and path redaction checks passed')
