# Managed feed startup and shutdown qualification

## Candidate 25a6453

The campaign tests engineering commit `25a64536c231d5edbc37d4fde0469f40c897b731` and
`src` tree `594a0fb64975a3984f7d8f6e61bbce6cf94b9b71` against develop `b807df2`.
The driver exports clean copies into a new directory and checks the commit, tree
and merge base. Use a clone that includes both commits and this runbook.

## Local checks

Corretto 21.0.10 and offline Maven in isolated copies. The focused run passed
144 tests with eight skipped. The opt-in lifecycle matrix passed 14 cases.
The full default suite passed 1,488 tests with 20 skipped and no failures or errors.

On 5faa3af the ordinary mixed source stopped before its agent closed. Both
co-hosted and dedicated strict startup probes published zero of three accepted
items. The final tests require the correct close order and all three deliveries,
including completion of an additional keyed-only source. A separate latch probe
covers shutdown inside the keyed source's completion callback.

## Reproduction

Use a dedicated host with Python 3, Java 21 and a populated Maven cache.
Allow five hours plus preflight and teardown. Use a single filesystem for
the working directory, temporary files and results. The driver stops the
campaign if available space falls below 13 GiB to protect a 12 GiB reserve.

```bash
git fetch origin design/cohost-isolation develop
git switch --detach origin/design/cohost-isolation
python3 docs/reports/qualify-cohosting.py "$PWD/qualification-$(date +%s)"
```

| Phase | Required result |
|---|---|
| Ordinary differential | Same A1 test passes on develop and the candidate |
| Lifecycle | Three passes of 14 cases including interrupted owners, full mailbox, both admission orders, pooled failure, strict reply timeout, failure isolation, file append across restart and stop during startup |
| Pooled shutdown | Five fixed seeds, 20 cycles each, two deadlines above five seconds per seed. Report initial and retry completions separately |
| Sustained delivery | One hour of sequenced pooled input. Require every item delivered in order and reset, with zero drops, discards or ownership errors |
| Overload | Two hours each on ordinary and co-hosted groups using seed 20261221. Require complete audit, bounded shutdown, progress and no leaked threads |

Each invocation has its own Maven log, command arguments and Surefire XML.
Missing tests, skips, errors or failures fail the case. Preflight runs all cases
before deciding whether to launch the long runs. Inspect each seed's output for
acquisitions equal to resets, created equal to available, and accepted equal to
publication attempts plus staging discards after quiescence. Target queue drops
are per target. They do not measure delivered input. Inspect the soak samples for
stalls, queue behaviour and heap growth alongside retained audit history.
This is synthetic correctness qualification. It does not establish a production
latency bound or qualify a network plugin.

## Historical short run on 8d5842a

Corretto 21.0.10 and offline Maven in isolated copies. Four of six targeted cases failed against 6b297b4 before the fixes. The co-hosted file lost its startup records, the dedicated strict feed delivered only the live event, and two mailbox refusal cases allowed ordinary reuse of a fenced source.

The nine focused suites passed 117 tests. Two ordinary double-stop tests remain disabled for inherited behaviour. Both shutdown stress tests passed with the seed 90672295489708. All 20 cycles finished, 13 on retry. The largest first-attempt overrun was 16 ms.

| Counter | Total |
|---|---:|
| Acquisitions and resets, each | 7,563,753 |
| Refused offers | 20 |
| Accepted | 7,563,733 |
| Publication attempts | 7,248,126 |
| Staging discards | 315,607 |
| Target queue drops | 6,069,056 |
| Ownership errors | 0 |
