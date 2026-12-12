# Harbor · Distributed cloud storage

A content-addressed object store with Java 21, Spring Boot, gRPC, PostgreSQL, Redis and a React dashboard.

Run `docker compose up -d --build --wait` and open [Harbor](http://localhost:8100). Run `python benchmark.py --mib 64` on a fresh sandbox to exercise failover and repair.
