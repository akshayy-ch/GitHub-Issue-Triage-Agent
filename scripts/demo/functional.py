"""Start/stop the checkout's offline interview stack. Windows, Python 3.10+."""
import json
import msvcrt
import os
from pathlib import Path
import re
import secrets
import subprocess
import sys

# Reuse the M11 drill's read-only Docker inventory, including mount and network checks.
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
sys.dont_write_bytecode = True
import m11_drill as drill

ROOT = drill.ROOT
STATE = ROOT / "build" / "interview-functional"
drill.ROLES = ["postgres", "api", "worker", "executor"]  # one worker in the base Compose file


def run(action):
    STATE.mkdir(parents=True, exist_ok=True)
    # Windows releases this lock on exit, including an interrupted startup.
    with (STATE / "launcher.lock").open("a+b") as lock:
        msvcrt.locking(lock.fileno(), msvcrt.LK_NBLCK, 1)
        manage(action)


def manage(action):
    record = STATE / "ownership.json"
    fresh = not record.exists()
    if fresh and action == "stop":
        print("No functional demo recorded for this checkout.")
        return
    env = {k: v for k, v in os.environ.items() if not k.startswith(("COMPOSE_", "DOCKER_"))}
    # Address only the local Windows Docker Desktop engine, irrespective of selected context.
    env["DOCKER_HOST"] = "npipe:////./pipe/docker_engine"
    def docker(*args, timeout=90):
        return drill.docker(*args, env=env, timeout=timeout)

    # inventory() also uses the explicitly local endpoint.
    for key in list(os.environ):
        if key.startswith(("COMPOSE_", "DOCKER_")):
            del os.environ[key]
    os.environ["DOCKER_HOST"] = env["DOCKER_HOST"]
    if docker("info", "--format", "{{.OSType}}") != "linux":
        raise ValueError("Select Linux containers in Docker Desktop.")
    if fresh:
        name = "triage-interview-" + secrets.token_hex(16)
        saved = {"name": name, "checkout": str(ROOT)}
    else:
        saved = json.loads(record.read_text())
        name = saved["name"]
        if not re.fullmatch(r"triage-interview-[0-9a-f]{32}", name) or saved["checkout"] != str(ROOT):
            raise ValueError("Foreign ownership record; no services changed.")
        if drill.inventory(name) != saved.get("inventory"):
            raise ValueError("Resource inventory differs; no services changed.")
    for line in (ROOT / ".env.m11.example").read_text().splitlines():
        if line and not line.startswith("#"):
            key, value = line.split("=", 1)
            env[key] = value or secrets.token_hex(24)
    empty = STATE / "empty.env"
    empty.touch(exist_ok=True)
    if empty.stat().st_size:
        raise ValueError("Expected empty interpolation file.")
    compose = ["compose", "-p", name, "--env-file", str(empty), "-f", "compose.m11.yaml"]
    if fresh:
        spec = json.loads(docker(*compose, "config", "--format", "json"))
        services = spec["services"]
        drill.require(spec["name"] == name and set(services) == set(drill.ROLES))
        drill.require(spec["networks"]["default"]["internal"] and not any(s.get("ports") for s in services.values()))
        drill.require(services["worker"]["environment"]["TRIAGE_WORKER_PROCESSOR"] == "fake")
        drill.require(services["executor"]["environment"]["TRIAGE_EXECUTOR_ENABLED"] == "false")
        for service in services.values():
            drill.require(not {"GEMINI_API_KEY","GITHUB_EXECUTION_TOKEN"} & service.get("environment", {}).keys())
        for kind in ("container", "network", "volume"):
            drill.require(not docker(kind, "ls", "-q", "--filter", "label=" + drill.LABEL + "=" + name))
        drill.require(name + "_postgres_data" not in docker("volume", "ls", "-q").split())
        drill.require(name + "_default" not in docker("network", "ls", "--format", "{{.Name}}").split())
        if action == "start-offline":
            accepted = "sha256:13b4087f117a4b57249f226175efb659bdc766fb4b0930d9956a6e551d3d768c"
            print("Checking locally accepted M12 image and postgres:16.16.", flush=True)
            drill.require(docker("image", "inspect", accepted, "--format", "{{.Id}}") == accepted)
            docker("image", "inspect", "postgres:16.16", "--format", "{{.Id}}")
            docker("tag", accepted, name + "-app:local")
        else:
            print("Building demo image; first build requires Maven and image registry access.", flush=True)
            docker(*compose, "build", "api", timeout=1200)
        # Reserve the name before creation. A partial create requires owner inspection.
        with record.open("x") as out:
            json.dump(saved, out)
        print("Creating isolated project", name, flush=True)
        docker(*compose, "create", "--no-build", *(["--pull", "never"] if action == "start-offline" else []), timeout=300)
        saved["inventory"] = drill.inventory(name)
        record.write_text(json.dumps(saved))
    roles = saved["inventory"]["roles"]
    for members in roles.values():
        for cid in members:
            working_dir = drill.inspect("container", cid, '{{index .Config.Labels "com.docker.compose.project.working_dir"}}')
            if Path(working_dir).resolve() != ROOT:
                raise ValueError("Container belongs to another checkout.")
    if action == "stop":
        for role in ("worker", "executor", "api", "postgres"):
            cid = roles[role][0]
            if drill.inspect("container", cid, "{{.State.Running}}") == "true":
                docker("stop", "-t", "150", cid, timeout=180)
        print(name, "stopped. Containers and database volume retained.")
        return
    # Start exact owned containers in dependency order. Never recreate on restart.
    for role in ("postgres", "api", "worker", "executor"):
        cid = roles[role][0]
        if drill.inspect("container", cid, "{{.State.Running}}") != "true":
            docker("start", cid)
        drill.wait_for(lambda: drill.inspect("container", cid, "{{.State.Health.Status}}") == "healthy", 180)
    readiness = docker("exec", roles["api"][0], "curl", "-fsS", drill.READY)
    drill.require(json.loads(readiness)["status"] == "UP")
    fingerprint = docker("exec", roles["postgres"][0], "psql", "-XAt", "-U", env["M11_DB_USER"], "-d", "triage",
                         "-c", "SELECT system_identifier,(SELECT count(*) FROM flyway_schema_history WHERE success AND version IS NOT NULL) FROM pg_control_system()")
    drill.require(re.fullmatch(r"\d+\|12", fingerprint))
    drill.require(saved.get("database", fingerprint) == fingerprint)
    # Adapt the M11 drill delivery/job fixture. Ownership and DB identity were checked above.
    def sql(statement):
        return docker("exec", roles["postgres"][0], "psql", "-XqAt", "-v", "ON_ERROR_STOP=1",
                      "-U", env["M11_DB_USER"], "-d", "triage", "-c", statement)
    drill.require(sql("SELECT current_database(),current_user") == "triage|triage_local")
    sql("""WITH delivery AS (
        INSERT INTO webhook_deliveries(delivery_id,event_type,repo_full_name,issue_number,payload_hash,payload_json)
        VALUES ('interview-fixture-1','issues','sample-org/triage-sandbox',1,repeat('a',64),'{}')
        ON CONFLICT DO NOTHING RETURNING id)
        INSERT INTO triage_jobs(delivery_id,idempotency_key,issue_updated_at,next_run_at)
        SELECT id,repeat(md5(id::text),2),now(),now() FROM delivery""")
    drill.wait_for(lambda: sql("""SELECT j.status FROM triage_jobs j
        JOIN webhook_deliveries d ON d.id=j.delivery_id WHERE d.delivery_id='interview-fixture-1'""") == "SUCCEEDED")
    saved["database"] = fingerprint
    record.write_text(json.dumps(saved))
    print(name, "healthy; internal API readiness UP; 12 migrations. Synthetic queue job SUCCEEDED; database fingerprint verified.")
    print("Internal endpoint:", drill.READY, "(inside API container only)")


if __name__ == "__main__":
    try:
        if sys.argv[1:] not in (["start"], ["start-offline"], ["stop"]):
            raise ValueError("Expected start or stop.")
        run(sys.argv[1])
    except (OSError, KeyError, RuntimeError, ValueError, subprocess.SubprocessError) as exc:
        # Docker command arguments and configuration can contain generated credentials.
        print("Functional demo blocked. Check Docker Desktop, build cache, service health and the local ownership record.",
              type(exc).__name__, file=sys.stderr)
        sys.exit(1)
