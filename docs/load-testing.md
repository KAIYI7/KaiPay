# Load testing

How many payments one KaiPay instance finishes each second on a laptop, what limits it, and whether every accepted payment is still correct under that load. The [load test](../load-test/README.md) can be repeated with one command.

These are measurements of a payment **simulation** on one shared laptop. They compare versions and setups of KaiPay with each other. They say nothing about what a real payment system needs or reaches.

## Result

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

The batch size and the pause are settings (`kaipay.outbox.batch-size`, `kaipay.outbox.poll-interval-ms`). These runs use the defaults. No run with other settings has confirmed this explanation yet.

## Correctness

After every run, the load generator's own record of what KaiPay accepted is compared with the database:

- No accepted payment, capture or refund is missing, and none exists that KaiPay did not report.
- Every payment has one final state, and a repeated key has one effect.
- Of five refunds that compete for one payment, exactly the two that fit are accepted.
- Every capture and refund has one balanced journal, and every change has one published event.
- Kafka holds as many messages as KaiPay says it published, and the [accounting audit](internal-accounting-audit.md) finds no problem for any merchant.

Each database rule is also tried on data that was broken on purpose, to show that it can fail. All five runs passed, with 11,876 payments, 9,809 captures, 4,944 refunds and 26,629 events in total.

## Method

- **Setup:** one backend, PostgreSQL 16, one Kafka broker and nginx in containers with fixed limits: 1.5 processors and 512 MB for the backend, 1.5 processors and 256 MB for PostgreSQL, 1 processor and 512 MB for Kafka. The laptop has an AMD Ryzen 5 5600H (12 logical processors) and 15 GB of memory, 3.9 GB of it for Docker. It also ran its ordinary programs and four other containers.
- **Load:** eight merchants, and a fixed number of new payments a second, whatever KaiPay's speed. After a warm-up of 60 seconds each rate runs for 45 seconds. The next step starts when all work of the last one is finished. Of every 100 payments, 62 are created and captured, 20 are captured and then receive competing refunds, 10 test a repeated key, 5 are declined, 2 time out twice at the simulated bank, and 1 is rejected.
- **At most 80 payments are under way at once.** An arrival that finds no free place is dropped and counted.
- **Sustained** means that nothing was dropped, at least 95% of the offered payments were finished, and at most the arrivals of 1.5 seconds were waiting at the end. These limits were set before the runs.
- **Finished** means authorized, declined or rejected. The rate covers the last two thirds of each step, because an empty system takes in more at first than it can sustain.
- **Runs:** 23 December 2026, each on a new and empty stack. Backend from commit [`ba9dbd9`](https://github.com/KAIYI7/KaiPay/commit/ba9dbd9) on JDK 25, load test from commit [`49ca8a3`](https://github.com/KAIYI7/KaiPay/commit/49ca8a3). Five runs were started and all five passed. Trial runs from building the test are not included.

## Limits of these numbers

- The computer was 26–33% busy before the runs. During the steps, work outside the test's containers used 24–60% of the processor. That includes Docker's own work and may be up to about 7 points too low. The run with the most such work also had the slowest results at 10 a second.
- All five runs took place on one evening within about 35 minutes. Each starts with an empty database and lasts about five minutes under load. Larger tables and long operation were not tested. The backend used up to 96% of its 512 MB, so a longer run might not fit.
- The load generator runs on the same laptop, so the figures contain no real network. Only payments through the browser session were measured, not the merchant API and not sign-in under load.
- The bank is simulated, there is one Kafka broker without replicas, and merchant callbacks are off.
- The time to the final state runs from the moment the payment is stored to the moment its result is stored. It leaves out the payments that time out at the simulated bank, which take at least three seconds by design.
- Create and capture times leave out dropped arrivals and the repeated-key requests.
- At 5 a second, the 99th percentile rests on two or three payments of each run.
- The load generator asks for the status of each open payment after 0.25 and 0.5 seconds and then every second. Those questions are part of the load.
- The check against Kafka compares totals. One lost message and one repeated message in the same run would cancel out.
