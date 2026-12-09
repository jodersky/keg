# Load tests

Whole servers under load, over real sockets, to answer:

1. **throughput**: how many requests per second bare httpd, Undertow and
   Netty (and optionally Helidon) serve at 1, 16, 256, 1024 and 4096 connections, at what latency,
   and with how much CPU and memory;
2. **connections**: how httpd (and the others, for reference) copes with
   10k to 50k open connections;
3. **overhead**: what keg costs on top of httpd, per framework feature;
4. **http2**: HTTP/2 against HTTP/1.1.

The JMH micro benchmarks are in `../jmh`.

## Layout

- `src/`: the servers under test, in one jar (`./mill show
  bench.loadtest.assembly`). Each is started with `java -jar out.jar <server>
  --port N` and prints `listening on ...` once it accepts connections:
  - `httpd`: bare httpd, a virtual thread per connection and per HTTP/2 stream.
    It also implements keg's feature endpoints by hand, to compare with keg.
  - `helidon`: Helidon's web server (4.x, formerly Níma), built like httpd:
    a virtual thread per connection and per HTTP/2 stream, blocking handlers.
    Helidon's defaults.
  - `undertow`: trivial handlers on the IO threads, request bodies read
    asynchronously, blocking work dispatched to the worker pool. Undertow's
    default thread counts.
  - `netty`: epoll, handlers on the event loop, blocking work offloaded to a
    virtual thread. Netty's default thread counts.
  - `keg`: keg on httpd, endpoints written as an application would.

  Each server is used the way it is meant to be, rather than all in the same
  way. Helidon, Undertow and Netty serve HTTP/2 with prior knowledge, as httpd does.
- `run.py`: the runner. Python 3.9+, standard library only. It starts each
  server, drives it with the clients, samples the server process and writes
  the results.
- `wrk.lua`: request setup and a JSON report for wrk.

## Endpoints

| endpoint | request | servers | measures |
|---|---|---|---|
| `plaintext` | `GET /plaintext` | all | the server alone: a 13 byte response |
| `echo` | `POST /echo`, 1 KiB | all | reading and writing a body |
| `wait` | `GET /wait` | all | a handler that blocks for 10 ms, like a database call |
| `params` | `GET /params/42/alice` | httpd, keg | path parameters |
| `query` | `GET /query?id=42&name=alice` | httpd, keg | query parameters |
| `json` | `POST /json` | httpd, keg | JSON parsed and written back (keg streams it: chunked) |
| `routes` | `GET /r57/42` | httpd, keg | one route among 100 more |
| `session` | `GET /session`, with a cookie | keg | a signed session cookie |

## Prerequisites

On the machine under test:

- Java 25, with `jcmd`;
- `wrk`, `oha` and `h2load` (Debian: `nghttp2-client`) on the `PATH`;
- `taskset` and `curl`.

The runner raises its open file limit to the hard limit, which must exceed the
connection count (Debian's default of 524288 is plenty). For more than about
28k connections, the clients connect to several loopback addresses
(127.0.0.1, 127.0.0.2, ...), 20k connections each.

## Running

Build the jar, and copy it with the runner to the machine under test:

```
./mill show bench.loadtest.assembly
scp out/bench/loadtest/assembly.dest/out.jar bench/loadtest/{run.py,wrk.lua} colossus:keg-bench/loadtest/
```

There, run a suite (`throughput`, `connections`, `overhead`, `http2`) or
`all`:

```
python3 run.py all --jar out.jar --label "$(git describe --always)"
python3 run.py throughput --quick --jar out.jar      # rough numbers, minutes
python3 run.py throughput --servers httpd --endpoints plaintext --connections 256
```

| option | default | |
|---|---|---|
| `--quick` | | fewer points (see `QUICK` in `run.py`), 2 s warmup, 3 s measured, one repetition: about 7 minutes for `all` |
| `--warmup`, `--settle`, `--duration` | 20, 5, 30 s | warmup per server and endpoint; a run before each measurement; the measurement |
| `--reps` | 3 | repetitions; servers are started afresh and interleaved |
| `--servers`, `--endpoints`, `--connections` | per suite | comma-separated |
| `--points` | per suite | http2 suite: `protocol:connections:streams` points, comma-separated, e.g. `h2:1:100,h2:16:16` |
| `--no-probe` | | skip the memory probe after each measurement |
| `--server-cpus`, `--client-cpus` | `0-5,12-17`, `6-11,18-23` | taskset lists: one CCD of the Ryzen 5900X each |
| `--java-opt` | NMT on | JVM options, repeatable; the heap is left to the JVM |
| `--hot`, `--idle-interval` | 256, 10 s | connections suite: the hot load, and how often an idle connection sends a request |

The comparison in the 0.4.0 release notes, plaintext only, about 55 minutes:

```
S=httpd,undertow,netty,helidon
T="--warmup 15 --settle 0 --duration 45 --jar out.jar"
python3 run.py throughput --servers $S --endpoints plaintext --connections 16,4096 $T --reps 3
python3 run.py http2 --servers $S --endpoints plaintext --points h2:1:100,h2:16:16 --no-probe $T --reps 3
python3 run.py connections --servers $S --connections 10000 $T --reps 1
```

A full `all` takes a few hours. `python3 run.py report <dir>` rewrites the
summary of a results directory.

Before a full run: set the `performance` CPU frequency governor (the runner
warns otherwise), and close what else runs.

## What is measured

For every measurement, besides the client's throughput and latency:

- **server CPU per request**: the server's CPU time over the measured window,
  divided by the requests. Once a server is saturated, throughput no longer
  tells servers apart, CPU per request still does.
- **allocation per request**: bytes allocated by all threads, from inside the
  JVM (`BENCH_STATS`, see `src/Stats.scala`).
- **client CPU**: utilization of the client's CPUs. Measurements above 90%
  are flagged `client-bound`: the client, not the server, may be the limit.
- **memory**: peak and mean RSS while measuring; then, with the same load
  running again, a probe: a full GC (`jcmd GC.run`), the live heap, and the
  JVM's memory outside the heap (native memory tracking: thread stacks,
  direct buffers, code, metaspace, GC structures).

The clients: `wrk` (HTTP/1.1, closed loop: each connection sends its next
request when the response arrives); `h2load` for the http2 suite, for both
protocols, so that they are compared with the same client; `oha` at a fixed
rate, with latency correction, for idle connections.

### connections

For each server, first the hot load alone (256 connections, wrk) and the
memory without connections. Then for each N:

1. N connections, each sending a request every 10 s: the time to open them,
   memory per connection (against the baseline), the latency of these
   requests, and the latency of a new connection (curl);
2. meanwhile, the hot load again: what N idle connections cost the busy ones;
3. then N connections all as fast as they can. Throughput should hold; the
   mean latency should be about N / throughput (Little's law). The tails show
   how fair the scheduling is.

With several clients side by side, the counts add up and the percentiles are
those of the worst client.

## Results

Each run writes `results/<time>-<suite>/`:

- `results.csv`: one line per measurement, see `COLUMNS` in `run.py`;
- `summary.md`: tables, medians over repetitions;
- `meta.json`: machine, governor, tool versions, configuration, the jar's
  hash;
- `logs/`: server output, JVM statistics and every client's raw output.

Only compare results from the same machine and configuration. Over loopback,
the kernel's network stack shares the machine with both sides: absolute
numbers are pessimistic, comparisons fair.
