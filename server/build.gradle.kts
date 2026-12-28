// Real-I/O runtime (Phase 8): KV server process over TCP + FileStorage, proxies, real-network chaos.
plugins { application }

dependencies {
    implementation(project(":raft-core"))
    implementation(project(":raft-storage"))
    implementation(project(":raft-transport"))
    implementation(project(":sim"))   // KvStateMachine, client protocol records, HistoryRecorder, checker
    implementation("io.micrometer:micrometer-core:1.14.5")
    implementation("io.micrometer:micrometer-registry-prometheus:1.14.5")
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
    testImplementation("org.assertj:assertj-core:3.27.3")
}

application { mainClass.set("jraft.server.ServerMain") }

val mainSourceSet = sourceSets.named("main")

tasks.register<JavaExec>("realChaos") {
    group = "verification"
    description = "Real-TCP chaos: 3 KvServers behind fault-injecting proxies, kill -9, linearizability check."
    classpath = mainSourceSet.get().runtimeClasspath
    mainClass.set("jraft.server.RealNetworkChaos")
    workingDir = rootDir   // histories land in <repo>/build/histories like the simulator's
    args("--seed", providers.gradleProperty("seed").orElse("1").get(),
        "--seconds", providers.gradleProperty("seconds").orElse("30").get(),
        "--runs", providers.gradleProperty("runs").orElse("1").get())
}

tasks.register<JavaExec>("workload") {
    group = "verification"
    description = "Client workload + history check against a running cluster (docker compose)."
    classpath = mainSourceSet.get().runtimeClasspath
    mainClass.set("jraft.server.WorkloadMain")
    args("--server", "1=localhost:8001", "--server", "2=localhost:8002", "--server", "3=localhost:8003",
        "--seconds", providers.gradleProperty("seconds").orElse("60").get(),
        "--history", rootDir.resolve("build/histories/docker.jsonl").absolutePath)
}

tasks.register<JavaExec>("proxy") {
    group = "application"
    description = "Fault-injecting proxy host with HTTP control (used by docker compose)."
    classpath = mainSourceSet.get().runtimeClasspath
    mainClass.set("jraft.server.ProxyMain")
}
