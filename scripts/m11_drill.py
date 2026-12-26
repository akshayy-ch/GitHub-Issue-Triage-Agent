"""Disposable offline Compose drill. Python 3.10+, local Docker Linux engine only."""
import argparse
import json
import os
from pathlib import Path
import re
import secrets
import subprocess
import sys
import time

ROOT = Path(__file__).resolve().parents[1]
PREFIX = "triage-m11-drill-"
ROLES = ["api", "worker", "worker", "executor", "postgres"]
LABEL = "com.docker.compose.project"
READY = "http://127.0.0.1:8081/actuator/health/readiness"


def require(condition):
    if not condition:
        raise RuntimeError("check failed")


def project_path(name):
    require(re.fullmatch(PREFIX + "[a-f0-9]{32}", name))
    path = ROOT / "build" / name
    require(path.resolve() == path)
    return path


def docker(*args, env=None, timeout=90):
    result = subprocess.run(["docker", *args], cwd=ROOT, env=env, timeout=timeout,
                            stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    require(result.returncode == 0)
    return result.stdout.decode("utf-8", "replace").strip()


def wait_for(check, seconds=120):
    end = time.monotonic() + seconds
    while not check():
        require(time.monotonic() < end)
        time.sleep(1)


def inspect(kind, key, template):
    return docker(kind, "inspect", "--format", template, key)


def inventory(name):
    # Never resolve a target from a service name alone.
    tagged = f"label={LABEL}={name}"
    ids = docker("ps", "-aq", "--no-trunc", "--filter", tagged).split()
    require(len(ids) == len(ROLES))
    network = name + "_default"
    volume = name + "_postgres_data"
    for kind, key in (("network", network), ("volume", volume)):
        require(docker(kind, "ls", "--filter", tagged, "--format", "{{.Name}}") == key)
        require(inspect(kind, key, '{{index .Labels "com.docker.compose.project"}}') == name)
    require(inspect("network", network, "{{.Internal}}") == "true")
    require(inspect("volume", volume, "{{.Driver}}") == "local")
    require(inspect("volume", volume, "{{json .Options}}") in ("null", "{}"))
    require(set(docker("ps", "-aq", "--no-trunc", "--filter", "volume="+volume).split()) <= set(ids))
    connected = json.loads(inspect("network", network, "{{json .Containers}}")) or {}
    require(set(connected) <= set(ids))
    roles = {}
    for cid in sorted(ids):
        require(re.fullmatch("[0-9a-f]{64}", cid))
        labels = json.loads(inspect("container", cid, "{{json .Config.Labels}}"))
        require(labels[LABEL] == name)
        role = labels["com.docker.compose.service"]
        roles.setdefault(role, []).append(cid)
        mounts = json.loads(inspect("container", cid, "{{json .Mounts}}"))
        disks = [(m.get("Name"), m["Destination"]) for m in mounts if m["Type"] != "tmpfs"]
        require(disks == ([(volume, "/var/lib/postgresql/data")] if role == "postgres" else []))
        if role != "postgres":
            require(inspect("container", cid, "{{.Config.Image}}") == name+"-app:local")
    require(sorted(k for k, members in roles.items() for _ in members) == sorted(ROLES))
    return dict(roles=roles, network=inspect("network", network, "{{.Id}}"),
                volume=inspect("volume", volume, "{{.CreatedAt}}"))


def cleanup(name):
    path = project_path(name)
    saved = json.loads((path/"ownership.json").read_text())
    require((path/"checks.txt").is_file() and inventory(name) == saved)
    for role in ("worker", "executor", "api", "postgres"):
        for cid in saved["roles"][role]:
            if inspect("container", cid, "{{.State.Paused}}") == "true":
                docker("unpause", cid)
            if inspect("container", cid, "{{.State.Running}}") == "true":
                docker("stop", "-t", "150", cid, timeout=170)
            docker("rm", cid)
    docker("network", "rm", saved["network"])
    docker("volume", "rm", name+"_postgres_data")
    print("Removed verified project resources. Evidence and local image retained.")


def prepare(name, path, build_only):
    env = dict(os.environ)
    for line in (ROOT/".env.m11.example").read_text().splitlines():
        if line and not line.startswith("#"):
            key, value = line.split("=", 1)
            require(key.startswith(("M11_", "TRIAGE_")))
            env[key] = value or secrets.token_hex(24)
    # Ignore the host .env and avoid any collision with the attended smoke port.
    empty = path/"empty.env"
    empty.touch(exist_ok=False)
    base = ["compose", "-p", name, "--env-file", str(empty), "-f", "compose.m11.yaml"]
    docker(*base, "config", "--quiet", env=env)
    docker(*base, "build", "api", env=env, timeout=900)
    if build_only:
        return
    override = path/"drill.yaml"
    override.write_text("""services:
  api:
    ports: !reset []
  worker:
    environment:
      TRIAGE_WORKER_FAKEMILLIS: "12000"
      TRIAGE_WORKER_REAPERSECONDS: "1"
      TRIAGE_QUEUE_LEASEDURATION: 15s
      TRIAGE_QUEUE_HEARTBEATINTERVAL: 2s
""")
    args = [*base, "-f", str(override)]
    spec = json.loads(docker(*args, "config", "--format", "json", env=env))
    require(spec["name"] == name and spec["networks"]["default"]["internal"])
    require(set(spec["services"]) == set(ROLES))
    require(not any(service.get("ports") for service in spec["services"].values()))
    require(spec["volumes"]["postgres_data"]["name"] == name+"_postgres_data")
    for role in ("api", "worker", "executor"):
        settings = spec["services"][role]["environment"]
        require(settings["TRIAGE_RUNTIME_ROLE"] == role)
        require(not {"GEMINI_API_KEY", "GITHUB_EXECUTION_TOKEN", "EVAL_FREE_TIER_KEY"} & settings.keys())
        if role != "executor":
            require(settings["TRIAGE_OPERATIONS_PROBE"] == "false")
    require(spec["services"]["executor"]["environment"]["TRIAGE_EXECUTOR_ENABLED"] == "false")
    require(spec["services"]["worker"]["environment"]["TRIAGE_WORKER_PROCESSOR"] == "fake")
    for kind in ("container", "network", "volume"):
        require(not docker(kind, "ls", "-q", "--filter", f"label={LABEL}={name}"))
    require(name+"_postgres_data" not in docker("volume", "ls", "-q", "--filter",
                                              "name="+name+"_postgres_data").split())
    docker(*args, "up", "-d", "--no-build", "--scale", "worker=2",
           "--wait", "--wait-timeout", "240", env=env, timeout=320)


def exercise(name, path, passed):
    owned = inventory(name)
    (path/"ownership.json").write_text(json.dumps(owned))
    roles = owned["roles"]
    api, db, executor = (roles[r][0] for r in ("api", "postgres", "executor"))
    first, second = roles["worker"]

    def sql(query, database="triage"):
        return docker("exec", db, "psql", "-XqAt", "-v", "ON_ERROR_STOP=1",
                      "-U", "triage_local", "-d", database, "-c", query)

    def readiness():
        return docker("exec", api, "curl", "--noproxy", "*", "-s", "--max-time", "15",
                      "-o", "/dev/null", "-w", "%{http_code}", READY)

    def started(cid, role, previous=0):
        marker = "Startup complete for " + role.upper()
        wait_for(lambda: docker("logs", "--tail", "500", cid).count(marker) > previous)

    def stop(cid):
        docker("stop", "-t", "150", cid, timeout=170)
        require(inspect("container", cid, "{{.State.ExitCode}}") in ("0", "143"))

    def seed(n, delay=0):
        sql(f"""WITH d AS (
          INSERT INTO webhook_deliveries(delivery_id,event_type,repo_full_name,issue_number,payload_hash,payload_json)
          VALUES ('drill-{n}','issues','sample-org/triage-sandbox',{n},repeat('a',64),'{{}}') RETURNING id)
          INSERT INTO triage_jobs(delivery_id,idempotency_key,issue_updated_at,next_run_at)
          SELECT id,repeat(md5(id::text),2),now(),now()+interval '{delay} seconds' FROM d""")

    def running(n):
        wait_for(lambda: sql(f"SELECT count(*) FROM triage_runs WHERE issue_number={n} AND status='RUNNING'") == "1")

    def finished(n, attempts):
        wait_for(lambda: sql(f"""SELECT j.status, j.attempt_count, j.lease_version,
          count(*) FILTER (WHERE r.status='COMPLETED'),
          count(*) FILTER (WHERE r.termination_reason='LEASE_LOST')
          FROM triage_runs r JOIN triage_jobs j ON j.id=r.job_id WHERE r.issue_number={n}
          GROUP BY j.id""") == f"SUCCEEDED|{attempts}|{attempts}|1|{attempts-1}")

    for role, ids in roles.items():
        if role != "postgres":
            for cid in ids:
                started(cid, role)
    require(readiness() == "200")
    require(sql("SELECT count(*) FROM flyway_schema_history WHERE success AND version IS NOT NULL") == "12")
    require(sql("SELECT count(*) FROM triage_jobs") == "0")
    passed("fresh migrated database and all role markers")

    docker("pause", second)
    seed(1)
    running(1)
    docker("kill", first)
    docker("unpause", second)
    finished(1, 2)
    docker("start", first)
    started(first, "worker", 1)
    passed("worker kill, lease recovery and restart")

    docker("pause", first)
    seed(2)
    running(2)
    docker("pause", second)
    docker("unpause", first)
    finished(2, 2)
    docker("unpause", second)
    passed("paused worker replaced after lease expiry")

    # Non-dispatchable storage sentinels only. Real approvals are exercised in DispatchChecks.
    sql("""WITH p AS (
      INSERT INTO proposed_actions(run_id,job_id,approval_status,approved_manifest_hash)
      SELECT id,job_id,'APPROVED',repeat('b',64) FROM triage_runs WHERE issue_number=1 AND status='COMPLETED'
      RETURNING id)
      INSERT INTO action_executions(proposal_id,action_type,execution_key,payload_json,status)
      SELECT id,'APPLY_LABELS',id||':APPLY_LABELS','{}'::jsonb,'SUCCEEDED' FROM p UNION ALL
      SELECT id,'POST_COMMENT',id||':POST_COMMENT','{}'::jsonb,'PENDING' FROM p""")
    snapshot = """SELECT md5(string_agg(row_to_json(p)::text || row_to_json(e)::text, ',' ORDER BY e.id))
        FROM proposed_actions p JOIN action_executions e ON e.proposal_id=p.id
        WHERE p.approval_status='APPROVED' HAVING count(*)=2 AND count(*) FILTER (WHERE e.status='PENDING')=1"""
    fingerprint = sql(snapshot)
    require(re.fullmatch("[0-9a-f]{32}", fingerprint))
    docker("kill", executor)
    docker("start", executor)
    started(executor, "executor", 1)
    require(sql(snapshot) == fingerprint)
    passed("inactive executor restart and approved state unchanged")

    seed(3, 20)
    apps = [first, second, executor, api]
    def epochs():
        return [inspect("container", c, "{{.State.StartedAt}}") for c in apps]

    before = epochs()
    stop(db)
    time.sleep(30)
    require(readiness() == "503")
    docker("start", db)
    wait_for(lambda: inspect("container", db, "{{.State.Health.Status}}") == "healthy")
    wait_for(lambda: readiness() == "200")
    finished(3, 1)
    require(epochs() == before and sql(snapshot) == fingerprint)
    require(any("poll_failed" in docker("logs", "--tail", "500", c) for c in (first, second)))
    passed("30s database outage, readiness and queue recovery without JVM restart")

    stop(second)
    seed(4)
    running(4)
    stop(first)
    finished(4, 1)
    stop(executor)
    stop(api)
    finished(2, 2)
    require(sql("SELECT count(*) FROM triage_jobs WHERE status='SUCCEEDED'") == "4")
    passed("mid-job SIGTERM drained, stale worker fenced and roles stopped")

    docker("exec", db, "pg_dump", "-U", "triage_local", "-Fc", "-f", "/tmp/drill.dump", "triage")
    docker("exec", db, "createdb", "-U", "triage_local", "restored")
    docker("exec", db, "pg_restore", "-U", "triage_local", "--exit-on-error", "-d", "restored", "/tmp/drill.dump")
    require(sql(snapshot, "restored") == fingerprint)
    require(sql("SELECT count(*) FROM triage_jobs WHERE status='SUCCEEDED'", "restored") == "4")
    passed("custom-format dump restored into separate database")

    stop(db)
    docker("start", db)
    wait_for(lambda: inspect("container", db, "{{.State.Health.Status}}") == "healthy")
    docker("start", api)
    started(api, "api", 1)
    wait_for(lambda: readiness() == "200")
    for cid, role, previous in ((first, "worker", 2), (second, "worker", 1), (executor, "executor", 2)):
        docker("start", cid)
        started(cid, role, previous)
    require(inventory(name) == owned and sql(snapshot) == fingerprint)
    require(sql("SELECT count(*) FROM triage_jobs WHERE status='SUCCEEDED'") == "4")
    passed("cold role restart with original PostgreSQL volume and preserved state")


def main():
    parser = argparse.ArgumentParser()
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--cleanup")
    mode.add_argument("--build-only", action="store_true")
    mode.add_argument("--run", action="store_true")
    args = parser.parse_args()
    require(not os.environ.get("DOCKER_HOST"))
    endpoint = docker("context", "inspect", "--format", "{{.Endpoints.docker.Host}}")
    require(endpoint.startswith(("unix:///", "npipe:////./pipe/")))
    if args.cleanup is not None:
        cleanup(args.cleanup)
        return
    name = PREFIX + secrets.token_hex(16)
    path = project_path(name)
    path.mkdir(parents=True, exist_ok=False)
    print(name, flush=True)

    def record(message):
        with (path/"checks.txt").open("a") as stream:
            print(message, file=stream)
        print(message, flush=True)

    try:
        prepare(name, path, args.build_only)
        record("Compose config and project image built")
        if args.run:
            exercise(name, path, record)
    except Exception:
        record("FAILED - inspect the last completed step before any cleanup")
        raise


if __name__ == "__main__":
    try:
        main()
    except Exception:
        sys.exit("Drill stopped. No automatic removal. Docker output suppressed.")
