"""Read only the service accounting group from outside it."""
import json
import signal
import subprocess
import sys
import threading
import time
from pathlib import Path

parent, evidence, java_home = map(Path, sys.argv[1:])
running = True
memory_keys = set("anon file kernel kernel_stack pagetables sock shmem file_mapped file_dirty slab".split())
smaps_keys = set("Rss Pss Pss_Anon Pss_File Pss_Shmem Anonymous Private_Clean Private_Dirty Swap".split())


def stop(_signum, _frame):
    global running
    running = False


def read(path):
    try:
        return path.read_text().strip()
    except (FileNotFoundError, ProcessLookupError, PermissionError, NotADirectoryError):
        return None


def entries(value, keys):
    if value is None:
        return None
    return {key.rstrip(":"): int(value) for key, value, *_ in (line.split() for line in value.splitlines())
            if key.rstrip(":") in keys}


def write_sample(output, payload):
    output.write(json.dumps({"monoNs": str(time.monotonic_ns()), **payload}, separators=(",", ":")) + "\n")


def copy_jstat(stdout):
    with (evidence / "jstat.jsonl").open("w", buffering=1) as output:
        for line in stdout:
            write_sample(output, {"line": line.strip()})


signal.signal(signal.SIGTERM, stop)
signal.signal(signal.SIGINT, stop)
java = None
reader = None
parent_pid = None
last_smaps = 0
with (evidence / "cgroup.jsonl").open("w", buffering=1) as data, (evidence / "jstat.stderr").open("w") as errors:
    try:
        while running:
            for group in parent.glob("ktor-*"):
                current = read(group / "memory.current")
                members = read(group / "cgroup.procs")
                if current is None or members is None:
                    continue
                pids = sorted(map(int, members.split()))
                pids_info = {pid: read(Path(f"/proc/{pid}/comm")) for pid in pids}
                if parent_pid is None:
                    parent_pid = next((pid for pid, name in pids_info.items() if name == "java"), None)
                memory = entries(read(group / "memory.stat"), memory_keys)
                payload = {"current": int(current), "memory": memory, "members": pids_info, "parent": parent_pid}
                now = time.monotonic()
                if parent_pid in pids and now - last_smaps >= 0.2:
                    payload["smapsKiB"] = entries(read(Path(f"/proc/{parent_pid}/smaps_rollup")), smaps_keys)
                    last_smaps = now
                if java is None and parent_pid in pids and any(Path("/tmp").glob(f"hsperfdata_*/{parent_pid}")):
                    java = subprocess.Popen([java_home / "bin/jstat", "-gc", "-t", str(parent_pid), "150"],
                                            text=True, stdout=subprocess.PIPE, stderr=errors)
                    reader = threading.Thread(target=copy_jstat, args=(java.stdout,), daemon=True)
                    reader.start()
                write_sample(data, payload)
            time.sleep(0.025)
    finally:
        if java is not None and java.poll() is None:
            java.terminate()
            try:
                java.wait(timeout=2)
            except subprocess.TimeoutExpired:
                java.kill()
        if reader is not None:
            reader.join(timeout=2)
