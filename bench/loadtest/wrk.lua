-- Request and report for wrk and wrk2, set up by run.py through the
-- environment:
--
--   BENCH_METHOD   request method, GET by default
--   BENCH_BODY     request body
--   BENCH_HEADERS  extra headers, one "name: value" per line
--
-- At the end, a line starting with "BENCH " holds the results as JSON. The
-- latencies are in microseconds; wrk2's are corrected for coordinated
-- omission.

-- in init: wrk2 runs the script's top level before `wrk` is defined
function init(args)
  wrk.method = os.getenv("BENCH_METHOD") or "GET"
  local body = os.getenv("BENCH_BODY")
  if body and #body > 0 then wrk.body = body end
  for name, value in (os.getenv("BENCH_HEADERS") or ""):gmatch("([^:\n]+):%s*([^\n]*)") do
    wrk.headers[name] = value
  end
end

function done(summary, latency, requests)
  local e = summary.errors
  io.write(string.format(
    'BENCH {"requests": %d, "duration_us": %d, "bytes": %d, ' ..
    '"errors_connect": %d, "errors_read": %d, "errors_write": %d, "errors_status": %d, "errors_timeout": %d, ' ..
    '"lat_mean_us": %.1f, "lat_max_us": %.0f, "lat_p50_us": %.0f, "lat_p90_us": %.0f, "lat_p99_us": %.0f, "lat_p999_us": %.0f}\n',
    summary.requests, summary.duration, summary.bytes,
    e.connect, e.read, e.write, e.status, e.timeout,
    latency.mean, latency.max, latency:percentile(50), latency:percentile(90),
    latency:percentile(99), latency:percentile(99.9)))
end
