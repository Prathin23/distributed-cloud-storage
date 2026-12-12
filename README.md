# Harbor · Distributed cloud storage

[![Verification](https://github.com/Prathin23/distributed-cloud-storage/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/Prathin23/distributed-cloud-storage/actions/workflows/ci.yml)

Upload a file, take a storage node offline and download the same version. Harbor verifies its SHA-256 digest, recreates missing replicas and rebalances when another disk joins. The browser shows live membership, replica counts and logical versus unique storage.

![Cluster after a node outage and a four-node rebalance](docs/dashboard.png)

## Run locally

Use Docker Compose v2 and Python 3.11 or newer. On Windows, substitute `py -3` for `python` if needed.

```sh
git clone https://github.com/Prathin23/distributed-cloud-storage.git
cd distributed-cloud-storage
docker compose up -d --build --wait
```

Open [Harbor](http://localhost:8100). Three nodes should be online. The fourth slot is reserved for expansion. [Grafana](http://localhost:3100) shows live nodes, repaired replicas and under-replicated chunks from Prometheus. Only the UI and Grafana bind to localhost.

## Try the failure demo

1. Upload a file of at least 20 MiB. Click **Pause**, then select the same file. The client verifies existing parts and sends the remainder. Upload an edited file with the same name to create a new immutable version.
2. Run `docker compose stop node1`. Download the first version while the node is offline. Compare its SHA-256 with the source. The background worker copies missing chunks onto the two remaining nodes.
3. Run `docker compose start node1`. After it rejoins, run `docker compose --profile expand up -d node4`. Watch placement converge across four disks.

For a repeatable test, start with three live nodes and leave the stack idle. Run `python benchmark.py --mib 64`. The test stops and restarts one container, intentionally damages a copy of one newly generated test block, verifies the repair and starts the fourth node. It leaves the generated versions on disk. Run `docker compose --profile expand stop node4` before repeating. Results are written to `artifacts/benchmark.json`.

## Measured run

The [GitHub Actions run](https://github.com/Prathin23/distributed-cloud-storage/actions/runs/49035467530) used Docker containers on one Linux runner. Two 64 MiB versions differed in just their final 1 MiB chunk. The upload and full download numbers are single observations. See [benchmark.json](docs/benchmark.json) for the recorded results.

| Measurement | Result |
| --- | ---: |
| Initial upload including part replay and validation | 33.86 MiB/s |
| Second upload with 63 shared chunks | 76.38 MiB/s |
| Full download with both replicas available | 141.52 MiB/s |
| P95 of 100 sequential 64 KiB reads across chunk boundaries | 18.07 ms |
| Unique bytes saved before replication | 49.22% |
| Time from stopping node 1 to observing restored replication | 4.85 s |

The download completed with the original checksum while node 1 was offline. The recovery timer includes the stop command, the download and polling. The integrity check then replaced a deliberately corrupted replica. On expansion, the test independently computed the four-node ring and checked physical file membership for all 65 unique chunks on each disk. The dashboard reflects a later browser upload as well.

The two versions occupy 65 MiB of unique data and 130 MiB across two replicas, before filesystem and metadata overhead. Savings depend on shared chunk boundaries.

## How it works

```mermaid
flowchart TD
  UI["React client"] --> API["Spring Boot coordinator"]
  API --> PG["PostgreSQL manifests"]
  API --> R["Redis manifest cache"]
  API --> Ring["SHA-256 ring"]
  Ring --> N["gRPC storage nodes"]
  Scan["Scheduled verifier"] --> PG
  Scan --> N
  API --> Metrics["Prometheus and Grafana"]
```

The Java 21 coordinator splits objects into 1 MiB chunks. Each node has 128 positions on a consistent hashing ring. Starting at the chunk digest, the first two distinct nodes clockwise own the bytes. Storage nodes validate the incoming digest, write a temporary file and rename it atomically. Two acknowledgments are required for a new part. A repeated part with different bytes returns HTTP 409.

PostgreSQL tracks in-progress parts and completed versions. Redis caches only published manifests. Downloads stream verified blocks, retrying other disks when a copy is unavailable. Membership probes run every second after the previous probe finishes. The scrubber starts a new pass three seconds after the last pass. It checks hashes, replaces bad or missing replicas and evicts extra copies only after both desired owners have been verified.

## API

| Method and path | Behavior |
| --- | --- |
| `POST /api/uploads` | Send `{"name":"photo.raw","bytes":2097152}` for an upload ID and part size |
| `GET /api/uploads/{id}` | Inspect stored part indexes and hashes |
| `PUT /api/uploads/{id}/{index}` | Send raw bytes as `application/octet-stream`, starting at zero |
| `POST /api/uploads/{id}/complete` | Publish a complete version or recover the prior receipt |
| `GET /api/objects/{id}` | Download the version or send a single HTTP Range, such as `bytes=0-65535` |
| `GET /api/cluster` | Inspect placement, last scan, version history and deduplication totals |

## Scope and tests

`mvn verify` tests ring stability, distinct replica placement and ownership movement. CI also runs the benchmark and a Chrome upload and download. This sandbox has one coordinator and one metadata database. The storage workers are separate containers on one host. The coordinator serializes part writes, and node discovery uses a configured list. There is no authentication, garbage collection or multi-host consensus. Use synthetic files.

Stop everything with `docker compose --profile expand down`. Adding `-v` permanently removes local database and storage volumes.
