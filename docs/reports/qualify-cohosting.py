#!/usr/bin/env python3
"""Run from a clean scratch checkout with Java 21 and an offline Maven cache."""
import os
import re
import shutil
import signal
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path.cwd()
BASE = "b807df2c9f7ff61148cc9cd69a0a325d0bd0dced"
CANDIDATE = "25a64536c231d5edbc37d4fde0469f40c897b731"
TREE = "594a0fb64975a3984f7d8f6e61bbce6cf94b9b71"
OUT = Path(sys.argv[1]).resolve()
OUT.mkdir(parents=True, exist_ok=False)
LOG = OUT / "status.log"


def record(text):
    with LOG.open("a") as file:
        print(time.strftime("%Y-%m-%d %H:%M:%S"), text, file=file)
    print(text, flush=True)


def disk():
    free = shutil.disk_usage(OUT).free
    if free < 13 * 1024**3:
        raise RuntimeError("disk guard at 13 GiB, preserving 12 GiB reserve")
    return free


def git(*args):
    return subprocess.check_output(["git", *args], text=True).strip()


def export(revision, name):
    path = OUT / name
    path.mkdir()
    archive = OUT / (name + ".tar")
    subprocess.run(["git", "archive", "-o", archive, revision], check=True)
    subprocess.run(["tar", "-xf", archive, "-C", path], check=True)
    archive.unlink()
    return path


failed = []


def run(path, name, tests, count, seconds=300, **props):
    record(f"BEGIN {name} free={disk()}")
    case = OUT / name
    case.mkdir()
    args = ["mvn", "-o", "-q", "-Dmaven.test.redirectTestOutputToFile=true",
            "-Dtest=" + tests, *["-Dmongoose." + k + "=" + str(v) for k, v in props.items()], "test"]
    (case / "args.txt").write_text("\n".join(args))
    deadline = time.monotonic() + seconds
    reports = path / "target/surefire-reports"
    if reports.exists():
        raise RuntimeError("unarchived test evidence")
    with (case / "build.log").open("w") as log:
        proc = subprocess.Popen(args, cwd=path, stdout=log, stderr=subprocess.STDOUT, start_new_session=True)
        try:
            while proc.poll() is None:
                disk()
                if time.monotonic() > deadline:
                    raise TimeoutError(name)
                time.sleep(2)
        finally:
            if proc.poll() is None:
                os.killpg(proc.pid, signal.SIGTERM)
                try:
                    proc.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    os.killpg(proc.pid, signal.SIGKILL)
    if reports.exists():
        reports = reports.rename(case / "reports")
    xml = [ET.parse(f).getroot() for f in reports.glob("TEST-*.xml")]
    totals = tuple(sum(int(s.attrib[k]) for s in xml) for k in ("tests", "failures", "errors", "skipped"))
    ok = proc.returncode == 0 and totals == (count, 0, 0, 0)
    if name.startswith("storm-") and ok:
        content = next(reports.glob("*Storm*output.txt")).read_text()
        cycles = re.findall(r"^cycle +\d+ .*", content, re.M)
        retries = sum("incomplete" in line for line in cycles)
        long = sum(int(re.search(r"timeout=(\d+)ms", line)[1]) >= 5000 for line in cycles)
        ok = len(cycles) == 20 and long == 2
        record(f"{name} first={len(cycles)-retries} retries={retries} long_deadlines={long}")
    if not ok:
        failed.append(name)
    record(f"{'PASS' if ok else 'FAIL'} {name} counts={totals} returncode={proc.returncode} free={disk()}")


def main():
    disk()
    if git("rev-parse", CANDIDATE + ":src") != TREE or git("merge-base", CANDIDATE, BASE) != BASE:
        raise RuntimeError("revision mismatch")
    version = subprocess.check_output(["mvn", "-v"], text=True)
    if "Java version: 21." not in version:
        raise RuntimeError("Java 21 required")
    record(f"source={CANDIDATE} tree={TREE} base={BASE}\n{version}")
    candidate = export(CANDIDATE, "candidate")
    baseline = export(BASE, "develop")
    test = Path("src/test/java/com/telamin/mongoose/dutycycle/OrdinarySourceShutdownTest.java")
    source = (candidate / test).read_text()
    # Reuse the identical A1 fixture and method with only develop APIs.
    start = source.index("    @Test\n    void slowFeedOnlyClose")
    end = source.index("    @Test", start + 5)
    fixture = source[:source.index("    @Test")] + source[start:end] + "}\n"
    (baseline / test).write_text(fixture)
    a1 = "OrdinarySourceShutdownTest#slowFeedOnlyCloseCannotConsumeMixedRemovalBudget"
    run(baseline, "ordinary-develop", a1, 1)
    run(candidate, "ordinary-candidate", a1, 1)
    scenarios = ("CoHostedServiceGroupTest#stopInsideKeyedCompletionStillDrains+pooledBacklogDuringFailure"
                 "+appendedBootRecordsSurviveRestart+stopDuringStartupDrainsAcceptedInputOnceReadersAreActive"
                 "+interruptedStrictOwnerCannotReportCleanShutdown+competingRegistrationsCannotLoseAnAcceptedFeedOnMailboxRefusal"
                 "+queuedOrdinarySourceCannotAcquireASecondManagedOwner+pendingManagedClaimRejectsOrdinaryAlias"
                 "+aTerminatedCoHostedGroupIsDetachedAndClosedAndTheProcessorGroupRunsOn")
    for i in range(3):
        run(candidate, f"lifecycle-{i}", scenarios, 14, qualification="true",
            **{"qualification.startupItems": 512})
    for seed in range(90672295489708, 90672295489713):
        run(candidate, f"storm-{seed}", "ShutdownStormStressTest", 2, stress="true",
            **{"stress.pooled": "true", "stress.cohost": "true", "stress.seed": seed,
               "stress.shutdown.cycles": 20, "stress.shutdown.longDeadlines": "true"})
    if failed:
        record(f"STOP preflight failures={failed}")
        return 1
    run(candidate, "delivery", "PooledDeliverySoakTest", 1, seconds=4600,
        **{"pooled.delivery": "true", "pooled.seconds": 3600})
    for shared in ("false", "true"):
        run(candidate, "overload-" + shared, "ControlPlaneSoakTest", 1, seconds=9200, soak="true",
            **{"soak.seconds": 7200, "soak.seed": 20261221, "soak.overload": "true", "stress.cohost": shared})
    record(f"DONE failures={failed}")
    return int(bool(failed))


if __name__ == "__main__":
    sys.exit(main())
