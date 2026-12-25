# Load test

Sends new payments to a disposable copy of KaiPay at a fixed rate, then checks that every payment it was promised is correct. [Results and their limits](../docs/load-testing.md) are in the documentation.

It needs Windows, PowerShell 7.4 or newer, Docker with 2.2 GB of free memory, and the packaged backend. From the repository root:

```powershell
./load-test/run.ps1 -Jar backend/target/KaiPay-0.0.1-SNAPSHOT.jar -Rates 1 -WarmupSeconds 10
```

is a trial at the lowest rate. A full measurement is five runs, about seven minutes each:

```powershell
./load-test/run.ps1 -Jar backend/target/KaiPay-0.0.1-SNAPSHOT.jar -Runs 5
./load-test/summarize.ps1 -Label baseline
```

## Two instances, another batch size, a failure

| Option | Effect |
| --- | --- |
| `-Instances 2` | Two backends behind nginx, which sends each request to the next one, so every session uses both. They [share sessions and limits](../docs/security.md#several-instances) through Redis. |
| `-BatchSize 60` | The outbox publisher of each instance sends up to 60 events before its pause, instead of 20 |
| `-Fail kill` | Kills one backend after a third of the last step, as in a crash, and starts it again after two thirds |
| `-Fail stop` | Asks it to stop instead, as for a planned restart, and gives it 60 seconds |
| `-Fail redis` | Redis does not answer during that time |
| `-Rates 10,40` | The steps, in new payments a second. Start PowerShell with `-Command`, not with `-File`, which would turn this into 1040. |

For example, to see what happens to payments under way when an instance dies:

```powershell
./load-test/run.ps1 -Jar backend/target/KaiPay-0.0.1-SNAPSHOT.jar -Label killed -Instances 2 -Rates 4 -StepSeconds 180 -Fail kill
```

- **The worse half fails.** The payment topic has three partitions, so one of the two backends consumes two of them. The runner asks Kafka which one, and that one is killed or stopped. `result.json` holds the assignment before each step.
- **Use at least 180 seconds.** Kafka gives the work of a killed instance to the other one only after 45 seconds, so a shorter failure would end before that. All payments of its partitions wait until then.
- **Use at most 4 payments a second, and at most 2 with `-Fail redis`,** which holds up every payment for a minute. With `-Fail`, up to 160 payments may be under way instead of 80. Once they all wait, no new ones are sent, and it looks as if everything had stopped.
- **`timeline.csv` shows it** in steps of two seconds. Its last three columns come from the database, because the metrics of an instance end when it does. The metric for Kafka's lag stays at zero: each instance reports only its own partitions.

Compare setups only with runs of the same jar, one label for each setup, and alternate between them, so that a busy moment of the computer does not hit only one.

## What a run does

1. Refuses to start if Docker has too little free memory, port 28180 is in use or the computer is already busy.
2. Starts its own PostgreSQL, Kafka, backends, nginx and Prometheus, and Redis for two instances. They share nothing with the development stack. Only nginx is published, on `127.0.0.1:28180`.
3. Creates eight synthetic merchants with one user each and a random password, and signs each user in once. The normal limit of ten sign-ins a minute applies.
4. Warms up, then sends 5, 10, 15 and 25 new payments a second for 45 seconds each. A slow server does not slow the arrivals down: one that finds none of the 80 virtual users free is dropped and counted.
5. Waits after each step until no payment and no event is unfinished, for up to three minutes. Then it checks the result, saves it to `load-test/results/` and removes the stack with its data.

The first captures of all merchants fall into the warm-up, so their ledger accounts are created while payments compete.

Of every 100 payments, 62 are created and captured, 20 are captured and then receive five competing refunds, 10 are sent three times at once and once more with the same key, 5 are declined, 2 time out twice before they are approved, and 1 is rejected.

## What makes a run fail

[verify.sql](verify.sql) compares the load generator's own record of accepted payments, captures and refunds with the database, in both directions: nothing lost, one final state for each payment, one effect for each key, balanced journals, refunds within the captured amount, one published event for each change, and no event that had to be [sent again](../docs/failure-handling-and-retries.md#payments-that-stay-unfinished), which would hide a defect. [verify-self-test.sql](verify-self-test.sql) breaks the data in one way at a time, inside a transaction that is undone, to show that each rule can fail. The runner then compares the number of published events with the number of messages in Kafka, and the [accounting audit](../docs/internal-accounting-audit.md) checks every merchant.

A run also fails if the load generator saw an unexpected answer, or if one of the stack's own containers restarted or ran out of memory. Without `-Fail`, it fails if any request had to be repeated because no answer came. With `-Fail kill` it fails unless the backend was really killed (exit code 137), with `-Fail stop` unless it ended by itself within 60 seconds (143), and with `-Fail redis` if no request had to be repeated, because then the failure was not felt.

The runner watches all other containers without changing them. If one changes, disappears or is added, or Docker's free memory falls below 250 MB, it removes its own stack, marks the run as aborted and starts no further run. A run that is interrupted keeps a result with that status, and the summary names every run that did not pass.

If a run was interrupted and its stack is still there, remove it with:

```powershell
./load-test/run.ps1 -Clean
```
