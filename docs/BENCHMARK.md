# Concurrency benchmark

`LedgerBench` posts transfers through `TransferService.create` from many threads at once, against
an embedded PostgreSQL 17 with the production migrations, triggers and locking. At the end of
every scenario it runs the ledger integrity check, and a run whose money is not conserved fails.

It measures the service and the database only. There is no HTTP, no JSON and no network hop.
Risk rules are switched off, so every transfer posts. The outbox relay is off, but outbox rows are
still written in each transaction. The numbers below come from a laptop. They show how the
locking behaves under contention; they are not a capacity claim.

## Run it

```powershell
.\scripts\bench.ps1                                   # 16 threads, 2,000 transfers per scenario, 4 hot accounts
.\scripts\bench.ps1 -Threads 32 -Transfers 5000 -HotAccounts 2
```

or directly:

```bash
./mvnw -pl backend test -Dtest=LedgerBench -Dsurefire.failIfNoSpecifiedTests=false \
  -Dbench.threads=16 -Dbench.transfers=2000 -Dbench.hotAccounts=4
```

Results are printed and written to `backend/target/bench/` (`latest.txt` and a timestamped JSON
file). A warm-up of 400 transfers runs first and is not measured.

## Scenarios

| Scenario | Contention |
|---|---|
| `disjoint-pairs` | Each thread moves money between its own two accounts. No shared rows |
| `hot-set` | Every thread moves money in random directions among 4 shared accounts. Without a fixed lock order this is where deadlocks appear |
| `single-source` | Every thread pays out of one account to 32 destinations. All writers queue on one row |

## Results

Machine: Windows 11, 8 logical CPUs, Java 21.0.13, PostgreSQL 17.12 on the same host, Hikari
pool of 40. 16 threads, 2,000 transfers per scenario. Both runs on 2026-12-24 (UTC).

| Scenario | Run | Posted | Failed | Retries | Transfers/s | p50 ms | p95 ms | p99 ms | Max ms | Invariants |
|---|---|---|---|---|---|---|---|---|---|---|
| disjoint-pairs | 1 | 2,000 | 0 | 0 | 1,034 | 7.0 | 36.4 | 73.5 | 1,833 | hold |
| disjoint-pairs | 2 | 2,000 | 0 | 0 | 956 | 6.5 | 48.2 | 113.5 | 1,954 | hold |
| hot-set | 1 | 2,000 | 0 | 0 | 330 | 21.7 | 107.0 | 152.7 | 704 | hold |
| hot-set | 2 | 2,000 | 0 | 0 | 288 | 19.3 | 127.3 | 584.1 | 2,869 | hold |
| single-source | 1 | 2,000 | 0 | 0 | 218 | 77.4 | 109.2 | 350.5 | 960 | hold |
| single-source | 2 | 2,000 | 0 | 0 | 212 | 39.0 | 139.8 | 1,036.3 | 2,863 | hold |

"Retries" counts transient database errors (`40001`, `40P01`, `55P03`) that `TransientRetry`
caught. "Failed" includes `503 BUSY_RETRY`.

## Reading the numbers

* **No deadlocks and no retries in any run.** `hot-set` moves money in both directions between
  the same accounts from 16 threads. Because every transaction locks balance rows in ascending
  account id order, a lock cycle cannot form.
* **Contention costs throughput, not correctness.** Throughput falls from about 1,000/s with no
  shared rows to about 210–220/s when every writer queues on one account. Every transfer still
  posted and the trial balance stayed balanced.
* **Throughput is repeatable; tail latency is not.** Throughput differed by less than 15% between
  runs. p99 and the maximum vary a lot, because they are sensitive to the laptop's background
  load, JVM pauses and the first touch of new rows. Treat them as rough.
* Splitting a hot account into sub-accounts, or batching its postings, is the way to go past the
  single-row ceiling. See [ADR 0001](adr/0001-pessimistic-row-locks.md).
