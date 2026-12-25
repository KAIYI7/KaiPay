# Load testing

How many payments KaiPay finishes each second on a laptop, what limits it, what a second instance changes, and whether every accepted payment is still correct under load and when an instance fails. Each run of the [load test](../load-test/README.md) can be repeated with one command.

These are measurements of a payment **simulation** on one shared laptop. They compare versions and setups of KaiPay with each other. They say nothing about what a real payment system needs or reaches.

- [One instance](#one-instance): about 14 payments a second, limited by a setting and not by the computer.
- [A second instance or a larger batch](#a-second-instance-or-a-larger-batch): both nearly double that, and the larger batch does it with one instance.
- [When an instance or Redis fails](#when-an-instance-or-redis-fails): what a second instance is for. Nothing was lost, but after a crash some payments waited 49 seconds.

## One instance

One instance keeps up with 10 new payments a second. With the default settings and this mix of payments, its limit is about 14 a second: 14.2 (13.7–14.6) when 15 arrive and 13.8 (13.4–14.0) when 25 arrive. No accepted payment, capture or refund was lost, repeated or wrong.

Median of five runs, lowest and highest run in brackets:

| Payments offered per second | 5 | 10 | 15 | 25 |
| --- | --- | --- | --- | --- |
| Sustained | yes, in all runs | yes, in all runs | no, in no run | no, in no run |
| Finished per second | 5.0 (4.9–5.0) | 10.1 (9.9–10.1) | 14.2 (13.7–14.6) | 13.8 (13.4–14.0) |
| Payments waiting at the end of the step | 1 (0–2) | 6 (6–9) | 48 (33–63) | 75 (69–76) |
| Arrivals dropped by the load generator | 0 | 0 | 0 | 403 (391–420) of about 1,125 |
| Create request, median, ms | 8 (8–10) | 7 (7–12) | 8 (7–9) | 7 (7–8) |
| Create request, 95th percentile, ms | 12 (11–19) | 10 (10–49) | 15 (9–33) | 14 (10–64) |
| Capture request, median, ms | 10 (10–12) | 9 (9–14) | 9 (8–11) | 9 (8–10) |
| Capture request, 95th percentile, ms | 14 (14–25) | 12 (11–43) | 16 (12–27) | 23 (12–34) |

How long a payment waited for its result, at the rates that one instance sustains:

| Milliseconds until the final state | 5 a second | 10 a second |
| --- | --- | --- |
| Median | 319 (310–359) | 410 (402–515) |
| 95th percentile | 551 (532–557) | 782 (740–999) |
| 99th percentile | 585 (574–610) | 921 (907–1,148) |

At 15 and 25 a second the waiting time has no fixed value. At 15 the unfinished work grows for as long as the step lasts, and the waiting time with it: over these 45 seconds the median was 2.0 seconds (1.7–2.4). At 25 the load generator's limit of 80 payments under way decides it: 4.9 seconds (4.9–5.0).

### What limits it

The outbox publisher. KaiPay stores each payment together with an event in a table, the outbox. A [publisher](../backend/src/main/java/com/lky/kaipay/outbox/service/OutboxEventPublisher.java) sends the events to Kafka, and a consumer then asks the simulated bank.

The publisher sends up to 20 events, one after another, and then pauses for half a second. In the overloaded steps the backend's log shows a full batch of 20 every 0.64 seconds in all five runs, which is 31 events a second. A payment of this mix needs 2.2 events, so that is 14 payments a second. A faster computer would help only a little: with this batch size and pause, the publisher can never send more than 40 events a second, or about 18 payments.

The waiting happens in front of the publisher. In the last 30 seconds at 25 a second, a payment waited a median of 5.2 seconds until its event was sent, and then between 0.01 and 0.02 seconds for its result. Requests waited for a database connection in only one sample of the measured steps, a short peak at the start of a step at 25 a second; samples are two seconds apart. The median create and capture requests took no longer than at 5 a second, although the slowest few did. Neither waits for Kafka, so a full outbox does not slow them down. The customer waits longer for the result instead.

The batch size and the pause are settings (`kaipay.outbox.batch-size`, `kaipay.outbox.poll-interval-ms`). These runs use the defaults. The next section changes the batch size and confirms this explanation.

## A second instance or a larger batch

Each instance has its own publisher, so a second instance should help. A larger batch should help too. Four setups were compared: one and two instances, each with the default batch of 20 events and with 60. Five runs each, median with the lowest and highest run in brackets:

| | 1 instance, batch 20 | 2 instances, batch 20 | 1 instance, batch 60 | 2 instances, batch 60 |
| --- | --- | --- | --- | --- |
| **40 payments offered per second** | | | | |
| Finished per second | 14.1 (13.8–14.1) | 26.7 (24.7–26.8) | 27.1 (26.5–27.6) | 39.9 (39.2–40.6) |
| Arrivals dropped by the load generator | 59% (59–60%) | 30% (29–34%) | 31% (29–31%) | 1% (0–3%) |
| Create request, 95th percentile, ms | 24 (11–28) | 71 (66–116) | 58 (55–67) | 133 (105–163) |
| **10 payments offered per second** | | | | |
| Milliseconds until the final state, median | 413 (401–432) | 299 (294–307) | 373 (370–379) | 298 (286–309) |
| Milliseconds until the final state, 95th percentile | 771 (766–804) | 501 (497–510) | 597 (592–604) | 506 (492–511) |
| Create request, 95th percentile, ms | 12 (10–14) | 22 (17–54) | 12 (10–12) | 19 (16–28) |

The rule was fixed before the runs: one setup is called faster than another only if their results at 40 a second do not overlap.

- **A larger batch finishes as many payments as a second instance.** Their results at 40 a second overlap, and each finished about 1.9 times as many as the default setup. For more payments a second, the setting is the simpler choice: no Redis, no second process. The reason for a second instance is to keep working when one stops.
- **At 10 a second, a second instance gives results a little sooner** than the larger batch: 299 instead of 373 ms in the median, and the runs do not overlap. The probable reason is that two publishers do not pause at the same time, so an event is picked up sooner.
- **Two instances with batch 60 are faster than two with batch 20.** They finished nearly everything that was offered, so their own limit is not known.
- **Whether they are also faster than one instance with batch 60 stays open.** The table suggests it. But one more run of theirs is not in the table, because other work kept the computer busy. It finished 27.2 a second, which lies within the results of one instance with batch 60. So the claim would hold only because of the [rule that left this run out](#a-run-that-was-left-out).

At 10 a second, every setup finished everything. At 40, none is "sustained" as defined below, because each dropped at least a few arrivals.

**This confirms what limits KaiPay.** In the last 30 seconds at 40 a second, every batch was full in the first three setups: 20 events every 0.64 to 0.65 seconds for one instance, 20 every 0.66 to 0.72 for each of two, and 60 every 0.97 to 1.00 for one with the larger batch. That is 31, 56 to 60 and 59 to 62 events a second. With two instances and batch 60, only about four in ten batches were full, so there the publisher had room left.

**The comparison is not at equal cost.** Two instances have twice the processor time, memory and database connections for the backend. They read their sessions from Redis on every request, and each gets half of the warm-up. Kafka's three partitions are shared 2 to 1, so one instance processes two thirds of the payments; that did not become the limit here. The larger batch of 60 was chosen before the runs. The first measurement predicted about 29 payments a second for it, close to the 28 of two default instances, and still below the 40 that were offered.

The first section was measured with less memory for the containers, on another day. Compare these four setups only with each other.

### A run that was left out

A run with much other work on the computer was repeated. A run counts only if work outside the test's containers used at most 40% of the processor in both steps.

- **This rule was added during the runs,** after the fifth one, with two instances and batch 60, had finished only 27.2 payments a second. Other work had used 54% and 46% of the processor. The rule looks only at that figure and never at the result, and it applies to all runs of all setups. The load test records the figure, but does not apply the rule itself.
- **Why 40%:** the figure includes some work of Docker and of the test itself, which grows with the setup. In quiet runs it was about 23% with one default instance and 30% with two and batch 60. A lower limit would sort out the slow runs of the larger setups first.
- **It left out one run,** that fifth one. The other three setups lost none, so their figures are the same without the rule. With all six runs, two instances with batch 60 finished 39.8 a second (27.2–40.6). That still does not overlap with batch 20, whose fastest run finished 26.8, but only just.

**72 more runs exist and are not used.** A mistake in the script that starts the runs repeated the first setup for six and a half hours before the comparison began. They are not mixed with its five runs, but they show how steady one setup is: a median of about 14 payments a second, 12.4 to 14.3 over all runs, and no trend over the morning. The slowest was the one with the most other work.

## When an instance or Redis fails

Two instances with the default batch, one run for each case. The instance that ended was started again after 60 seconds. It was ready about 30 seconds later and had partitions again within two more. Redis was away for 60 seconds. All three runs passed every [check](#correctness): no accepted payment, capture or refund was lost or repeated.

| | Crash (`docker kill`) | Clean stop (`docker stop`) | Redis does not answer |
| --- | --- | --- | --- |
| New payments per second | 4 | 4 | 2 |
| The instance had ended after | 0.3 seconds | 0.8 seconds | |
| Slowest payment until its final state, without those that time out at the simulated bank | **49.3 seconds** | **1.0 seconds** | 6.5 seconds, counted from when it was stored |
| Slowest of those that time out there twice, which takes at least three seconds by design | 34.2 seconds | 5.2 seconds | 8.9 seconds |
| 95th percentile until the final state, without those that time out | 36.3 seconds | 0.5 seconds | 6.0 seconds |
| Most payments waiting at once, in the measured 180 seconds | 135 | 4 | 113, just after Redis was back |
| Requests the load generator had to repeat | 0 | 0 | 7,336 |

![Two line charts over the seconds before and after an instance ends. After a crash, finished payments fall from 4 to about 1 a second and the number waiting grows to 135 within 47 seconds, then falls to almost zero in eight seconds. After a clean stop both stay as they were.](images/instance-failure.svg)

**After a crash, new payments are still accepted, but up to two thirds of them wait.** Kafka's topic for new payments has three partitions, and each belongs to one instance. Kafka cannot know that an instance is dead. It waits 45 seconds for a sign of life, its default, and only then gives the partitions to the other instance; here that took 47 seconds. The backlog was gone eight seconds later. A shorter wait is a setting, but then a slow instance is sooner taken for a dead one.

**No request had to be repeated here, but that is partly luck.** In three earlier trials with a crash it was 2, 2 and 24 requests. The load generator sends them again with the same key, and every payment was still created once.

**The larger share was stopped on purpose.** One of two instances always has two of the three partitions, and the test stops that one. If the other one crashes, only about one third of the payments wait.

**A clean stop goes almost unnoticed.** The instance finishes its work and tells Kafka that it leaves, so the other one takes over at once. A planned restart therefore costs almost nothing at this rate.

**While Redis does not answer, signed-in users get a 503** and cannot create payments, because KaiPay cannot tell who they are. The load generator repeated each request with the same key until Redis was back. Every payment was then created once. The time to the final state does not contain this minute, because it starts when the payment is stored. Requests with an API key [do not need Redis](security.md#several-instances), but this run sent none. Redis was paused here; another [test](../backend/src/test/java/com/lky/kaipay/sharedstate/SharedStateIntegrationTest.java) stops and starts it.

**Dead letters are expected in these runs.** Their number rose to 11, 11 and 6. It equals the number of payments that the simulated bank rejected on purpose, one in every hundred, and each of those leaves [one dead letter](failure-handling-and-retries.md). The checks after each run confirm that no other payment has one. A payment that times out twice is approved at the third attempt and leaves none.

Two things that the first trials showed:

- **Why only 4 payments a second.** At 10 a second, the waiting payments filled the load generator's limit of payments under way, so it sent no new ones for about 25 seconds, and it looked as if KaiPay had stopped. For these three runs the rate is therefore lower, and 160 payments may be under way instead of 80.
- **A metric can be blind to exactly this failure.** Each instance reports Kafka's lag only for its own partitions. When it dies, the lag of its partitions is no longer reported, and the metric stays at zero or shows nothing while 135 payments wait. The outbox also looks healthy, with at most three events waiting, because the other instance goes on publishing. The number of unfinished payments in the database shows the problem, and the chart uses that.

### Requests that were refused while Redis hung

An API request needs one of four places in its instance. If all requests wait for a Redis that hangs, the places run out and others get a 429. A first version did that throughout an outage, so it was changed: after a timeout, only one request at a time asks Redis. Requests refused with 429 in 12 seconds at each rate, with valid keys and far below their limits:

| Requests per second | 5 | 10 | 20 | 30 |
| --- | --- | --- | --- | --- |
| Before the change | 0 of 60 | 14 of 120 | 49 of 240 | 96 of 360 |
| After it, outage begins at 5 a second | 0 of 60 | 0 of 120 | 0 of 240 | 0 of 360 |
| After it, outage begins at 30 a second | 0 of 60 | 0 of 120 | 0 of 240 | 12 of 360 |

A few requests can thus still be refused in about the first second of an outage. These figures come from a separate test, not from the load test, with a single run for each version and order. Before the change, both orders gave the same figures.

## Correctness

After every run, the load generator's own record of what KaiPay accepted is compared with the database:

- No accepted payment, capture or refund is missing, and none exists that KaiPay did not report.
- Every payment has one final state, and a repeated key has one effect.
- Of five refunds that compete for one payment, exactly the two that fit are accepted.
- Every capture and refund has one balanced journal, and every change has one published event.
- Kafka holds as many messages as KaiPay says it published, and the [accounting audit](internal-accounting-audit.md) finds no problem for any merchant.

Each database rule is also tried on data that was broken on purpose, to show that it can fail.

All five runs of the first section passed, with 11,876 payments, 9,809 captures, 4,944 refunds and 26,629 events in total. All 21 runs of the comparison passed too, including the one that was left out, with 48,139 payments, 40,091 captures, 20,036 refunds and 108,266 events. So did the three runs with a failure.

## Method

- **Setup of the first section:** one backend, PostgreSQL 16, one Kafka broker and nginx in containers with fixed limits: 1.5 processors and 512 MB for the backend, 1.5 processors and 256 MB for PostgreSQL, 1 processor and 512 MB for Kafka. The laptop has an AMD Ryzen 5 5600H (12 logical processors) and 15 GB of memory, 3.9 GB of it for Docker. It also ran its ordinary programs and four other containers.
- **Setup of the comparison and the failures:** the same, with 768 MB for each backend and 384 MB for PostgreSQL. In a trial before the comparison, Docker had killed one of two backends that reached 512 MB. No leak was found: over 20 minutes of load the memory levelled off, at about 510 MB with one instance and at up to 550 MB with two. The new limit leaves room for a full heap (256 MB, as before). PostgreSQL had reached its 256 MB in that long trial. In the comparison a backend used at most 71% of it. With two instances, nginx sends each request to the next one, so every session uses both.
- **Load:** eight merchants, and a fixed number of new payments a second, whatever KaiPay's speed. After a warm-up of 60 seconds each rate runs for 45 seconds: 5, 10, 15 and 25 a second in the first section, 10 and 40 in the comparison. A run with a failure has one rate for 180 seconds. The next step starts when all work of the last one is finished. Of every 100 payments, 62 are created and captured, 20 are captured and then receive competing refunds, 10 test a repeated key, 5 are declined, 2 time out twice at the simulated bank, and 1 is rejected.
- **At most 80 payments are under way at once,** or 160 in a run with a failure. An arrival that finds no free place is dropped and counted.
- **Sustained** means that nothing was dropped, at least 95% of the offered payments were finished, and at most the arrivals of 1.5 seconds were waiting at the end. These limits were set before the runs.
- **Finished** means authorized, declined or rejected. The rate covers the last two thirds of each step, because an empty system takes in more at first than it can sustain.
- **Runs of the first section:** 23 December 2026, each on a new and empty stack. Backend from commit [`ba9dbd9`](https://github.com/KAIYI7/KaiPay/commit/ba9dbd9) on JDK 25, load test from commit [`49ca8a3`](https://github.com/KAIYI7/KaiPay/commit/49ca8a3). Five runs were started and all five passed.
- **Runs of the comparison and the failures:** 24 December 2026, 12:26 to 15:36, all on one jar. Backend from commit [`190db41`](https://github.com/KAIYI7/KaiPay/commit/190db41), load test from commit [`2ec4250`](https://github.com/KAIYI7/KaiPay/commit/2ec4250). The setups took turns in an order fixed before, in which each comes early, late and in between. A run did not start while the computer was more than 35% busy. For that reason, and because other work had to be finished, 35 minutes passed between the second and the third run.
- Trial runs from building the test are not included in these results.

## Limits of these numbers

- In the first section, the computer was 26–33% busy before the runs. During the steps, work outside the test's containers used 24–60% of the processor. That includes Docker's own work and may be up to about 7 points too low. The run with the most such work also had the slowest results at 10 a second.
- In the comparison, that share was 19–38% in the runs that count.
- The five runs of the first section took place on one evening within about 35 minutes, those of the comparison on one afternoon. Each starts with an empty database and lasts a few minutes under load. Larger tables and long operation were not tested.
- An instance ended at 4 payments a second. The one that is left finishes about 14 a second with the default batch. At a higher rate, the payments waiting would increase until the other is back.
- Each failure was measured once. The values depend on the moment, for example on how long ago the instance last reported to Kafka.
- **A long trial found a defect that these runs do not show.** Over 20 minutes, PostgreSQL's connections broke four times, probably because its container ran out of memory, and 3 of 29,698 accepted payments never got a final state. One had used up its three attempts. For the other two KaiPay did not recognise the broken connection and did not try again. Both causes have been dealt with since. KaiPay sends the event of a payment that used up its attempts [again later](failure-handling-and-retries.md#payments-that-stay-unfinished), which the load test counts as an error. After a broken connection, it now [tries again](failure-handling-and-retries.md#retry-topology-and-ordering), and [a test](../backend/src/test/java/com/lky/kaipay/DatabaseConnectionLossIntegrationTest.java) breaks real connections to show it. All runs on this page were made without these changes, and the long trial was not repeated.
- Two instances shared one laptop, one PostgreSQL and one Kafka broker. If the laptop, the database or the broker fails, both stop.
- The load generator runs on the same laptop, so the figures contain no real network. Only payments through the browser session were measured, not the merchant API and not sign-in under load.
- The bank is simulated, there is one Kafka broker without replicas, and merchant callbacks are off.
- The time to the final state runs from the moment the payment is stored to the moment its result is stored. It leaves out the payments that time out at the simulated bank, which take at least three seconds by design.
- Create and capture times leave out dropped arrivals and the repeated-key requests.
- At 5 a second, the 99th percentile rests on two or three payments of each run.
- The load generator asks for the status of each open payment after 0.25 and 0.5 seconds and then every second. Those questions are part of the load.
- The check against Kafka compares totals. One lost message and one repeated message in the same run would cancel out.
