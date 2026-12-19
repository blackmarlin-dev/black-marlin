# Request metrics overhead, 2026-12-19

What recording `http.server.requests` (ADR 0029) costs per request. Laptop numbers: for this
comparison on one machine only, not for publishing (benchmarks/README.md).

| Setting | Value |
| --- | --- |
| CPU | Intel(R) Core(TM) i9-9880H CPU @ 2.30GHz (a laptop that throttles when hot) |
| Cores | 16 |
| OS | Darwin 24.6.0 |
| Java | openjdk version "25.0.5.1" 2026-11-17 LTS |
| Load | oha 1.17.0, 64 connections, 20 s per scenario after 5 s warm-up, both engines |
| Before | `a55fafa^`, the commit before metrics in core |
| After | `3ebd317`, ADR 0029 complete |

## Throughput, alternating runs

The runs alternated before, after, before, after. Requests per second, mean of the two runs (each
run in brackets):

| Engine | Scenario | Before | After | Change |
| --- | --- | --- | --- | --- |
| helidon | plaintext | 71,782 (75,008, 68,556) | 54,285 (60,076, 48,494) | -24.4% |
| helidon | json | 65,770 (75,830, 55,710) | 47,102 (46,111, 48,094) | -28.4% |
| helidon | path-param | 63,944 (74,612, 53,277) | 42,442 (37,105, 47,780) | -33.6% |
| helidon | post-json | 57,065 (58,723, 55,407) | 46,888 (55,811, 37,966) | -17.8% |
| helidon | io-10ms | 5,406 (5,425, 5,388) | 5,398 (5,394, 5,401) | -0.2% |
| jdk | plaintext | 59,770 (53,211, 66,329) | 67,344 (70,233, 64,456) | +12.7% |
| jdk | json | 48,974 (47,749, 50,199) | 50,358 (47,784, 52,932) | +2.8% |
| jdk | path-param | 53,816 (56,352, 51,280) | 37,582 (40,596, 34,568) | -30.2% |
| jdk | post-json | 53,834 (53,537, 54,131) | 36,366 (42,589, 30,142) | -32.4% |
| jdk | io-10ms | 5,304 (5,297, 5,311) | 5,338 (5,330, 5,345) | +0.6% |

These don't measure the metrics: the same build differs by up to 27% between its two runs, and
some scenarios got faster. A single run of the "after" build on Helidon path-param, alone and with
JFR recording, gave 61,547 requests/s, against the 42,442 mean above.

## CPU share, from JFR

The direct measurement: the "after" build under the path-param load (64 connections, 15 s after
5 s warm-up) with `-XX:StartFlightRecording=settings=profile`, counting the execution samples whose
stack includes `MarlinApp.recordRequest` (everything the metrics do per request).

| Build | Helidon | JDK |
| --- | --- | --- |
| `3ebd317` | 2.12% of 2,836 samples | 1.92% of 2,183 samples |
| A plain map read before `computeIfAbsent`, one key list per lookup | 3.27% of 2,297 samples | 1.19% of 1,934 samples |
| Request timers found once per route (committed) | 1.40% of 2,429 samples | 0.68% of 2,063 samples |

Most of what was left before the last change was looking the timer up in two maps on every
request. The last change keeps each route's timers in an array by method and status class.

## Harness fixes

Two bugs in `run.sh` meant a run with load had never finished; only `--smoke` had been run:

- `$($smoke && echo -smoke)` returns 1 when `smoke` is false, which `set -e` treats as a failure.
- macOS's bash 3.2 treats an empty `"${args[@]}"` as unbound under `set -u`.
