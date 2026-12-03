#!/usr/bin/env python3
"""Peak RSS of a native release link (#561), subprocess path vs native daemon.

Runs `kolt build --release` (cold: build/ removed first) on PROJECT_DIR and
samples /proc every SAMPLE_MS for the konanc JVMs:

  subprocess  `kolt build --release --no-daemon`; each konanc stage is its own
              `java ... org.jetbrains.kotlin.cli.utilities.MainKt konanc` (heap
              cap from run_konan's -Xmx3G). The link is the konanc process that
              starts after kolt prints `linking`; its last VmHWM is the peak.
  daemon      fresh native daemon (`kolt.nativedaemon.MainKt`, -Xmx4G). Compile
              and link run in the same JVM, so when kolt prints `linking` the
              daemon's VmHWM is reset through /proc/<pid>/clear_refs ("5") and
              the VmHWM after the build is the link-phase peak.

JAVA_TOOL_OPTIONS adds a GC log per JVM so the heap occupancy can be set
against the -Xmx ceiling; RSS alone mixes heap, metaspace, code cache and
native allocations.

Usage: run-rss.py  (environment: KOLT_BIN, KOLT_COMMIT, PROJECT_DIR,
       KOLT_NATIVE_DAEMON_JAR, MODES="subprocess daemon", RUNS=3,
       SAMPLE_MS=100, GC_LOG_DIR)
"""

import datetime
import glob
import os
import re
import shutil
import signal
import subprocess
import sys
import threading
import time

HERE = os.path.dirname(os.path.abspath(__file__))
REPO_ROOT = os.path.dirname(os.path.dirname(HERE))
KOLT_BIN = os.path.abspath(os.environ.get("KOLT_BIN", f"{REPO_ROOT}/build/release/linuxX64/kolt.kexe"))
KOLT_COMMIT = os.environ.get("KOLT_COMMIT", "unrecorded")
PROJECT_DIR = os.path.abspath(os.environ["PROJECT_DIR"])
MODES = os.environ.get("MODES", "subprocess daemon").split()
RUNS = int(os.environ.get("RUNS", "3"))
SAMPLE_S = int(os.environ.get("SAMPLE_MS", "100")) / 1000.0
# Absolute: the JVM resolves its -Xlog path from PROJECT_DIR, not from here.
GC_LOG_DIR = os.path.abspath(os.environ.get("GC_LOG_DIR", os.path.join(HERE, "gc-logs")))

NATIVE_DAEMON = "kolt.nativedaemon.MainKt"
KONAN_MAIN = "org.jetbrains.kotlin.cli.utilities.MainKt"


def cmdline(pid):
    try:
        with open(f"/proc/{pid}/cmdline", "rb") as f:
            return f.read().split(b"\0")
    except OSError:
        return []


# Only daemons launched from this run's jar count, so native daemons that
# other kolt checkouts on the host keep alive are neither sampled nor killed.
DAEMON_JAR = os.path.abspath(os.environ["KOLT_NATIVE_DAEMON_JAR"]) if os.environ.get("KOLT_NATIVE_DAEMON_JAR") else ""


def kind_of(argv):
    s = [a.decode(errors="replace") for a in argv]
    if NATIVE_DAEMON in s:
        cp = s[s.index("-cp") + 1] if "-cp" in s else ""
        return "daemon" if DAEMON_JAR and cp.split(os.pathsep)[0] == DAEMON_JAR else None
    if KONAN_MAIN in s:
        i = s.index(KONAN_MAIN)
        if i + 1 < len(s) and s[i + 1] == "konanc":
            return "konanc"
    return None


def xmx_of(argv):
    for a in argv:
        a = a.decode(errors="replace")
        if a.startswith("-Xmx"):
            return a
    return "-"


def status_kb(pid):
    out = {}
    try:
        with open(f"/proc/{pid}/status") as f:
            for line in f:
                if line.startswith(("VmRSS:", "VmHWM:")):
                    k, v = line.split(":", 1)
                    out[k] = int(v.split()[0])
    except OSError:
        return None
    return out


def find_jvms():
    found = {}
    for p in os.listdir("/proc"):
        if not p.isdigit():
            continue
        argv = cmdline(p)
        k = kind_of(argv)
        if k:
            found[int(p)] = (k, xmx_of(argv))
    return found


def kill_native_daemons():
    for pid, (k, _) in find_jvms().items():
        if k == "daemon":
            try:
                os.kill(pid, signal.SIGTERM)
            except OSError:
                pass
    for _ in range(50):
        if not any(k == "daemon" for k, _ in find_jvms().values()):
            return
        time.sleep(0.2)
    for pid, (k, _) in find_jvms().items():
        if k == "daemon":
            try:
                os.kill(pid, signal.SIGKILL)
            except OSError:
                pass
    time.sleep(0.5)


def gc_peaks(path):
    # Unified logging pause lines: "... Pause Young (Normal) (G1 Evacuation Pause) 812M->95M(1024M) 12.3ms"
    before = after = committed = 0
    pat = re.compile(r"(\d+)M->(\d+)M\((\d+)M\)")
    try:
        with open(path) as f:
            for line in f:
                m = pat.search(line)
                if m:
                    b, a, c = map(int, m.groups())
                    before, after, committed = max(before, b), max(after, a), max(committed, c)
    except OSError:
        return None
    return before, after, committed


def run_once(mode, run_idx, gc_dir):
    shutil.rmtree(os.path.join(PROJECT_DIR, "build"), ignore_errors=True)
    kill_native_daemons()
    os.makedirs(gc_dir, exist_ok=True)
    env = dict(os.environ)
    if DAEMON_JAR:
        env["KOLT_NATIVE_DAEMON_JAR"] = DAEMON_JAR
    env["JAVA_TOOL_OPTIONS"] = f"-Xlog:gc:file={gc_dir}/gc-%p.log:uptime"
    argv = [KOLT_BIN, "build", "--release"]
    if mode == "subprocess":
        argv.append("--no-daemon")

    samples = []  # (t, pid, kind, rss, hwm)
    seen = {}  # pid -> (kind, xmx, first_seen_t)
    link_t = [None]
    stop = threading.Event()
    lock = threading.Lock()
    t0 = time.monotonic()

    def sampler():
        while not stop.is_set():
            now = time.monotonic() - t0
            for pid, (k, xmx) in find_jvms().items():
                st = status_kb(pid)
                if not st:
                    continue
                with lock:
                    seen.setdefault(pid, (k, xmx, now))
                    samples.append((now, pid, k, st.get("VmRSS", 0), st.get("VmHWM", 0)))
            time.sleep(SAMPLE_S)

    th = threading.Thread(target=sampler, daemon=True)
    th.start()
    proc = subprocess.Popen(argv, cwd=PROJECT_DIR, env=env, stdout=subprocess.PIPE,
                            stderr=subprocess.STDOUT, text=True)
    out_lines = []
    for line in proc.stdout:
        now = time.monotonic() - t0
        out_lines.append(f"{now:8.2f} {line.rstrip()}")
        if line.startswith("linking") and link_t[0] is None:
            if mode == "daemon":
                for pid, (k, _) in find_jvms().items():
                    if k == "daemon":
                        with open(f"/proc/{pid}/clear_refs", "w") as f:
                            f.write("5")
            # The phase starts after the reset: a sample read before it still
            # carries the compile-phase VmHWM and must fall outside the phase.
            link_t[0] = time.monotonic() - t0
    rc = proc.wait()
    wall = time.monotonic() - t0
    time.sleep(SAMPLE_S * 2)
    stop.set()
    th.join()
    if rc != 0:
        sys.stderr.write("\n".join(out_lines[-30:]) + "\n")
        raise SystemExit(f"kolt build exited {rc} ({mode} run {run_idx})")
    if link_t[0] is None:
        raise SystemExit("no `linking` line seen; cannot isolate the link phase")

    kinds = {k for k, _, _ in seen.values()}
    if mode == "subprocess" and "daemon" in kinds:
        raise SystemExit("subprocess run touched a native daemon")
    if mode == "daemon":
        # A fallback still succeeds; measuring the idle daemon instead of the
        # konanc that actually linked would report the wrong process.
        # kolt names every fallback, unreachable daemon or stale wire, with
        # the word "subprocess".
        if any("subprocess" in line for line in out_lines):
            raise SystemExit("daemon run fell back to the subprocess path")
        if "daemon" not in kinds:
            raise SystemExit("daemon run never saw a native daemon JVM (jar not resolved?)")
        if any(k == "konanc" and t >= link_t[0] for k, _, t in seen.values()):
            raise SystemExit("daemon run started a konanc subprocess during the link")

    if mode == "subprocess":
        link_pids = [p for p, (k, _, t) in seen.items() if k == "konanc" and t >= link_t[0]]
    else:
        link_pids = [p for p, (k, _, _) in seen.items() if k == "daemon"]
    if len(link_pids) != 1:
        raise SystemExit(f"expected one link JVM, got {link_pids}")
    lp = link_pids[0]
    link_samples = [s for s in samples if s[1] == lp and s[0] >= link_t[0]]
    link_hwm = max(s[4] for s in link_samples)
    link_rss = max(s[3] for s in link_samples)
    build_hwm = max(s[4] for s in samples if s[2] in ("daemon", "konanc"))
    gc = gc_peaks(os.path.join(gc_dir, f"gc-{lp}.log"))
    return {
        "mode": mode, "run": run_idx, "wall": wall, "link_s": wall - link_t[0],
        "xmx": seen[lp][1], "link_hwm": link_hwm, "link_rss": link_rss,
        "build_hwm": build_hwm, "gc": gc, "n_link_samples": len(link_samples),
    }


def display_path(p):
    # Result files are committed, so header paths are repo- or home-relative.
    home = os.path.expanduser("~")
    if p.startswith(REPO_ROOT + "/"):
        return p[len(REPO_ROOT) + 1:]
    if p.startswith(home + "/"):
        return "~/" + p[len(home) + 1:]
    return "<outside repo>/" + os.path.basename(p)


def mib(kb):
    return f"{kb / 1024:.0f}"


def main():
    if "daemon" in MODES and not DAEMON_JAR:
        raise SystemExit("daemon mode needs KOLT_NATIVE_DAEMON_JAR (only daemons from that jar are sampled)")
    stamp = datetime.date.today().isoformat()
    out = os.path.join(HERE, f"results-{stamp}.md")
    i = 2
    while os.path.exists(out):
        out = os.path.join(HERE, f"results-{stamp}-{i}.md")
        i += 1
    version = subprocess.run([KOLT_BIN, "--version"], capture_output=True, text=True).stdout.strip()
    java = subprocess.run([os.path.expanduser("~/.kolt/toolchains/jdk/25/bin/java"), "-version"],
                          capture_output=True, text=True).stderr.splitlines()[0]
    with open("/proc/loadavg") as f:
        load = f.read().strip()
    rows = []
    for mode in MODES:
        for r in range(1, RUNS + 1):
            gc_dir = os.path.join(GC_LOG_DIR, f"{mode}-{r}")
            shutil.rmtree(gc_dir, ignore_errors=True)
            res = run_once(mode, r, gc_dir)
            rows.append(res)
            print(f"{mode} run {r}: wall {res['wall']:.1f}s link HWM {mib(res['link_hwm'])} MiB "
                  f"({res['xmx']}), gc {res['gc']}", flush=True)
    kill_native_daemons()
    with open(out, "w") as f:
        f.write("# Native release link peak RSS (#561)\n\n")
        f.write(f"- Date: {datetime.datetime.now().astimezone().isoformat(timespec='seconds')}\n")
        f.write(f"- Host: {' '.join(os.uname()[i] for i in (0, 2, 4))}, {os.cpu_count()} CPUs\n")
        f.write(f"- JDK: {java}\n")
        head = subprocess.run(["git", "-C", REPO_ROOT, "rev-parse", "--short", "HEAD"],
                              capture_output=True, text=True).stdout.strip()
        dirty = subprocess.run(["git", "-C", REPO_ROOT, "diff", "--quiet", "--", HERE]).returncode != 0
        f.write(f"- Harness commit: {head}{' (spike dir modified)' if dirty else ''}\n")
        f.write(f"- kolt: `{display_path(KOLT_BIN)}` ({version}, commit {KOLT_COMMIT})\n")
        f.write(f"- Project: kolt itself at that commit (`kolt build --release`, build/ removed before each run)\n")
        f.write(f"- Sampling: /proc VmRSS/VmHWM every {int(SAMPLE_S * 1000)} ms; GC log via JAVA_TOOL_OPTIONS\n")
        f.write(f"- Load before run: `{load}`\n\n")
        f.write("Link HWM is the peak RSS of the JVM that ran the link, from the `linking` line to exit "
                "(daemon: VmHWM reset at `linking`). Build HWM is the peak over compile and link. "
                "GC columns are the largest heap occupancy before / after a collection and the largest "
                "committed heap in that JVM's GC log (whole JVM lifetime).\n\n")
        f.write("| path | run | -Xmx | wall (s) | link (s) | link HWM (MiB) | build HWM (MiB) "
                "| GC max before (MiB) | GC max after (MiB) | heap committed max (MiB) |\n")
        f.write("|---|---|---|---|---|---|---|---|---|---|\n")
        for r in rows:
            gb, ga, gcm = r["gc"] if r["gc"] else ("-", "-", "-")
            f.write(f"| {r['mode']} | {r['run']} | {r['xmx']} | {r['wall']:.1f} | {r['link_s']:.1f} "
                    f"| {mib(r['link_hwm'])} | {mib(r['build_hwm'])} | {gb} | {ga} | {gcm} |\n")
    print(f"results written to {out}")


if __name__ == "__main__":
    main()
