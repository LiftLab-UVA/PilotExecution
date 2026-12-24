# Source Code Repository for the PILOT Project

This repo contains the research artifact (demo) for our paper *"Pilot Execution: Simulating Failure Recovery In Situ for Production Distributed Systems"* — NSDI'26.

PILOT is a tool that enables operators to safely "dry-run" recovery actions on a live production system before committing to them. It instruments the target system's bytecode to support *pilot execution*—an isolated trial of a recovery procedure that runs alongside the real system.

If the pilot run succeeds, the operator proceeds with the real recovery. If it fails, PILOT provides detailed feedback (error information and a context tree) so the operator can diagnose the issue, adjust the recovery strategy, then commit to production.

![PILOT Usage](./fig/usage.png)

---

## Table of Contents

- [Overview](#overview)
- [Repository Structure](#repository-structure)
- [Requirements](#requirements)
- [Getting Started](#getting-started)
    - [1. Describe Your Cluster](#1-describe-your-cluster)
    - [2. Build PILOT](#2-build-pilot)
    - [3. Deploy ZooKeeper](#3-deploy-zookeeper)
- [End-to-End Example: Detecting SOLR-17515](#end-to-end-example-detecting-solr-17515)
    - [Step 1. Build Solr](#step-1-build-solr)
    - [Step 2. Instrument Solr](#step-2-instrument-solr)
    - [Step 3. Reproduce on Buggy Version](#step-3-reproduce-on-buggy-version)
    - [Step 4. Reproduce on Fixed Version](#step-4-reproduce-on-fixed-version)

---

## Overview

PILOT works in two phases:

1. **Offline (Instrumentation):** A static bytecode transformer instruments the target system to support pilot execution.
2. **Online (Pilot Run):** The operator triggers pilot execution of their intended recovery. PILOT reports success or failure and produces a context tree for debugging.

## Repository Structure

| Component                    | Description                                                     | Path                     |
| ---------------------------- | --------------------------------------------------------------- | ------------------------ |
| PILOT Instrumentation Engine | Transforms bytecode of target systems to enable pilot execution | `src`                    |
| PILOT Runtime Library        | Manages pilot execution at runtime                              | `Pilot`                  |
| Cluster configuration        | Machines, directories and ports for all scripts                 | `conf/cluster.conf`      |
| SOLR-17515                   | Scripts of the example, and the engine configuration for Solr   | `experiments/solr17515`  |

---

## Requirements

- Three Linux machines (tested on Ubuntu 22.04) that reach each other and themselves by host name over ssh without a password
- On all machines: OpenJDK 8, `curl`, `jq`, `rsync`, `lsof`
- On the first machine also: Git, Apache Maven (>= 3.6.3), Apache Ant (>= 1.10.9), Python 3

---

## Getting Started

All commands run on the **first machine**.

### 1. Describe Your Cluster

```bash
git clone -b main --recurse-submodules https://github.com/LiftLab-UVA/PilotExecution
cd PilotExecution
```

Edit [`conf/cluster.conf`](conf/cluster.conf). It is the only place that names machines, directories and ports:

```bash
NODES=(lift01 lift02 lift03)          # all three run ZooKeeper, the first two run Solr
WORK_DIR=/localtmp/$USER/pilot        # on a local disk of every machine, not on NFS
JAVA_HOME=/usr/lib/jvm/java-8-openjdk-amd64
```

On the [CloudLab profile](https://www.cloudlab.us/p/SilentFailure/PILOT-cloudlab), use `NODES=(node0 node1 node2)` and a `WORK_DIR` below a directory that you own on every node.

Then check the machines:

```bash
./scripts/check_cluster.sh
```

You should see `Cluster is ready`. Otherwise the script lists what is missing.

### 2. Build PILOT

```bash
./clone_build.sh
```

This builds and tests the runtime library (`Pilot/`) and the instrumentation engine (`src/`). You should see `All tasks completed`.

### 3. Deploy ZooKeeper

PILOT uses ZooKeeper as a status registry during pilot runs. Solr uses the same cluster.

```bash
./experiments/zookeeper_setup/setupzookeeper.sh
```

You should see `ZooKeeper Cluster Deployment Completed`.

---

## End-to-End Example: Detecting SOLR-17515

This walkthrough demonstrates PILOT's full workflow using [SOLR-17515](https://issues.apache.org/jira/browse/SOLR-17515), a real-world recovery failure in Apache Solr.

**Scenario:** One node in a Solr cluster fails. The operator attempts recovery by having the failed node sync with an alive node and rejoin the cluster. On the buggy version, this recovery fails with NPE due to an incorrect configuration.

> [!IMPORTANT]
> Complete all [Getting Started](#getting-started) steps before proceeding. All commands run on the **first machine**, in `experiments/solr17515`.

### Step 1. Build Solr

Downloads the source code of Solr 8.11.4 and compiles it. The source code is not changed.

```bash
cd experiments/solr17515
./managesolr/build_solr.sh
```

You should see `Build Completed`.

### Step 2. Instrument Solr

Instruments the jars of Solr, Lucene and the metrics library, and copies the result to the two Solr machines (about two minutes):

```bash
./instrument_pilot.sh
```

You should see `Update task completed`.

### Step 3. Reproduce on Buggy Version

#### 3a. Inject the Bug

```bash
./reproduce.sh bug
```

This restarts ZooKeeper and Solr with empty data, creates a collection with two replicas, stops the follower, adds 500 documents to the leader, and starts the follower again. You should see `Documents: leader 502, follower 2`.

#### 3b. Trigger Pilot Execution

```bash
./execute_recovery.sh pilot
```

This sends the recovery command of Solr with the additional parameter `pilot=true`. Because the code is buggy, pilot execution **detects the failure** and reports the error along with a context tree for debugging:

```
========================================
     PILOT execution results
========================================
Pilot ID: 1
Status: FAIL: 1 error(s)
First error after: 201 ms
Resources: [lift02] 12 threads, 136 ms CPU, 5.3 MB allocated, 259 KB read, 90 B written, 2 changes in ZooKeeper
Resources: [lift01] 10 threads, 117 ms CPU, 8.2 MB allocated, 468 KB read, 241 B written, 2 changes in ZooKeeper
----------------------------------------
Error Details:
host lift01, thread pilot-1-MDCAwareThreadPoolExecutor...-processing-x:mycollection_shard1_replica_n2 ...
java.lang.NullPointerException: injected fault in RecoveryStrategy.buildRecoverySolrClient
	...
	at org.apache.solr.cloud.RecoveryStrategy.sendPrepRecoveryCmd$pilot(RecoveryStrategy.java:875)
	...
========================================
context tree is
========================================
[pilotexecution] ROOT (tid=0, ts=0)
├── [lift01] setRecoveringAfterStartup (tid=89, ts=...)
└── [lift01] run (tid=90, ts=...)
    └── [lift01] doRecovery (tid=90, ts=...)
        └── [lift01] doSyncOrReplicateRecovery (tid=90, ts=...)
            ├── [lift01] pingLeader (tid=90, ts=...)
            ├── ...
```

Each node in the context tree shows: `[hostname] step (threadId, Timestamp)`. `First error after` is the detection time. A run without an error shows its `Duration` instead.

| Status    | Meaning                                                                 |
| --------- | ----------------------------------------------------------------------- |
| `SUCCESS` | All threads of the run on all machines have ended without an error      |
| `FAIL`    | The recovery reported an error, or an exception ended one of its threads |
| `ABORTED` | The run gave way to a request that needed the same lock; try again      |
| `TIMEOUT` | The run did not end in time                                             |

#### 3c. Apply a Minor Tweak

The root cause of SOLR-17515 is a misconfigured system property that causes an NPE during replica recovery. As described in the issue, SolrCloud users can work around this by unsetting that property on the affected node to make recovery succeed.
For simplicity, we inject the error for reproduction, and to simulate the tweak, we simply remove the fault marker:

```bash
./tweak_conf.sh
```

You can run `./execute_recovery.sh pilot` again to see that the recovery would succeed now.

#### 3d. Verify with Normal Recovery

```bash
./execute_recovery.sh normal
```

Expected output: `Finished recovery process, successful=[true]`, 502 documents in both replicas, and the state `active`.

### Step 4. Reproduce on Fixed Version

After the bug was reported, the Solr developers pushed a fix. On the fixed version, pilot execution succeeds without any tweaks.

#### 4a. Apply the Fix

```bash
./reproduce.sh fix
```

#### 4b. Trigger Pilot Execution

```bash
./execute_recovery.sh pilot
```

This time pilot execution **succeeds**:

```
Status: SUCCESS
Duration: 20057 ms
```

#### 4c. Verify I/O Isolation

All file changes of pilot runs are redirected to `ShadowDirectory` in the `WORK_DIR` of each machine, with one directory for each run. To see the redirected files, run:

```bash
../print_shadow_file.sh
```

For example:

```
=== lift01 ===
ShadowDirectory
  1
    localtmp/.../solr-data/mycollection_shard1_replica_n1/data
      index.20261222204554705
        _0.fdt
        _0.fdx
        ...
```

#### 4d. Perform Normal Recovery

After a successful pilot run, the operator proceeds with the real recovery:

```bash
./execute_recovery.sh normal
```

For example:

```
... Finished recovery process, successful=[true]
... Finished recovery process. recoveringAfterStartup=true msTimeTaken=3195.0
Files reused from a pilot run: 85 (1789971056 bytes)
mycollection_shard1_replica_n1: 502 documents
mycollection_shard1_replica_n2: 502 documents
State of mycollection_shard1_replica_n2: active
```

The recovery reuses the files that the pilot run has downloaded, instead of downloading and writing them again. This makes the real recovery much faster, so trying it out first costs little extra time.

#### 4e. Compare the Pilot Run with the Recovery

```bash
./pilot.sh compare
```

This compares the execution tree of the pilot run with that of the real recovery by their tree edit distance, as in the paper. For example:

```
Similarity: 97.36%
```

Downloads that the recovery did not repeat because it reused the files are not compared. The number varies a little, because concurrent steps happen in a different order in each execution.
