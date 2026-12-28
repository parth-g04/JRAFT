// Storage microbenchmarks (Phases 3 and 5) and real-TCP cluster benchmarks (Phase 8).
dependencies {
    implementation(project(":raft-core"))
    implementation(project(":raft-storage"))
    implementation(project(":sim"))   // KvStateMachine for the recovery benchmark
    implementation(project(":server")) // LocalCluster + KvClient for the cluster benchmarks
}

tasks.register<JavaExec>("clusterBenchmark") {
    group = "benchmark"
    description = "ops/s and p50/p99 vs 1/2/4 Raft groups and 50%/90% reads over real TCP -> build/bench/throughput.csv"
    classpath = sourceSets.named("main").get().runtimeClasspath
    mainClass.set("jraft.bench.ClusterBenchmark")
    workingDir = rootDir
    args(providers.gradleProperty("seconds").orElse("10").get(), providers.gradleProperty("clients").orElse("8").get())
}

tasks.register<JavaExec>("failoverBenchmark") {
    group = "benchmark"
    description = "kill -9 the leader N times; election and unavailability p50/p99 -> build/bench/failover.csv"
    classpath = sourceSets.named("main").get().runtimeClasspath
    mainClass.set("jraft.bench.FailoverBenchmark")
    workingDir = rootDir
    args(providers.gradleProperty("kills").orElse("50").get())
}

tasks.register<JavaExec>("storageBenchmark") {
    group = "benchmark"
    description = "Measures WAL batch force behavior for 0, 1, 2, and 5 ms group commit windows."
    classpath = sourceSets.named("main").get().runtimeClasspath
    mainClass.set("jraft.bench.StorageBenchmark")
}

tasks.register<JavaExec>("recoveryBenchmark") {
    group = "benchmark"
    description = "Recovery time for a 1M-entry log, with and without a snapshot (-Pentries=N to change)."
    classpath = sourceSets.named("main").get().runtimeClasspath
    mainClass.set("jraft.bench.RecoveryBenchmark")
    maxHeapSize = "3g"
    args(providers.gradleProperty("entries").orElse("1000000").get())
}
