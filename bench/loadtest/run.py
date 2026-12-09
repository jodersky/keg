#!/usr/bin/env python3
"""Load tests of keg's HTTP server (httpd), Undertow, Netty and keg on httpd.

Run on the machine under test, with the servers' jar and wrk.lua at hand:

    python3 run.py <suite> [options]       run a suite, see SUITES
    python3 run.py report <results dir>    write summary.md for finished runs

Each run writes <out>/<time>-<suite>/: results.csv (one line per measurement,
see COLUMNS), meta.json (machine and configuration), summary.md, and logs/
(server output, JVM statistics and raw client output).

Python 3.9+, standard library only. Needs wrk, oha and h2load on the PATH, and
taskset and jcmd. See readme.md.
"""

import argparse
import csv
import datetime
import hashlib
import json
import math
import os
import re
import resource
import shutil
import signal
import socket
import statistics
import subprocess
import sys
import threading
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
HZ = os.sysconf("SC_CLK_TCK")

# ---------------------------------------------------------------------------
# What is measured

ENDPOINTS = {
    "plaintext": dict(path="/plaintext"),
    "echo": dict(path="/echo", method="POST", body="x" * 1024, ctype="application/octet-stream"),
    "wait": dict(path="/wait"),
    "params": dict(path="/params/42/alice"),
    "query": dict(path="/query?id=42&name=alice"),
    "json": dict(path="/json", method="POST", body='{"id":42,"name":"alice"}', ctype="application/json"),
    "routes": dict(path="/r57/42"),
    "session": dict(path="/session", session=True),
}

COMMON = {"plaintext", "echo", "wait"}
SUPPORTED = {
    "httpd": set(ENDPOINTS) - {"session"},
    "keg": set(ENDPOINTS),
    "undertow": COMMON,
    "netty": COMMON,
    "helidon": COMMON,
}

SUITES = {
    "throughput": "requests per second, latency, CPU and memory at 1 to 4096 connections",
    "connections": "10k+ open connections: memory, idle latency, interference, saturation",
    "overhead": "keg on httpd against bare httpd, per framework feature",
    "http2": "HTTP/2 (h2load, prior knowledge) against HTTP/1.1 (h2load --h1)",
}

DEFAULTS = {
    "throughput": dict(
        servers=["httpd", "undertow", "netty"],
        endpoints=["plaintext", "echo", "wait"],
        connections=[1, 16, 256, 1024, 4096],
    ),
    "connections": dict(
        servers=["httpd", "undertow", "netty"],
        endpoints=["plaintext"],
        connections=[10_000, 25_000, 50_000],
    ),
    "overhead": dict(
        servers=["httpd", "keg"],
        endpoints=["plaintext", "echo", "params", "query", "json", "routes", "session"],
        connections=[1, 16, 256],
    ),
    "http2": dict(
        servers=["httpd", "undertow", "netty"],
        endpoints=["plaintext", "wait"],
        # (protocol, connections, streams per connection)
        points=[("h1", 1, 1), ("h1", 256, 1), ("h1", 4096, 1),
                ("h2", 1, 1), ("h2", 1, 16), ("h2", 1, 100), ("h2", 16, 16), ("h2", 64, 64)],
    ),
}

# --quick: fewer points, for rough numbers in about 7 minutes
QUICK = {
    "throughput": dict(connections=[1, 256, 4096]),
    "connections": dict(connections=[10_000]),
    "overhead": dict(connections=[256], probe=False),
    "http2": dict(endpoints=["plaintext"], probe=False,
                  points=[("h1", 1, 1), ("h1", 256, 1), ("h2", 1, 1), ("h2", 1, 100), ("h2", 16, 16)]),
}

TIMINGS = {
    # seconds: warmup per server and endpoint, a run before each measurement
    # (0: none), the measurement; and repetitions
    "full": dict(warmup=20, settle=5, duration=30, reps=3),
    "quick": dict(warmup=2, settle=0, duration=3, reps=1),
}

COLUMNS = [
    "suite", "rep", "server", "endpoint", "protocol", "client", "phase",
    "connections", "streams", "duration_s",
    # client side
    "requests", "rps", "errors", "lat_mean_ms", "lat_p50_ms", "lat_p90_ms",
    "lat_p99_ms", "lat_p999_ms", "lat_max_ms",
    # server process, over the measured window
    "server_cpu_s", "server_cpu_util", "cpu_us_per_req", "alloc_bytes_per_req",
    "gc_count", "gc_ms", "rss_peak_mb", "rss_mean_mb", "threads",
    # client CPUs, over the measured window
    "client_cpu_util",
    # memory probe: after a full GC, with the connections still open
    "rss_after_gc_mb", "heap_live_mb", "nonheap_mb", "nmt_committed_mb",
    "nmt_thread_mb", "nmt_other_mb",
    # connections suite
    "open_connections", "connect_s", "new_conn_p50_ms", "new_conn_max_ms",
    "flags",
]

CONNS_PER_ADDRESS = 20_000  # well below the 28k ephemeral ports per destination


def log(msg):
    print(f"[{time.strftime('%H:%M:%S')}] {msg}", flush=True)


# ---------------------------------------------------------------------------
# Machine


def cpu_list(spec):
    cpus = []
    for part in spec.split(","):
        a, _, b = part.partition("-")
        cpus.extend(range(int(a), int(b or a) + 1))
    return cpus


def cpu_times():
    """busy and total jiffies per CPU, from /proc/stat"""
    out = {}
    with open("/proc/stat") as f:
        for line in f:
            if line.startswith("cpu") and line[3].isdigit():
                name, *v = line.split()
                v = list(map(int, v))
                idle = v[3] + v[4]
                out[int(name[3:])] = (sum(v[:8]) - idle, sum(v[:8]))
    return out


def utilization(t0, t1, cpus):
    busy = sum(t1[c][0] - t0[c][0] for c in cpus)
    total = sum(t1[c][1] - t0[c][1] for c in cpus)
    return busy / total if total else float("nan")


def raise_nofile():
    soft, hard = resource.getrlimit(resource.RLIMIT_NOFILE)
    resource.setrlimit(resource.RLIMIT_NOFILE, (hard, hard))


def run_out(cmd):
    try:
        p = subprocess.run(cmd, capture_output=True, text=True, timeout=60)
        return (p.stdout.strip() or p.stderr.strip())
    except (OSError, subprocess.TimeoutExpired) as e:
        return f"unavailable: {e}"


def read(path, default=""):
    try:
        return Path(path).read_text().strip()
    except OSError:
        return default


def metadata(args, timing):
    jar = Path(args.jar)
    return dict(
        time=datetime.datetime.now().isoformat(timespec="seconds"),
        label=args.label,
        suite=args.suite,
        quick=args.quick,
        timing=timing,
        host=socket.gethostname(),
        kernel=os.uname().release,
        cpu=next((l.split(":", 1)[1].strip() for l in read("/proc/cpuinfo").splitlines() if l.startswith("model name")), "?"),
        governor=read("/sys/devices/system/cpu/cpu0/cpufreq/scaling_governor", "?"),
        memory_kb=next((int(l.split()[1]) for l in read("/proc/meminfo").splitlines() if l.startswith("MemTotal")), 0),
        server_cpus=args.server_cpus,
        client_cpus=args.client_cpus,
        java_opts=args.java_opts,
        java=run_out(["java", "-version"]),
        wrk=run_out(["wrk", "-v"]).splitlines()[0] if shutil.which("wrk") else None,
        oha=run_out(["oha", "--version"]) if shutil.which("oha") else None,
        h2load=run_out(["h2load", "--version"]) if shutil.which("h2load") else None,
        jar=str(jar.resolve()),
        jar_sha256=hashlib.sha256(jar.read_bytes()).hexdigest(),
        somaxconn=read("/proc/sys/net/core/somaxconn"),
        port_range=read("/proc/sys/net/ipv4/ip_local_port_range"),
        nofile=resource.getrlimit(resource.RLIMIT_NOFILE),
        args=vars(args),
    )


# ---------------------------------------------------------------------------
# Server under test


class Server:
    """A server process, pinned to the server CPUs, sampled in the background."""

    _port = 18080

    def __init__(self, ctx, name, extra=()):
        Server._port += 1  # a fresh port each time: no lingering sockets
        self.ctx, self.name, self.port = ctx, name, Server._port
        self.tag = f"{name}-{ctx.rep}-{self.port}"
        self.stats_path = ctx.logs / f"{self.tag}.stats"
        log_file = open(ctx.logs / f"{self.tag}.log", "w")
        cmd = ["taskset", "-c", ctx.args.server_cpus, "java", *ctx.args.java_opts,
               "-jar", ctx.args.jar, name, "--port", str(self.port), *extra]
        env = dict(os.environ, BENCH_STATS=str(self.stats_path))
        self.proc = subprocess.Popen(cmd, stdout=log_file, stderr=subprocess.STDOUT, env=env,
                                     preexec_fn=raise_nofile)
        self.log_path = ctx.logs / f"{self.tag}.log"
        deadline = time.time() + 60
        while "listening on" not in read(self.log_path):
            if self.proc.poll() is not None or time.time() > deadline:
                raise RuntimeError(f"{name} did not start, see {self.log_path}")
            time.sleep(0.1)
        self.pid = self.proc.pid  # taskset execs java: same pid
        self.samples = []  # (time, rss kB, threads)
        self._stop = threading.Event()
        threading.Thread(target=self._sample, daemon=True).start()

    def _sample(self):
        while not self._stop.is_set():
            status = read(f"/proc/{self.pid}/status")
            rss = re.search(r"VmRSS:\s+(\d+)", status)
            thr = re.search(r"Threads:\s+(\d+)", status)
            if rss and thr:
                self.samples.append((time.time(), int(rss.group(1)), int(thr.group(1))))
            self._stop.wait(0.2)

    def url(self, path, host="127.0.0.1"):
        return f"http://{host}:{self.port}{path}"

    def cpu_ticks(self):
        fields = read(f"/proc/{self.pid}/stat").rsplit(")", 1)[1].split()
        return int(fields[11]) + int(fields[12])  # utime + stime

    def open_fds(self):
        try:
            return len(os.listdir(f"/proc/{self.pid}/fd"))
        except OSError:
            return 0

    def stats_at(self, t):
        """the JVM's cumulative statistics last written before `t`"""
        best = None
        for line in read(self.stats_path).splitlines():
            parts = line.split()
            if len(parts) == 4 and int(parts[0]) / 1000 <= t:
                best = list(map(int, parts))
        return best

    def snapshot(self):
        return dict(t=time.time(), ticks=self.cpu_ticks(), cpus=cpu_times())

    def window(self, s0, s1, requests):
        """what the server spent between two snapshots"""
        ctx = self.ctx
        dt = s1["t"] - s0["t"]
        cpu_s = (s1["ticks"] - s0["ticks"]) / HZ
        out = dict(
            server_cpu_s=round(cpu_s, 3),
            server_cpu_util=round(cpu_s / dt / len(ctx.server_cpus), 3),
            client_cpu_util=round(utilization(s0["cpus"], s1["cpus"], ctx.client_cpus), 3),
        )
        if requests:
            out["cpu_us_per_req"] = round(cpu_s * 1e6 / requests, 2)
        # statistics are written every 100 ms: allow for the delay
        time.sleep(0.25)
        a, b = self.stats_at(s0["t"]), self.stats_at(s1["t"])
        if a and b:
            out["gc_count"] = b[2] - a[2]
            out["gc_ms"] = b[3] - a[3]
            if requests:
                # the stats cover [a, b], not exactly the window: scale
                span = (b[0] - a[0]) / 1000
                if span > 0:
                    out["alloc_bytes_per_req"] = round((b[1] - a[1]) / span * dt / requests)
        ws = [s for s in self.samples if s0["t"] <= s[0] <= s1["t"]]
        if ws:
            out["rss_peak_mb"] = round(max(s[1] for s in ws) / 1024, 1)
            out["rss_mean_mb"] = round(statistics.mean(s[1] for s in ws) / 1024, 1)
            out["threads"] = max(s[2] for s in ws)
        return out

    def probe(self):
        """memory after a full GC: the heap that is live, and what the JVM
        holds outside of it (native memory tracking)"""
        out = {}
        jcmd = lambda *a: subprocess.run(["jcmd", str(self.pid), *a], capture_output=True,
                                         text=True, timeout=60).stdout
        try:
            jcmd("GC.run")
            # under load, the young generation fills again right after the
            # GC: what survived it is what is left outside the young one
            info = jcmd("GC.heap_info")
            heap = re.search(r"used (\d+)K", info)
            young = re.search(r"young \((\d+)K\)", info)
            if heap:
                live = int(heap.group(1)) - (int(young.group(1)) if young else 0)
                out["heap_live_mb"] = round(max(live, 0) / 1024, 1)
            nmt = jcmd("VM.native_memory", "summary", "scale=KB")
            total = re.search(r"Total: reserved=\d+KB, committed=(\d+)KB", nmt)
            cats = {m.group(1).strip(): int(m.group(2)) for m in
                    re.finditer(r"-\s+([A-Za-z ]+?) \(reserved=\d+KB, committed=(\d+)KB", nmt)}
            if total:
                committed = int(total.group(1))
                out["nmt_committed_mb"] = round(committed / 1024, 1)
                out["nonheap_mb"] = round((committed - cats.get("Java Heap", 0)) / 1024, 1)
                out["nmt_thread_mb"] = round(cats.get("Thread", 0) / 1024, 1)
                out["nmt_other_mb"] = round(cats.get("Other", 0) / 1024, 1)
        except (OSError, subprocess.TimeoutExpired) as e:
            log(f"memory probe failed: {e}")
        rss = re.search(r"VmRSS:\s+(\d+)", read(f"/proc/{self.pid}/status"))
        if rss:
            out["rss_after_gc_mb"] = round(int(rss.group(1)) / 1024, 1)
        return out

    def stop(self):
        self._stop.set()
        self.proc.terminate()
        try:
            self.proc.wait(10)
        except subprocess.TimeoutExpired:
            self.proc.kill()
            self.proc.wait()
        if "Exception" in read(self.log_path):
            log(f"warning: exceptions in {self.log_path}")


# ---------------------------------------------------------------------------
# Clients


def client_env(ep, server):
    env = dict(os.environ, BENCH_METHOD=ep.get("method", "GET"), BENCH_BODY=ep.get("body", ""))
    headers = []
    if "ctype" in ep:
        headers.append(f"content-type: {ep['ctype']}")
    if ep.get("session"):
        headers.append(f"cookie: {session_cookie(server)}")
    env["BENCH_HEADERS"] = "\n".join(headers)
    return env


def session_cookie(server):
    req = f"POST /login HTTP/1.1\r\nhost: x\r\ncontent-length: 0\r\nconnection: close\r\n\r\n"
    with socket.create_connection(("127.0.0.1", server.port)) as s:
        s.sendall(req.encode())
        data = b""
        while chunk := s.recv(65536):
            data += chunk
    m = re.search(rb"(?im)^set-cookie:\s*([^;\r\n]+)", data)
    if not m:
        raise RuntimeError("no session cookie from /login")
    return m.group(1).decode()


def check(server, ep):
    """one request, so that a broken endpoint is not benchmarked"""
    cmd = ["curl", "-s", "-o", "/dev/null", "-w", "%{http_code}", "-X", ep.get("method", "GET")]
    env = client_env(ep, server)
    for h in filter(None, env["BENCH_HEADERS"].split("\n")):
        cmd += ["-H", h]
    if ep.get("body"):
        cmd += ["--data-binary", ep["body"]]
    code = subprocess.run(cmd + [server.url(ep["path"])], capture_output=True, text=True).stdout
    if code != "200":
        raise RuntimeError(f"{server.name} {ep['path']}: status {code}")


def client_cmd(ctx, argv):
    return ["taskset", "-c", ctx.args.client_cpus, *argv]


def wrk_argv(ctx, url, conns, duration):
    threads = max(1, min(conns, len(ctx.client_cpus)))
    return ["wrk", "-t", str(threads), "-c", str(conns), "-d", f"{duration}s", "--timeout", "10s",
            "-s", str(HERE / "wrk.lua"), url]


def parse_wrk(out):
    m = re.search(r"^BENCH (\{.*\})$", out, re.M)
    if not m:
        raise RuntimeError(f"no results from wrk:\n{out[-2000:]}")
    r = json.loads(m.group(1))
    secs = r["duration_us"] / 1e6
    errors = sum(v for k, v in r.items() if k.startswith("errors_"))
    us = lambda k: round(r[k] / 1000, 3)
    return dict(requests=r["requests"], rps=round(r["requests"] / secs), duration_s=round(secs, 2),
                errors=errors, lat_mean_ms=us("lat_mean_us"), lat_p50_ms=us("lat_p50_us"),
                lat_p90_ms=us("lat_p90_us"), lat_p99_ms=us("lat_p99_us"),
                lat_p999_ms=us("lat_p999_us"), lat_max_ms=us("lat_max_us"))


def h2load_argv(ctx, url, protocol, conns, streams, duration, log_file=None):
    threads = max(1, min(conns, len(ctx.client_cpus)))
    argv = ["h2load", "-t", str(threads), "-c", str(conns), "-m", str(streams), "-D", str(duration), url]
    if protocol == "h1":
        argv.insert(1, "--h1")
    if log_file:
        argv.insert(1, f"--log-file={log_file}")
    return argv


def parse_h2load(out, log_file):
    m = re.search(r"finished in ([\d.]+)s, ([\d.]+) req/s", out)
    req = re.search(r"requests: (\d+) total, \d+ started, (\d+) done, (\d+) succeeded, (\d+) failed, (\d+) errored, (\d+) timeout", out)
    if not m or not req:
        raise RuntimeError(f"no results from h2load:\n{out[-2000:]}")
    succeeded = int(req.group(3))
    res = dict(requests=succeeded, rps=round(float(m.group(2))), duration_s=float(m.group(1)),
               errors=int(req.group(4)) + int(req.group(5)) + int(req.group(6)))
    # latency percentiles, from the per-request log
    if log_file and Path(log_file).exists():
        lat = []
        with open(log_file) as f:
            for line in f:
                parts = line.split("\t")
                if len(parts) == 3:
                    lat.append(int(parts[2]))
        os.unlink(log_file)
        if lat:
            lat.sort()
            pct = lambda p: round(lat[min(len(lat) - 1, int(len(lat) * p / 100))] / 1000, 3)
            res.update(lat_mean_ms=round(statistics.fmean(lat) / 1000, 3), lat_p50_ms=pct(50),
                       lat_p90_ms=pct(90), lat_p99_ms=pct(99), lat_p999_ms=pct(99.9),
                       lat_max_ms=round(lat[-1] / 1000, 3))
    return res


def run_client(ctx, argv, env=None, tag="client"):
    p = subprocess.run(client_cmd(ctx, argv), capture_output=True, text=True, env=env,
                       preexec_fn=raise_nofile)
    (ctx.logs / f"{tag}.out").write_text(" ".join(argv) + "\n\n" + p.stdout + p.stderr)
    if p.returncode != 0:
        raise RuntimeError(f"{argv[0]} failed ({p.returncode}): {p.stderr[-2000:]}")
    return p.stdout


def spawn_client(ctx, argv, env=None, tag="client"):
    """a client in the background, stopped with stop_client"""
    f = open(ctx.logs / f"{tag}.out", "w")
    f.write(" ".join(argv) + "\n\n")
    f.flush()
    p = subprocess.Popen(client_cmd(ctx, argv), stdout=f, stderr=subprocess.STDOUT, env=env,
                         preexec_fn=raise_nofile)
    p.log_path = ctx.logs / f"{tag}.out"
    return p


def stop_client(p, timeout=30):
    """SIGINT: wrk and oha stop and report"""
    if p.poll() is None:
        p.send_signal(signal.SIGINT)
    try:
        p.wait(timeout)
    except subprocess.TimeoutExpired:
        p.kill()
        p.wait()
    return read(p.log_path)


# ---------------------------------------------------------------------------
# Results


class Results:
    def __init__(self, path):
        self.path = path
        new = not path.exists()
        self.f = open(path, "a", newline="")
        self.w = csv.DictWriter(self.f, COLUMNS, extrasaction="ignore")
        if new:
            self.w.writeheader()

    def add(self, row):
        flags = []
        if row.get("errors"):
            flags.append("errors")
        if (row.get("client_cpu_util") or 0) > 0.9:
            flags.append("client-bound")
        row["flags"] = " ".join(flags)
        self.w.writerow(row)
        self.f.flush()
        lat = f" p99={row.get('lat_p99_ms')}ms" if row.get("lat_p99_ms") is not None else ""
        mem = f" rss={row.get('rss_peak_mb')}MB" if row.get("rss_peak_mb") is not None else ""
        log(f"  {row['server']} {row['endpoint']} {row.get('phase', '')} c={row['connections']}"
            f"{' m=' + str(row['streams']) if row.get('streams', 1) != 1 else ''}"
            f" {row.get('rps', '-')} req/s{lat} cpu/req={row.get('cpu_us_per_req', '-')}us"
            f" alloc/req={row.get('alloc_bytes_per_req', '-')}B{mem} {row['flags']}")


class Context:
    def __init__(self, args, timing, out):
        self.args, self.t, self.out = args, timing, out
        self.logs = out / "logs"
        self.logs.mkdir(parents=True, exist_ok=True)
        self.server_cpus = cpu_list(args.server_cpus)
        self.client_cpus = cpu_list(args.client_cpus)
        self.results = Results(out / "results.csv")
        self.rep = 0
        self.n = 0

    def tag(self, *parts):
        self.n += 1
        return f"{self.n:04d}-" + "-".join(str(p) for p in parts)


# ---------------------------------------------------------------------------
# Suites


def measure(ctx, server, argv, parse, env=None, tag="client"):
    s0 = server.snapshot()
    out = run_client(ctx, argv, env, tag)
    s1 = server.snapshot()
    res = parse(out)
    res.update(server.window(s0, s1, res["requests"]))
    return res


def probe_under_load(ctx, server, argv, env=None, tag="probe"):
    """the memory probe, with the same client load running"""
    p = spawn_client(ctx, argv, env, tag)
    time.sleep(1)
    res = server.probe()
    stop_client(p)
    return res


def suite_requests(ctx, suite):
    """throughput and overhead: closed-loop wrk, at each connection count"""
    a, t = ctx.args, ctx.t
    for server_name in a.servers:
        server = Server(ctx, server_name)
        try:
            for ep_name in a.endpoints:
                if ep_name not in SUPPORTED[server_name]:
                    continue
                ep = ENDPOINTS[ep_name]
                check(server, ep)
                env = client_env(ep, server)
                url = server.url(ep["path"])
                log(f"{server_name} {ep_name}: warmup {t['warmup']}s")
                run_client(ctx, wrk_argv(ctx, url, max(a.connections), t["warmup"]), env,
                           ctx.tag(server_name, ep_name, "warmup"))
                for c in a.connections:
                    if t["settle"]:
                        run_client(ctx, wrk_argv(ctx, url, c, t["settle"]), env, ctx.tag(server_name, ep_name, c, "settle"))
                    row = dict(suite=suite, rep=ctx.rep, server=server_name, endpoint=ep_name,
                               protocol="h1", client="wrk", phase="load", connections=c, streams=1)
                    row.update(measure(ctx, server, wrk_argv(ctx, url, c, t["duration"]), parse_wrk, env,
                                       ctx.tag(server_name, ep_name, c)))
                    if a.probe:
                        row.update(probe_under_load(ctx, server, wrk_argv(ctx, url, c, 600), env,
                                                    ctx.tag(server_name, ep_name, c, "probe")))
                    ctx.results.add(row)
        finally:
            server.stop()


def suite_http2(ctx):
    a, t = ctx.args, ctx.t
    for server_name in a.servers:
        server = Server(ctx, server_name)
        try:
            for ep_name in a.endpoints:
                if ep_name not in SUPPORTED[server_name]:
                    continue
                ep = ENDPOINTS[ep_name]
                check(server, ep)
                url = server.url(ep["path"])
                log(f"{server_name} {ep_name}: warmup {t['warmup']}s")
                for proto in ("h1", "h2"):
                    run_client(ctx, h2load_argv(ctx, url, proto, 64, 16 if proto == "h2" else 1,
                                                max(1, t["warmup"] // 2)), tag=ctx.tag(server_name, ep_name, proto, "warmup"))
                for proto, c, m in a.points:
                    if t["settle"]:
                        run_client(ctx, h2load_argv(ctx, url, proto, c, m, t["settle"]),
                                   tag=ctx.tag(server_name, ep_name, proto, c, m, "settle"))
                    log_file = Path("/dev/shm" if Path("/dev/shm").is_dir() else ctx.logs) / f"h2load-{os.getpid()}.log"
                    row = dict(suite="http2", rep=ctx.rep, server=server_name, endpoint=ep_name,
                               protocol=proto, client="h2load", phase="load", connections=c, streams=m)
                    row.update(measure(ctx, server, h2load_argv(ctx, url, proto, c, m, t["duration"], log_file),
                                       lambda out: parse_h2load(out, log_file), tag=ctx.tag(server_name, ep_name, proto, c, m)))
                    if a.probe:
                        row.update(probe_under_load(ctx, server, h2load_argv(ctx, url, proto, c, m, 600),
                                                    tag=ctx.tag(server_name, ep_name, proto, c, m, "probe")))
                    ctx.results.add(row)
        finally:
            server.stop()


def groups(n):
    """split n connections over loopback addresses, CONNS_PER_ADDRESS each"""
    k = math.ceil(n / CONNS_PER_ADDRESS)
    return [(f"127.0.0.{i + 1}", n // k + (1 if i < n % k else 0)) for i in range(k)]


def suite_connections(ctx):
    """For each N: N mostly idle connections (each sends a request every
    --idle-interval seconds, with oha at a fixed rate), and meanwhile:
    memory, the latency of a new connection, and a hot load beside them.
    Then N connections all as fast as they can (wrk)."""
    a, t = ctx.args, ctx.t
    ep = ENDPOINTS["plaintext"]
    for server_name in a.servers:
        server = Server(ctx, server_name, ["--max-connections", str(max(a.connections) + 1000)])
        try:
            check(server, ep)
            url = server.url(ep["path"])
            base = dict(suite="connections", rep=ctx.rep, server=server_name, endpoint="plaintext",
                        protocol="h1", streams=1)
            log(f"{server_name}: warmup {t['warmup']}s")
            run_client(ctx, wrk_argv(ctx, url, a.hot, t["warmup"]), tag=ctx.tag(server_name, "warmup"))

            # the reference: the hot load alone, and memory without connections
            row = dict(base, client="wrk", phase="hot-alone", connections=a.hot, open_connections=0)
            row.update(measure(ctx, server, wrk_argv(ctx, url, a.hot, t["duration"]), parse_wrk,
                               tag=ctx.tag(server_name, "hot-alone")))
            ctx.results.add(row)
            wait_closed(server, 0, quiet=True)
            baseline = server.probe()
            fds0 = server.open_fds()
            ctx.results.add(dict(base, client="-", phase="baseline", connections=0, open_connections=0, **baseline))

            for n in a.connections:
                # open n connections, each sending a request every idle_interval seconds
                t0 = time.time()
                idle = [spawn_client(ctx, ["oha", "--no-tui", "--output-format", "json", "-c", str(k),
                                           "-q", str(max(1, round(k / a.idle_interval))), "--latency-correction",
                                           "-z", "3600s", server.url(ep["path"], host)],
                                     tag=ctx.tag(server_name, n, "idle", host))
                        for host, k in groups(n)]
                while server.open_fds() - fds0 < n * 0.99 and time.time() - t0 < 120:
                    time.sleep(0.2)
                connect_s = round(time.time() - t0, 2)
                open_conns = server.open_fds() - fds0
                log(f"{server_name}: {open_conns} connections open after {connect_s}s")
                time.sleep(max(1, t["settle"]))

                s0 = server.snapshot()
                mem = server.probe()
                new_conn = new_connection_latency(ctx, server, ep)
                # a hot load beside the idle connections
                row = dict(base, client="wrk", phase="hot+idle", connections=a.hot, open_connections=open_conns)
                row.update(measure(ctx, server, wrk_argv(ctx, url, a.hot, t["duration"]), parse_wrk,
                                   tag=ctx.tag(server_name, n, "hot+idle")))
                ctx.results.add(row)
                s1 = server.snapshot()

                idle_res = [parse_oha(stop_client(p)) for p in idle]
                row = dict(base, client="oha", phase="idle", connections=n, open_connections=open_conns,
                           connect_s=connect_s, **mem, **new_conn, **merge(idle_res))
                window = server.window(s0, s1, None)
                row.update({k: window[k] for k in ("rss_peak_mb", "rss_mean_mb", "threads") if k in window})
                ctx.results.add(row)
                wait_closed(server, fds0)

                # all n connections as fast as they can
                row = dict(base, client="wrk", phase="saturated", connections=n)
                tags = [ctx.tag(server_name, n, "saturated", host) for host, _ in groups(n)]
                s0 = server.snapshot()
                ps = [spawn_client(ctx, wrk_argv(ctx, server.url(ep["path"], host), k, t["duration"]), tag=tag)
                      for (host, k), tag in zip(groups(n), tags)]
                outs = []
                for p in ps:
                    p.wait()
                    outs.append(read(p.log_path))
                s1 = server.snapshot()
                res = merge([parse_wrk(o) for o in outs])
                row.update(res)
                row.update(server.window(s0, s1, res["requests"]))
                ctx.results.add(row)
                wait_closed(server, fds0)
        finally:
            server.stop()


def wait_closed(server, fds0, timeout=60, quiet=False):
    """until the clients' connections are closed: down to fds0 open files,
    or, with quiet, until the count stops changing"""
    t0 = time.time()
    last = -1
    while time.time() - t0 < timeout:
        n = server.open_fds()
        if (quiet and n == last) or (not quiet and n <= fds0 + 10):
            return
        last = n
        time.sleep(0.5)


def new_connection_latency(ctx, server, ep, n=20):
    """time to connect and get a response on a fresh connection"""
    times = []
    for _ in range(n):
        out = subprocess.run(client_cmd(ctx, ["curl", "-s", "-o", "/dev/null", "-w", "%{time_total}",
                                              server.url(ep["path"])]), capture_output=True, text=True).stdout
        try:
            times.append(float(out) * 1000)
        except ValueError:
            pass
    if not times:
        return {}
    return dict(new_conn_p50_ms=round(statistics.median(times), 3), new_conn_max_ms=round(max(times), 3))


def parse_oha(out):
    j = json.loads(out[out.index("{"):])
    s, p = j["summary"], j.get("latencyPercentiles") or {}
    ok = sum((j.get("statusCodeDistribution") or {}).values())
    ms = lambda v: round(v * 1000, 3) if v is not None else None
    return dict(requests=ok, rps=round(s.get("requestsPerSec") or 0), duration_s=round(s.get("total") or 0, 2),
                errors=sum((j.get("errorDistribution") or {}).values()),
                lat_mean_ms=ms(s.get("average")), lat_p50_ms=ms(p.get("p50")), lat_p90_ms=ms(p.get("p90")),
                lat_p99_ms=ms(p.get("p99")), lat_p999_ms=ms(p.get("p99.9")), lat_max_ms=ms(s.get("slowest")))


def merge(results):
    """combine the results of clients run side by side: counts and rates
    add up; for percentiles, the worst client's"""
    if len(results) == 1:
        return results[0]
    out = dict(requests=sum(r["requests"] for r in results), rps=sum(r["rps"] for r in results),
               errors=sum(r["errors"] for r in results), duration_s=max(r["duration_s"] for r in results))
    total = out["requests"] or 1
    out["lat_mean_ms"] = round(sum((r["lat_mean_ms"] or 0) * r["requests"] for r in results) / total, 3)
    for k in ("lat_p50_ms", "lat_p90_ms", "lat_p99_ms", "lat_p999_ms", "lat_max_ms"):
        vals = [r[k] for r in results if r.get(k) is not None]
        out[k] = max(vals) if vals else None
    return out


# ---------------------------------------------------------------------------
# Report


def load_rows(paths):
    rows = []
    for p in paths:
        with open(p) as f:
            rows.extend(csv.DictReader(f))
    return rows


def num(v):
    try:
        return float(v)
    except (TypeError, ValueError):
        return None


def med(rows, key):
    vals = [num(r.get(key)) for r in rows]
    vals = [v for v in vals if v is not None]
    return statistics.median(vals) if vals else None


def fmt(v, digits=0):
    if v is None:
        return "–"
    if digits == 0:
        return f"{v:,.0f}"
    return f"{v:,.{digits}f}"


def spread(rows, key):
    vals = [num(r.get(key)) for r in rows]
    vals = [v for v in vals if v]
    if len(vals) < 2:
        return ""
    return f" ±{(max(vals) - min(vals)) / 2 / statistics.median(vals) * 100:.0f}%"


def table(header, lines):
    out = ["| " + " | ".join(header) + " |", "|" + "---|" * len(header)]
    out += ["| " + " | ".join(l) + " |" for l in lines]
    return "\n".join(out) + "\n"


def group(rows, *keys):
    out = {}
    for r in rows:
        out.setdefault(tuple(r[k] for k in keys), []).append(r)
    return out


def ordered(values, key=num):
    return sorted(set(values), key=lambda v: (key(v) is None, key(v) or 0, v))


def report_requests(rows, title):
    out = [f"## {title}\n"]
    servers = list(dict.fromkeys(r["server"] for r in rows))
    by = group(rows, "endpoint", "connections", "server")
    flagged = [r for r in rows if r.get("flags")]
    for ep in dict.fromkeys(r["endpoint"] for r in rows):
        conns = ordered(r["connections"] for r in rows if r["endpoint"] == ep)
        out.append(f"### {ep}\n")
        out.append("Requests per second (CPU µs per request, bytes allocated per request):\n")
        lines = []
        for c in conns:
            line = [c]
            for s in servers:
                rs = by.get((ep, c, s), [])
                line.append(f"{fmt(med(rs, 'rps'))}{spread(rs, 'rps')} ({fmt(med(rs, 'cpu_us_per_req'), 1)} µs, "
                            f"{fmt(med(rs, 'alloc_bytes_per_req'))} B)" if rs else "–")
            lines.append(line)
        out.append(table(["connections", *servers], lines))
        out.append("\nLatency p50 / p99 / p99.9 / max (ms):\n")
        lines = [[c] + [" / ".join(fmt(med(by.get((ep, c, s), []), k), 2) for k in
                                   ("lat_p50_ms", "lat_p99_ms", "lat_p999_ms", "lat_max_ms"))
                        if by.get((ep, c, s)) else "–" for s in servers] for c in conns]
        out.append(table(["connections", *servers], lines))
        if any(med(by.get((ep, c, s), []), "heap_live_mb") is not None for c in conns for s in servers):
            out.append("\nMemory (MB): peak RSS / live heap after GC / JVM memory outside the heap:\n")
            lines = [[c] + [" / ".join(fmt(med(by.get((ep, c, s), []), k), 1) for k in
                                       ("rss_peak_mb", "heap_live_mb", "nonheap_mb"))
                            if by.get((ep, c, s)) else "–" for s in servers] for c in conns]
            out.append(table(["connections", *servers], lines))
        out.append("")
    if flagged:
        out.append("Flagged measurements:\n")
        out.append(table(["server", "endpoint", "connections", "flags", "errors", "client CPU"],
                         [[r["server"], r["endpoint"], r["connections"], r["flags"], r["errors"], r["client_cpu_util"]]
                          for r in flagged]))
    return "\n".join(out)


def report_overhead(rows):
    out = [report_requests(rows, "keg on httpd against bare httpd")]
    by = group(rows, "endpoint", "connections", "server")
    eps = list(dict.fromkeys(r["endpoint"] for r in rows))
    conns = ordered(r["connections"] for r in rows)
    out.append("### keg's cost over bare httpd\n")
    out.append("Per endpoint and connection count: throughput of keg relative to httpd, and the extra CPU "
               "and allocation per request. Without an httpd counterpart (session), relative to keg's plaintext.\n")
    lines = []
    for ep in eps:
        for c in conns:
            k = by.get((ep, c, "keg"), [])
            h = by.get((ep, c, "httpd"), []) or by.get(("plaintext", c, "keg"), [])
            if not k or not h:
                continue
            ratio = (med(k, "rps") or 0) / (med(h, "rps") or 1)
            dcpu = (med(k, "cpu_us_per_req") or 0) - (med(h, "cpu_us_per_req") or 0)
            dalloc = (med(k, "alloc_bytes_per_req") or 0) - (med(h, "alloc_bytes_per_req") or 0)
            lines.append([ep, c, f"{ratio * 100:.0f}%", f"{dcpu:+.1f}", f"{dalloc:+,.0f}"])
    out.append(table(["endpoint", "connections", "keg / httpd req/s", "Δ CPU µs/req", "Δ bytes/req"], lines))
    return "\n".join(out)


def report_http2(rows):
    out = ["## HTTP/2 against HTTP/1.1 (h2load)\n"]
    servers = list(dict.fromkeys(r["server"] for r in rows))
    by = group(rows, "endpoint", "protocol", "connections", "streams", "server")
    for ep in dict.fromkeys(r["endpoint"] for r in rows):
        out.append(f"### {ep}\n")
        out.append("Requests per second (CPU µs per request) and latency p50 / p99 (ms):\n")
        points = list(dict.fromkeys((r["protocol"], r["connections"], r["streams"]) for r in rows if r["endpoint"] == ep))
        lines = []
        for p in points:
            line = [p[0], p[1], p[2], str(int(p[1]) * int(p[2]))]
            for s in servers:
                rs = by.get((ep, *p, s), [])
                line.append(f"{fmt(med(rs, 'rps'))} ({fmt(med(rs, 'cpu_us_per_req'), 1)} µs) "
                            f"{fmt(med(rs, 'lat_p50_ms'), 2)} / {fmt(med(rs, 'lat_p99_ms'), 2)}" if rs else "–")
            lines.append(line)
        out.append(table(["protocol", "connections", "streams", "in flight", *servers], lines))
        out.append("")
    return "\n".join(out)


def report_connections(rows):
    out = ["## Many connections\n"]
    for s in dict.fromkeys(r["server"] for r in rows):
        rs = [r for r in rows if r["server"] == s]
        base = [r for r in rs if r["phase"] == "baseline"]
        alone = [r for r in rs if r["phase"] == "hot-alone"]
        out.append(f"### {s}\n")
        out.append(f"Without connections: RSS {fmt(med(base, 'rss_after_gc_mb'), 1)} MB, live heap "
                   f"{fmt(med(base, 'heap_live_mb'), 1)} MB, outside the heap {fmt(med(base, 'nonheap_mb'), 1)} MB. "
                   f"Hot load alone ({alone[0]['connections'] if alone else '?'} connections): "
                   f"{fmt(med(alone, 'rps'))} req/s, p99 {fmt(med(alone, 'lat_p99_ms'), 2)} ms.\n")
        lines = []
        for n in ordered(r["connections"] for r in rs if r["phase"] == "idle"):
            idle = [r for r in rs if r["phase"] == "idle" and r["connections"] == n]
            hot = [r for r in rs if r["phase"] == "hot+idle" and r["open_connections"] in {i["open_connections"] for i in idle}]
            sat = [r for r in rs if r["phase"] == "saturated" and r["connections"] == n]
            opened = med(idle, "open_connections") or 0
            per = lambda k: (med(idle, k) - med(base, k)) * 1024 / opened if opened and med(idle, k) is not None and med(base, k) is not None else None
            sat_rps = med(sat, "rps")
            little = float(n) / sat_rps * 1000 if sat_rps else None
            lines.append([
                n, fmt(opened), fmt(med(idle, "connect_s"), 1),
                f"{fmt(per('rss_after_gc_mb'), 1)} / {fmt(per('heap_live_mb'), 1)} / {fmt(per('nonheap_mb'), 1)}",
                f"{fmt(med(idle, 'lat_p50_ms'), 2)} / {fmt(med(idle, 'lat_p99_ms'), 2)}",
                f"{fmt(med(idle, 'new_conn_p50_ms'), 2)} / {fmt(med(idle, 'new_conn_max_ms'), 2)}",
                f"{fmt(med(hot, 'rps'))} / {fmt(med(hot, 'lat_p99_ms'), 2)}",
                f"{fmt(sat_rps)} / {fmt(med(sat, 'lat_mean_ms'), 1)} ({fmt(little, 1)}) / {fmt(med(sat, 'lat_p999_ms'), 1)}",
                " ".join(sorted({r['flags'] for r in idle + hot + sat if r.get('flags')})),
            ])
        out.append(table(["N", "open", "connect s", "per connection kB: RSS / heap / outside heap",
                          "idle requests p50 / p99 ms", "new connection p50 / max ms",
                          "hot load beside: req/s / p99 ms",
                          "all N busy: req/s / mean ms (Little) / p99.9 ms", "flags"], lines))
        out.append("")
    return "\n".join(out)


def report(dirs):
    for d in dirs:
        d = Path(d)
        rows = load_rows([d / "results.csv"])
        meta = json.loads(read(d / "meta.json", "{}") or "{}")
        parts = [f"# Load test results: {d.name}\n",
                 f"{meta.get('host', '?')}, {meta.get('cpu', '?')}, governor {meta.get('governor', '?')}, "
                 f"{'quick (not authoritative)' if meta.get('quick') else 'full'} run: {meta.get('timing')}. "
                 f"Server CPUs {meta.get('server_cpus')}, client CPUs {meta.get('client_cpus')}. "
                 f"Medians over repetitions (±: half the range, relative).\n"]
        for suite, rs in group(rows, "suite").items():
            suite = suite[0]
            if suite == "throughput":
                parts.append(report_requests(rs, "Throughput"))
            elif suite == "overhead":
                parts.append(report_overhead(rs))
            elif suite == "http2":
                parts.append(report_http2(rs))
            elif suite == "connections":
                parts.append(report_connections(rs))
        (d / "summary.md").write_text("\n".join(parts))
        print("\n".join(parts))


# ---------------------------------------------------------------------------
# Main


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("suite", choices=[*SUITES, "all", "report"])
    p.add_argument("dirs", nargs="*", help="report: results directories")
    p.add_argument("--quick", action="store_true", help="short runs, one repetition: rough numbers only")
    p.add_argument("--jar", default=str(HERE.parents[1] / "out/bench/loadtest/assembly.dest/out.jar"))
    p.add_argument("--out", default="results", help="where results directories are created")
    p.add_argument("--label", default="", help="recorded in meta.json, e.g. the commit")
    p.add_argument("--servers", type=lambda s: s.split(","))
    p.add_argument("--endpoints", type=lambda s: s.split(","))
    p.add_argument("--connections", type=lambda s: [int(x) for x in s.split(",")])
    p.add_argument("--points", type=lambda s: [(q, int(c), int(m)) for q, c, m in (x.split(":") for x in s.split(","))],
                   help="http2: protocol:connections:streams points, e.g. h2:1:100,h2:16:16")
    p.add_argument("--warmup", type=int)
    p.add_argument("--settle", type=int)
    p.add_argument("--duration", type=int)
    p.add_argument("--reps", type=int)
    p.add_argument("--no-probe", dest="probe", action="store_false", help="skip the memory probes")
    p.add_argument("--hot", type=int, default=256, help="connections: connections of the hot load")
    p.add_argument("--idle-interval", type=float, default=10, help="connections: seconds between requests of an idle connection")
    p.add_argument("--server-cpus", default="0-5,12-17", help="taskset list: one CCD of a 5900X")
    p.add_argument("--client-cpus", default="6-11,18-23", help="taskset list: the other CCD")
    p.add_argument("--java-opt", dest="java_opts", action="append",
                   default=["-XX:NativeMemoryTracking=summary", "--enable-native-access=ALL-UNNAMED"])
    a = p.parse_args()

    if a.suite == "report":
        report(a.dirs)
        return

    timing = dict(TIMINGS["quick" if a.quick else "full"])
    for k in ("warmup", "settle", "duration", "reps"):
        if getattr(a, k) is not None:
            timing[k] = getattr(a, k)
    if not Path(a.jar).exists():
        sys.exit(f"no jar at {a.jar}: build it with ./mill show bench.loadtest.assembly, or pass --jar")
    missing = [t for t in ("wrk", "oha", "h2load", "taskset", "jcmd", "curl") if not shutil.which(t)]
    if missing:
        sys.exit(f"not on the PATH: {', '.join(missing)}")

    suites = list(SUITES) if a.suite == "all" else [a.suite]
    stamp = time.strftime("%Y%m%d-%H%M%S")
    out = Path(a.out) / f"{stamp}-{a.suite}{'-quick' if a.quick else ''}"
    out.mkdir(parents=True)
    raise_nofile()
    explicit = {k: getattr(a, k) for k in ("servers", "endpoints", "connections", "points")}
    probe = a.probe
    meta = metadata(a, timing)
    (out / "meta.json").write_text(json.dumps(meta, indent=2))
    log(f"results in {out}; governor: {meta['governor']}")
    if meta["governor"] != "performance":
        log("warning: the CPU frequency governor is not 'performance'")

    ctx = Context(a, timing, out)
    try:
        for rep in range(timing["reps"]):
            ctx.rep = rep
            for suite in suites:
                # each suite has its own defaults, unless given
                d = dict(DEFAULTS[suite], **(QUICK[suite] if a.quick else {}))
                for k in ("servers", "endpoints", "connections", "points"):
                    setattr(a, k, explicit[k] or d.get(k))
                a.probe = probe and d.get("probe", True)
                if a.servers:
                    a.servers = list(a.servers)
                    # interleave servers across repetitions
                    a.servers = a.servers[rep % len(a.servers):] + a.servers[:rep % len(a.servers)]
                log(f"== {suite}, repetition {rep + 1}/{timing['reps']}")
                if suite in ("throughput", "overhead"):
                    suite_requests(ctx, suite)
                elif suite == "http2":
                    suite_http2(ctx)
                elif suite == "connections":
                    suite_connections(ctx)
    except KeyboardInterrupt:
        log("interrupted")
    finally:
        ctx.results.f.close()
    report([out])


if __name__ == "__main__":
    main()
