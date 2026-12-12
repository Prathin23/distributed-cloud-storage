"""Exercise a local Docker cluster. Only the selected synthetic block is corrupted."""

import argparse
import hashlib
import json
import random
import subprocess
import time
from pathlib import Path
from urllib.request import Request, urlopen
from urllib.error import HTTPError

BASE = "http://localhost:8100/api/"
MIB = 1024**2


def call(path, body=None, headers=None):
    if isinstance(body, dict):
        body, headers = json.dumps(body).encode(), {"Content-Type": "application/json"}
    req = Request(
        BASE + path,
        body,
        headers or {"Content-Type": "application/octet-stream"},
        method="PUT" if isinstance(body, bytes) and headers is None else None,
    )
    with urlopen(req, timeout=120) as r:
        return (
            json.load(r)
            if r.headers.get_content_type() == "application/json"
            else r.read()
        )


def compose(*args):
    return subprocess.check_output(
        ["docker", "compose", "--profile", "expand", *args], text=True
    )


def wait(check, seconds=110):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        state = call("cluster")["cluster"]
        if check(state):
            return state
        time.sleep(0.4)
    raise RuntimeError(state)


def upload(data, interrupt=False):
    result = call("uploads", {"name": "research-snapshot.bin", "bytes": len(data)})
    key = "uploads/" + result["id"]
    for i in reversed(range(len(data) // MIB)):
        part = data[i * MIB : (i + 1) * MIB]
        call(f"{key}/{i}", part)
        if interrupt and i == len(data) // MIB - 1:
            try:
                call(key + "/complete", {})
                raise AssertionError("partial upload published")
            except HTTPError as e:
                assert e.code == 409
            assert call(key)["parts"] == [
                {"idx": i, "hash": hashlib.sha256(part).hexdigest()}
            ]
            call(f"{key}/{i}", part)
            try:
                call(f"{key}/{i}", bytes(MIB))
                raise AssertionError("part overwritten")
            except HTTPError as e:
                assert e.code == 409
    obj = call(key + "/complete", {})
    assert obj == call(key + "/complete", {})
    return "objects/" + result["id"]


def main(n):
    assert 4 <= n <= 512
    wait(lambda s: len(s["live"]) == 3)
    size = call("cluster")["sizes"]
    seed = random.SystemRandom().getrandbits(64)
    data = random.Random(seed).randbytes(n * MIB)
    digest = hashlib.sha256(data).hexdigest()
    begin = time.perf_counter()
    first = upload(data, True)
    cold = time.perf_counter() - begin
    updated = data[:-MIB] + random.Random(seed + 1).randbytes(MIB)
    start = time.perf_counter()
    second = upload(updated)
    elapsed = time.perf_counter() - start
    assert call(first) == data and call(second) == updated
    stats = call("cluster")["sizes"]
    logical = stats["logical"] - size["logical"]
    stored = stats["stored"] - size["stored"]
    assert stored == (n + 1) * MIB and logical == 2 * n * MIB
    start = time.perf_counter()
    content = call(first)
    download = time.perf_counter() - start
    assert hashlib.sha256(content).hexdigest() == digest
    times = []
    for i in range(100):
        offset = (i % (n - 1) + 1) * MIB - 32768
        t = time.perf_counter()
        chunk = call(first, headers={"Range": f"bytes={offset}-{offset + 65535}"})
        times.append((time.perf_counter() - t) * 1000)
        assert chunk == data[offset : offset + 65536]

    def balanced(s):
        return s["degraded"] == 0 and sum(s["copies"].values()) == 2 * s["blocks"]

    initial = wait(lambda s: balanced(s) and s["copies"]["node1"] > 0)
    t = time.monotonic()
    compose("stop", "-t", "1", "node1")
    try:
        assert hashlib.sha256(call(first)).hexdigest() == digest
        restored = wait(
            lambda s: (
                len(s["live"]) == 2
                and s["copies"]["node1"] == 0
                and balanced(s)
                and s["repaired"] > initial["repaired"]
            )
        )
        recovery = time.monotonic() - t
        print(
            "Verified download with node1 offline. Replicas restored",
            restored,
            flush=True,
        )
    finally:
        compose("start", "node1")
    wait(lambda s: len(s["live"]) == 3 and s["copies"]["node1"] > 0 and balanced(s))
    # Find one of our fresh blocks on node1 and exercise repair of a corrupt file.
    known = {
        hashlib.sha256(data[i * MIB : (i + 1) * MIB]).hexdigest() for i in range(n)
    }
    available = set(compose("exec", "-T", "node1", "ls", "/data").split())
    victim = sorted(known & available)[0]
    compose("exec", "-T", "node1", "sh", "-c", "printf bad > /data/" + victim)
    assert call(first) == data
    for _ in range(40):
        if (
            compose("exec", "-T", "node1", "sha256sum", "/data/" + victim).split()[0]
            == victim
        ):
            break
        time.sleep(1)
    else:
        raise AssertionError("scrub did not restore original bytes")
    compose("up", "-d", "node4")
    # Verify the entire placement map, not just the first arrival on the new node.
    nodes = [f"node{i}" for i in range(1, 5)]
    known.add(hashlib.sha256(updated[-MIB:]).hexdigest())
    ring = sorted(
        (hashlib.sha256(f"{node}:{i}".encode()).hexdigest(), node)
        for node in nodes
        for i in range(128)
    )
    expected = {node: set() for node in nodes}
    for digest in known:
        index = next((i for i, (token, _) in enumerate(ring) if token >= digest), 0)
        owners = list(dict.fromkeys(node for _, node in ring[index:] + ring[:index]))[
            :2
        ]
        for owner in owners:
            expected[owner].add(digest)

    def inspect(state):
        if len(state["live"]) != 4 or not balanced(state):
            return False
        for node in nodes:
            files = set(compose("exec", "-T", node, "ls", "/data").split())
            if files & known != expected[node]:
                return False
        return True

    expanded = wait(inspect)
    assert call(second) == updated
    result = dict(
        mib=n,
        sha256=digest,
        upload_mib_s=round(n / cold, 2),
        dedup_upload_mib_s=round(n / elapsed, 2),
        download_mib_s=round(n / download, 2),
        savings_pct=round(100 * (1 - stored / logical), 2),
        recovery_s=round(recovery, 2),
        p95_range_ms=round(sorted(times)[94], 2),
        expanded=expanded["copies"],
        checksum_repaired=True,
    )
    print(json.dumps(result))
    Path("artifacts").mkdir(exist_ok=True)
    Path("artifacts/benchmark.json").write_text(json.dumps(result, indent=2))


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--mib", type=int, default=64)
    main(parser.parse_args().mib)
