# 15 · Three problems worth telling

> **What is this document?**
> The three most interesting problems of building Prahari, told so that you don't need the other documents. Each starts with the obvious solution and why it was wrong.

Prahari answers one question before money moves: is this payment probably fraud? It looks at counters, such as "payments of this device in the last hour", and runs rules on them. The counters live in memory. Each belongs to one *shard*, a thread that nobody else shares its data with. A payment asks two to four shards, gets its numbers, and has an answer in well under a millisecond.

---

## 1. "What did this decision see?"

An analyst writes a new rule and wants to know what it would have caught last week. So Prahari writes every decision into a journal, and a back-test replays the journal: it rebuilds the counters payment by payment and tries the new rule on them.

The result is only honest if the replay sees the *same* counter values as the live system did. How hard can that be? Number all payments, and replay them in that order.

**That is wrong, quietly.** Payments A and B go to the same payee at the same moment. A gets number 100 and B gets 101. Then the thread of A is interrupted for some microseconds, and B's message reaches the shard first. Live, B saw the counter without A. In the replay, A comes first, and B sees one more. Nothing crashes. The replay is a little different from what happened, more often the busier the system was, and nobody notices.

One lock around everything would fix the order and make the shards pointless.

**The way out: there is no single order, and none is needed.** A counter only depends on the events that *its* shard has handled, in the order in which *that* shard handled them. So every shard numbers its own events. The number comes back with the reply and goes into the journal. The replay gives each shard its events in the shard's own order, and ignores the global one.

A test runs on every build: 400,000 decisions from many threads at once, then a replay, then a comparison of every value that every decision saw. The number of differences is 0.

This one idea paid for itself again and again. Whatever changes a counter becomes an event with a number: a chargeback that comes hours later, the sums that the parts of a big merchant exchange, a snapshot's place in the stream, a backfill. Recovery and back-tests repeat all of them in the same way.

**What surprised me:** I had chosen shards because I expected them to be faster than locks. I measured it, and they are not: at 5,000 requests per second, p99 is 83 µs with shards and 82 µs with locks. Shards stayed for the one thing that locks don't give for free: an order.

---

## 2. One payee gets most of the payments

All payments to one payee go to one shard. If a giant merchant has a sale, that shard has all the work.

**The textbook answer** is to split the key: ten sub-counters, write to a random one, and add up all ten when somebody reads. It works for a "like" button, which is pressed often and read seldom.

**Here it does nothing.** Prahari reads the counter for *every* payment, before it adds the payment. Adding up ten parts means asking ten shards. Each shard then gets as many messages as the one hot shard had before.

So a payment asks only one part, chosen by who pays. A hundred times per second, the parts tell each other what they have counted. A part knows its own payments at once, and those of the others about 10 ms later. For a merchant with a thousand payments per second that makes no difference to any sensible rule. And because those messages are numbered events like all others, a replay repeats who knew what and when.

**Then I measured whether anybody needs this.** With 60% of all payments going to one payee, at 20,000 requests per second, the hot shard was busy for 1.9% of the time. The problem I had solved did not exist on this machine.

To see the effect at all, I had to slow the shards down on purpose. Then it is dramatic: 77% of the requests got the fallback answer without splitting, and none with it. Both results are in the benchmark plan, and the feature is off unless somebody names a payee in the configuration. If I had measured first, I would have built it last.

---

## 3. A new counter does not know the past

An analyst publishes a rule: "more than 20 different payers within 24 hours". No rule has used this counter before, so it starts at zero. For a whole day it is too low, and the rule misses exactly what it was written for.

The journal has all the payments of the last day. So a job can count them and add the result. While it does that, new payments keep coming, and the shards count them already. **Every payment must be counted once: by the job or by the shard, never by both and never by neither.**

**The obvious plan** is to find the border. Note for each shard at which event it began to count, let the job count everything before it, and add the two. My design document said so, with a journal record that holds the border of every shard.

Then I tried to list what can go wrong. Each shard begins at a different event. A counter can be dropped by one publish and come back with the next, so it has several borders. A job can stop half-way because the server restarts; some keys are filled then and others are not. Each case needs its own bookkeeping, and a mistake in it shows up as a counter that is a little wrong.

**So I stopped looking for the border.** The job reads the journal once and builds the counter twice: once as if it had always been there, and once as the shards really counted it. It knows the second one, because the journal says which rules were active for each event. The difference is what is missing, and that is what it sends.

All the special cases are gone. If a shard began later, its difference is bigger. If the counter was dropped for ten minutes, those ten minutes are in the difference. If an earlier job stopped half-way, what it had sent is in the journal too, so the next job sends only the rest. Running it twice does nothing the second time. There is no state to keep, so none can be wrong.

The price is that the counting is done twice. It happens on a background thread and nobody waits for it.

---

## What I would do differently

- **Measure before building.** Two of my reasons for a design were wrong: shards are not faster than locks, and hot payees are not a problem at these rates. Both parts turned out to be useful for other reasons, which is luck.
- **Simulate from the first day.** The test that taught me most runs the whole engine on one thread with a random schedule, and kills it at random places. Every failure can be repeated from its number. It came with the crash recovery, after the engine was built, and it found mistakes in parts that I thought were finished.
- **Alerts are code.** I had written thirteen alert rules on paper and found them reasonable. Tests with made-up metrics showed at once that one of them would have fired on every new server. Then I froze a shard on purpose: half of all payments were decided without rules, and the alert for exactly that stayed silent. ([Game day](11-observability.md#9-game-day))
- **Believe a test that fails only sometimes.** A crash test failed now and then on the build server. I blamed the slow disk there and made the limit wider. It failed again. The test was right: for the first tenth of a second after a start, Prahari answered payments that its journal could not write yet, and a crash would have lost them all.
- **One machine is an honest limit, not a detail.** If it dies, nobody answers. [The design for several](14-multi-node-design.md) exists, and it is the part that I am least sure about, because nothing has tested it.
