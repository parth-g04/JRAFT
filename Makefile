.PHONY: build test chaos chaos-one shard-chaos shard-chaos-one real-chaos bench bench-storage bench-cluster bench-failover \
        bench-recovery check-history docker-up docker-chaos docker-down

GRADLE ?= ./gradlew

build:
	$(GRADLE) build

# Unit + integration tests (incl. a 6 s real-TCP chaos run), 50 quick chaos seeds, 20 sharded seeds.
test:
	$(GRADLE) test

# Deterministic simulation (single group): make chaos SEEDS=500
chaos:
	$(GRADLE) :sim:chaos -Pseed=$(or $(SEED),1) -Pseeds=$(or $(SEEDS),200)

chaos-one:
	$(GRADLE) :sim:chaos -Pseed=$(SEED) -Pseeds=1

# Deterministic simulation (controller + 3 shard groups, migrations): make shard-chaos SEEDS=300
shard-chaos:
	$(GRADLE) :sim:shardChaos -Pseed=$(or $(SEED),1) -Pseeds=$(or $(SEEDS),300)

shard-chaos-one:
	$(GRADLE) :sim:shardChaos -Pseed=$(SEED) -Pseeds=1

# Real TCP + files + fsync behind fault-injecting proxies, kill -9: make real-chaos SEED=1 RUNS=10 SECONDS=30
real-chaos:
	$(GRADLE) :server:realChaos -Pseed=$(or $(SEED),1) -Pruns=$(or $(RUNS),1) -Pseconds=$(or $(SECONDS),30)

bench: bench-cluster bench-failover

# Phase 3: group-commit window microbenchmark
bench-storage:
	$(GRADLE) :bench:storageBenchmark

# Phase 5: recovery time with/without snapshot (ENTRIES=1000000)
bench-recovery:
	$(GRADLE) :bench:recoveryBenchmark -Pentries=$(or $(ENTRIES),1000000)

# Phase 8: ops/s, p50/p99 vs 1/2/4 groups and 50/90% reads -> build/bench/throughput.csv
bench-cluster:
	$(GRADLE) :bench:clusterBenchmark -Pseconds=$(or $(SECONDS),10)

# Phase 8: kill the leader KILLS times -> build/bench/failover.csv
bench-failover:
	$(GRADLE) :bench:failoverBenchmark -Pkills=$(or $(KILLS),50)

# Porcupine cross-check: make check-history FILE=build/histories/123.jsonl [HTML=1 to always write the visualization]
check-history:
	cd tools/porcupine-check && GOFLAGS=-mod=mod go run . $(if $(HTML),--always-html,) $(abspath $(FILE))

# Real multi-process cluster: 3 nodes + proxy host + Prometheus (:9090) + Grafana (:3000)
docker-up:
	docker compose -f deploy/docker-compose.yml up -d --build

# 60 s workload while scripts/chaos.sh partitions / kills containers; then checks the history.
docker-chaos:
	$(GRADLE) :server:workload -Pseconds=$(or $(SECONDS),60) & \
	scripts/chaos.sh $$(( $(or $(SECONDS),60) - 10 )) $(or $(SEED),1); wait
	$(MAKE) check-history FILE=build/histories/docker.jsonl

docker-down:
	docker compose -f deploy/docker-compose.yml down -v
