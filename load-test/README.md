# Load test

Sends new payments to a disposable copy of KaiPay at a fixed rate, then checks that every payment it was promised is correct. [Results and their limits](../docs/load-testing.md) are in the documentation.

It needs Windows, PowerShell 7.4 or newer, Docker with about 2 GB of free memory, and the packaged backend. From the repository root:

```powershell
./load-test/run.ps1 -Jar backend/target/KaiPay-0.0.1-SNAPSHOT.jar -Rates 1 -WarmupSeconds 10
```

is a trial at the lowest rate. A full measurement is five runs, about seven minutes each:

```powershell
./load-test/run.ps1 -Jar backend/target/KaiPay-0.0.1-SNAPSHOT.jar -Runs 5
./load-test/summarize.ps1 -Label baseline
```

## What a run does

1. Refuses to start if Docker has too little free memory, port 28180 is in use or the computer is already busy.
2. Starts its own PostgreSQL, Kafka, backend, nginx and Prometheus. They share nothing with the development stack. Only nginx is published, on `127.0.0.1:28180`.
3. Creates eight synthetic merchants with one user each and a random password, and signs each user in once. The normal limit of ten sign-ins a minute applies.
4. Warms up, then sends 5, 10, 15 and 25 new payments a second for 45 seconds each. A slow server does not slow the arrivals down: one that finds none of the 80 virtual users free is dropped and counted.
5. Waits after each step until no payment and no event is unfinished, for up to three minutes. Then it checks the result, saves it to `load-test/results/` and removes the stack with its data.

The first captures of all merchants fall into the warm-up, so their ledger accounts are created while payments compete.

Of every 100 payments, 62 are created and captured, 20 are captured and then receive five competing refunds, 10 are sent three times at once and once more with the same key, 5 are declined, 2 time out twice before they are approved, and 1 is rejected.

## What makes a run fail

[verify.sql](verify.sql) compares the load generator's own record of accepted payments, captures and refunds with the database, in both directions: nothing lost, one final state for each payment, one effect for each key, balanced journals, refunds within the captured amount, and one published event for each change. [verify-self-test.sql](verify-self-test.sql) breaks the data in one way at a time, inside a transaction that is undone, to show that each rule can fail. The runner then compares the number of published events with the number of messages in Kafka, and the [accounting audit](../docs/internal-accounting-audit.md) checks every merchant.

A run also fails if any request had to be repeated because no answer came, if the load generator saw an unexpected answer, or if one of the stack's own containers restarted or ran out of memory.

The runner watches all other containers without changing them. If one changes, disappears or is added, or Docker's free memory falls below 250 MB, it removes its own stack, marks the run as aborted and starts no further run. A run that is interrupted keeps a result with that status, and the summary names every run that did not pass.

If a run was interrupted and its stack is still there, remove it with:

```powershell
./load-test/run.ps1 -Clean
```
