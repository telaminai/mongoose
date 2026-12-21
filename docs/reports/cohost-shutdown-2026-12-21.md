# Mongoose co-hosting shutdown qualification

The candidate is `f7afe63` on `design/cohost-isolation`. Its production tree
`f582e5b0a2c594fff1765e131dc70e374388a657` matches `ee72365`. Develop was
`b807df2`. Runs used Corretto 21.0.10 and offline Maven in isolated copies.

## Review and regression tests

Three independent read-only reviews covered ordinary compatibility, activation
and registration, and staging ownership and reader readiness. Follow-up checks
covered the corrections to failed strict registration, retained publisher identity,
private reservation cleanup, control death and refusal retries.

| Suite | Passed | Skipped |
| --- | ---: | ---: |
| Candidate default | 1,470 | 17 |
| Unmodified develop tests against candidate production | 1,369 | 15 |
| Selected 1.1.4 tests from `ba189b6` | 420 | 0 |
| Final focused regression suite | 97 | 2 |

The default run preceded two test refinements. The focused run included both
the failed feed alias assertions and the position probe. An initial position
probe raced startup. The corrected probe publishes on the feed owner after
startup and passed three additional runs. It checks that an ordinary blocked
reader is released by stop and an unrelated processed position commits once.
Two restored tests are disabled because ordinary feed removal can still cause a
second stop on develop and the candidate. General replacement remains deferred.

## Shutdown storms

Each row covers 20 cycles with synthetic traffic and seed `90672295489708`.
The harness uses 300–799 ms deadlines and injects blocking callbacks and races.
Every incomplete first attempt completed on retry. The maximum overrun is
reported for transparency. These runs do not establish a latency bound.

| Test | Complete first try | Complete on retry | Max first attempt overrun |
| --- | ---: | ---: | ---: |
| Develop with original test | 0 | 20 | 62 ms |
| Candidate with original test | 0 | 20 | 51 ms |
| Candidate ordinary | 0 | 20 | 143 ms |
| Candidate co-hosted strings | 7 | 13 | 6 ms |
| Candidate co-hosted buffers | 7 | 13 | 19 ms |

The pooled run acquired 4,911,495 buffers. Producers released the 20 refused
offers. Of 4,911,475 accepted inputs, 4,502,958 reached a publication attempt
and 408,517 were discarded in staging. The pool recorded 4,911,495 resets,
zero ownership errors and all 1,241,499 created instances available across
the cycles. Queue targets reported 4,035,593 drops. A publication attempt can
have multiple targets. The counts establish reference accounting for this run
and do not imply lossless delivery.

Run the pooled case with Java 21 from the repository root.

```sh
mvn -o -q -Dmaven.test.redirectTestOutputToFile=true -Dmongoose.soak=false \
  -Dmongoose.stress=true -Dmongoose.stress.cohost=true -Dmongoose.stress.pooled=true \
  -Dmongoose.stress.seed=90672295489708 -Dmongoose.stress.shutdown.cycles=20 \
  -Dtest=ShutdownStormStressTest test
```

Omit the pooled property for strings. Omit both co-hosting and pooling for
ordinary groups. Performance qualification and a multi-hour soak remain open.
