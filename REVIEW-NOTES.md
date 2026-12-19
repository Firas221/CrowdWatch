# Review notes, round 9

**Who wrote this:** an independent review pass by the AI assistant that has worked on CrowdWatch. **It is
not a human teammate's review** and does not replace one: `REVIEW-GUIDE.md` is still for the teammate. This
pass read the code looking for faults rather than style, and every finding below was checked by running
something. Each finding says what was done about it.

Where it looked: the places where faults hide and tests rarely reach. These are locks taken in two orders,
rules that fire on time, what a person is told, how fast the server stays under load, and what happens when
the program stops.

## Findings that were fixed

| # | Where | What was wrong | How it showed | Fix and check |
|---|---|---|---|---|
| 1 | `fx/FxApp.switchVenue` | **Deadlock.** The switch held the monitor's lock and then called `Database.load`, which takes the database's lock and then the monitor's. An autosave holding the database's lock and waiting for the monitor's blocked them both. | The new desktop test of switching venue hung about 1 run in 22. A thread dump showed both threads waiting. | The switch stops the autosave, swaps the database under the lock, and loads outside the lock. Then it starts the autosave again. The test then passed 30 runs in a row. |
| 2 | `core/AutoRules.events` | Staging for a scheduled event could take a unit **already standing in another area of the same event zone**. That area then needed a unit of its own. | `ScheduledEventsTest.aUnitAlreadyInTheZoneStaysWhereItIsAndItsAreaGetsNoMore` | `Staffing.freeUnitFor(area, keep)` leaves units in the zone where they are. |
| 3 | `core/AutoRules.events` | Two automation checks inside `events()` could never be false, because `tick()` returns before reaching `events()` when automation is off. The dead branches hid what really happens. | PIT reported the mutants as surviving, and a test showed nothing starts with automation off. | Removed. `withAutomationOffNothingStartsUntilItIsOnAgain` pins the real behaviour. |
| 4 | `net/Witness` (and any process where another HTTP server starts first) | **Every witness reply waited about 40 ms.** The JDK reads its HTTP server settings once, when the first server of the process is created, and `ApiServer` set TCP_NODELAY in its own static block. The witness never loads `ApiServer`, so it ran without it. | Found because the new speed test failed in the full suite: a test fake had started an HTTP server first, and every request then took 44 ms. Measured on the real jar: the witness took 44 ms a reply (worst 48). | The settings live in `HttpDefaults`, which `ApiServer` and `Witness` load before creating a server. The witness now answers in 1 ms. `LauncherTest.theWitnessAnswersWithinMilliseconds` starts the real witness and failed at 43 ms without the fix. The JUnit scripts set the flag for the test JVM. |

## Findings noted, not changed

| # | Where | What | Why it was left |
|---|---|---|---|
| 5 | `Staffing.sendReinforcement`, `AutoRules.sendBackup`, `LostPersons` | A unit's order shows its route as `via [SIDE -> HALL] (3 min)`, with list brackets. | The same form is used in the evacuation plan and is documented there. Changing it would change every saved message and the old-vs-new comparisons. Worth a decision by the team. |
| 6 | `CrowdMonitor.tick` | The minute's automation looks at every incident still in memory, and resolved ones stay for a day. It took 0.3 ms with 5,000 and 3.6 ms with 20,000, faster than linear growth above 5,000. | Within the 10 ms limit even at 20,000, about four times a very busy day. `OperationLimitsTest` checks both numbers on every build, so a regression shows. |
| 7 | `fx/FxApp.switchVenue` | Stopping the autosave waits up to 30 s for a save already running, on the screen's thread. | A save normally takes well under a second. Starting a switch mid-save is rare, and waiting is safer than saving into the wrong folder. |
| 8 | `fx/FxApp.exit` | `autosave.stopNow()` interrupts a save that is running. Derby rolls that save back. | The console offers to save before it quits, and with saves 2 s after each change, at most those 2 s depend on it. |

## Checked and found sound

- **Key and code comparisons** run in constant time (`MessageDigest.isEqual`) in `ApiServer.sameKey`,
  `Accounts` and `Totp`. A key in the address is refused with 400, so it never lands in logs.
- **Every place that holds the monitor's lock and calls the database** was listed. The venue switch (finding 1)
  was the only one: `ApiExtras.eraseArchived` releases the monitor's lock first.
- **The audit trail:** `Accounts.record` calls its sinks outside its own lock, and a save never touches the
  audit table. So an audit row cannot be caught in a cycle with a save or with the monitor.
- **Saving into the wrong venue's folder** is refused by `Database.save` ("does not belong to database"). That
  protects against any switch-time slip the review missed.
- **Speed** was tested against limits rather than proposals: `SpeedLimitsTest` and `OperationLimitsTest` (see
  `testing/load/README.md` and `testing/perf/README.md`).

## What a human reviewer should still look at

The teammate review in `REVIEW-GUIDE.md` covers readability, which this pass did not judge. These questions
also need a person:

1. Are the rule texts (finding 5 and the messages pinned in `StaffingMessagesTest`, `FollowThroughMessagesTest`
   and `CrowdFlowTest`) the words a steward on a radio expects?
2. Are the limits right for the venues it will really run at? They were set from measurements on one 4-CPU
   machine.
3. Finding 2 changes who is sent ahead for an event. Is "keep the unit that is already in the zone" what
   the control room wants?
