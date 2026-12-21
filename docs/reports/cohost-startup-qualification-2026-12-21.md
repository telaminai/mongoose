# Managed feed startup and shutdown qualification

## Short run on 8d5842a

Corretto 21.0.10 and offline Maven in isolated copies. Four of six targeted cases failed against 6b297b4 before the fixes. The co-hosted file lost its startup records, the dedicated strict feed delivered only the live event, and two mailbox refusal cases allowed ordinary reuse of a fenced source.

The nine focused suites passed 117 tests. Two ordinary double-stop tests remain disabled for inherited behaviour. Both shutdown stress tests passed with the first seed below. All 20 cycles finished, 13 on retry. The largest first-attempt overrun was 16 ms.

| Counter | Total |
|---|---:|
| Acquisitions and resets, each | 7,563,753 |
| Refused offers | 20 |
| Accepted | 7,563,733 |
| Publication attempts | 7,248,126 |
| Staging discards | 315,607 |
| Target queue drops | 6,069,056 |
| Ownership errors | 0 |

## Proposed campaign on a separate machine

Use a fresh Mongoose clone, Java 21 and a populated Maven cache. Keep at least 12 GiB free throughout, monitoring both checkout and temporary storage. Use an isolated host with synthetic traffic. Run the following in a Bash script from the clone root. Allow four hours plus preflight, 100 pooled cycles and teardown. The soak harness caps each invocation at two hours.

```bash
set -e
git fetch origin design/cohost-isolation
git switch --detach 8d5842a5840e01361268d6e17c2c6c2656e9cbe0
test "$(git rev-parse HEAD:src)" = f4c048c298a79f94e6ec49a97cc0f29d29847d46
out=$(mktemp -d "$PWD/qualification.XXXXXXXX")
mvn -version > "$out/environment.txt"
run_case() {
  name=$1
  shift
  mkdir "$out/$name"
  status_code=0
  mvn -o -q -Dmaven.test.redirectTestOutputToFile=true "$@" test > "$out/$name/build.log" 2>&1 || status_code=$?
  mv target/surefire-reports "$out/$name/"
  test "$status_code" = 0
}
run_case preflight -Dmongoose.soak=false -Dmongoose.stress=false \
  -Dtest=CachedStartupStatusReplacementTest,FileEventSourceReadStrategyTest,FeedDeliveryStopOrderTest,CoHostedServiceGroupTest,GuestDispatchTest,StagedInputDiscardTest,InMemoryEventSourceTest,CoHostRegressionTest,OrdinarySourceShutdownTest
for seed in 90672295489708 90672295489709 90672295489710 90672295489711 90672295489712
do
  run_case "pool-$seed" -Dtest=ShutdownStormStressTest -Dmongoose.soak=false \
    -Dmongoose.stress=true -Dmongoose.stress.cohost=true -Dmongoose.stress.pooled=true \
    -Dmongoose.stress.shutdown.cycles=20 -Dmongoose.stress.seed="$seed"
done
for shared in false true
do
  run_case "overload-$shared" -Dtest=ControlPlaneSoakTest -Dmongoose.soak=true \
    -Dmongoose.soak.seconds=7200 -Dmongoose.soak.seed=20261221 \
    -Dmongoose.soak.overload=true -Dmongoose.stress.cohost="$shared"
done
```

Inspect each archived Surefire XML and output file. Require the preflight counts above, two executed tests and 20 pooled cycles per seed, and one executed test in each soak. Reject missing evidence, unexpected skips, test failures, unresolved shutdown, leaked server threads, incomplete audit or ownership errors. Check every cycle after quiescence for equal acquisitions and resets, created and available objects, and accepted inputs equal to publication attempts plus staging discards. Track retries and deadline overruns separately. Target drops can occur after publication and depend on fan-out. These counts cannot establish delivery.

Compare ordinary and co-hosted progress, queue drops, shutdown times, heap and GC under matching seeds. Record hardware, JVM flags and disk usage. Preserve the first failure and thread dump on a stall. Matching seeds do not guarantee matching schedules.

The two soaks exercise control churn with in-memory messages. Only the shutdown storm uses pooled buffers. Continuous pooled traffic with strict draining, file replay and registration refusal under load needs a separate workload before claiming that coverage. No multi-hour runs or full-suite reruns are included in the short results.
