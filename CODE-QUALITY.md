# CrowdWatch code quality

## Rating: 7 out of 10

Five times this page said more than was true, and it is only fair to say so first.

* The version before round 11 was rated **9.7** here. Those rounds measured what tools can measure (coverage, warnings, method
  lengths) and compared each version with the one before it, so a fault that had always been there never showed. On 23 December the
  owner asked for a strict review. It *attacked* the running program: cables pulled, disks filled, gateways and directories that hang,
  clocks that change, phones without a connection, strangers at the sign-in. The honest rating was **5.5**. Round 11 fixed what it found.
* After that it said **8**. Then the owner asked what else was wrong, and the answer was found by following *one fire through the
  program as the people in it would live it*: the evacuation plan led 900 people through the burning area, a scout was sent into it to
  tell somebody where to buy water, an SOS went to a phone that was asleep, and a console that nobody had touched for half an hour
  neither showed nor sounded an SOS. The honest rating was **6**. Round 12 fixes these faults, and the ones that turned up while
  the repair itself was read in the same way: its first version told a scout to STOP at the bottom of the phone's page and went on
  showing the way into the fire above it, and sent nobody to an injured person in the fire without telling anybody so.
* After that it said **7.5**. Then the owner asked for the rating once more, and *two emergencies at the same time* were tried: a
  crush in one stand, and an evacuation of another. The staff who held people back from the crush were told to let everybody through,
  because round 12 had taken every area of the venue for a way out. And one press on "End evacuation" told a scout who was waiting
  before a fire to go in. The honest rating was **6.5**. Round 13 fixes both. Its new test plays several emergencies at once, and then
  the same with a restart of the server in the middle; more than a dozen further faults came to light before it passed.
* After that it said **7**. Then the owner asked what would raise it, and two things on the list needed no other person: an "OK" that
  can be relied on, and four files that were too long. *Trying the first one* showed that an SOS which a phone had been told "OK" for
  was gone in every trial if the server was cut off the next moment, also with a standby; this page had put 2 seconds against it and
  8.5 out of 10. And *playing the first drill in real time*, with four phone pages and a console, brought ten more faults to light. The
  worst: whoever pressed SOS could be sent to their own SOS, and the control room read that somebody was on the way. And when every
  sentence of the sheet for the safety officer got a test of its own, one was not true: units were sent into a place that an officer had
  marked as dangerous, although the program had just answered "nobody is sent there unless you choose the unit yourself". The honest rating was **6.5**. Round 14 fixes all of these, and what turned up while their repairs were looked at.
* After that it said **7** again. Then the owner quoted the five worst faults of round 14 and asked for them to be solved. They had been,
  for the case that was found. Each was tried once more in every other way that came to mind, and **all five were still there**: a unit
  that called for help by radio was sent to itself; whoever *stood* in the marked place read nothing; the words "GO ON" were gone after
  a restart; one request that failed still hid every SOS from the web console, under the word LIVE; and with a full disk a photo took
  the words with it. The honest rating was **6.5**. Round 15 solves the whole of each, not the case.

* Then **another session tried it out like a user**, with real clicks, and rated it **6.5**. It found six faults in an hour that all the tests had
  missed. Round 16 fixes them.

So there have been seven closer looks, and each found faults that could cost lives in a program that had been called finished, with all
of its tests passing. **Each round of repairs has also made a new fault.** Round 11 sent a false order to evacuate to every phone after
every restart, and round 12 took away the protection from a crush; only round 13 found both. Its own first version asked a question
that went away before anybody could read it, and its first repair of the witness held only against a small flood, not a real one: that
showed when the owner asked for the same four repairs once more, and each was tried in every other way that came to mind. In round 14
the day's backup, on a thread of its own so that no SOS waits for it, could open a database again that had just been closed; a test
that failed now and then led to it. Another such test led to an old fault: one lost connection could keep the whole web console dark. And round 14 repaired five faults where they had shown, not where they came from. In round 15 a repair refused the standby its copy while a save was slow.
**Expect an eighth look to find something too.** That is why the rating is not higher although every known fault is fixed.

| | Before rounds 15 and 16 | Now | What keeps it from more |
|---|---|---|---|
| Emergency rules and orders | 6.5 | **7** | written and checked by one assistant; no safety officer, fire brigade or control room has judged them. The 25 questions for that are ready: `docs/CrowdWatch_Questions-for-the-Safety-Officer` |
| Data safety | 8.5 | **9** | what was answered is saved, and on the standby as well, now also what a phone has been told. Without a standby a broken disk still takes everything since the last backup; photos are not copied to the standby |
| Security and privacy | 8 | **8** | nobody from outside has tested it; whoever is in the network can still flood it |
| The consoles and the scouts' phones in somebody's hands | 6.5 | **7** | used by robots so far, not by people, and never on a real phone. A first drill with four phones is planned minute by minute: `docs/CrowdWatch_Drill-Plan` |
| Tests | 7.5 | **7.5** | what is right in an emergency was written down by the author of the rules |
| Structure | 7.5 | **7.5** | the four longest files are in parts now (`CrowdMonitor` 1,563 lines, `Database` 671, `FxApp` 1,002, `Accounts` 675); new features are still built three times, once for each console, and pull request 21 is too large for anybody to review in one go |

The emergency rules count most.

**Not ready for a real venue yet.** It is ready for a drill: with the venue's own staff, real phones and a safety officer who reads what
the program tells people in a fire. Both are prepared, as a plan and as a sheet of questions. See "What still keeps it from 10" below.

**When you update:** a database that this version has opened cannot be opened by an older one. Update a main server and its
standby together, and keep last night's backup. Do not update while an evacuation is in progress: older versions did not save
where the alarm was, so the new one leads people around that place only after somebody has marked it.

## Round 16: what somebody finds who just uses it

Another session installed the program and used it with real clicks. It found six faults in what the tests had called finished.

| Fault | Now |
|---|---|
| **An open SOS was easily missed**: with another page open it was three beeps, once, and a number that changed. In the desktop console it was one beep | a red line on every page of all three consoles until somebody is there. The web and the desktop console sound every 15 seconds until somebody has opened it |
| **A lost child was found, and the phone went on leading to where it had been lost.** The message said ARRIVALS-1; the task, the way and the map said GATE-A | the task leads to the person if nobody of the staff is with them, and then to the meeting point. Whoever found them goes on seeing where to bring them (`Incident.place`) |
| The "x" that closes an incident did nothing in its middle: the title lay over it | the whole button |
| The second start of a new venue said that passwords had stood in the audit log of an earlier version. Nothing had | a new log is marked as clean from the beginning (`AuditCleaner`) |
| In the simple console "Enter the API key" stayed there after the key had been entered | it goes away |
| In the desktop console "Who needs help" read "Who needs h..." | what a field is for is never cut |
| Whoever had scrolled away from GET OUT saw a small blue line | it is red, and larger |

"Start evacuation" on a proposal began at the first press, on purpose. That session would rather have a question there, and the owner has decided so: now all three consoles ask first (`REVIEW-NOTES.md`, decision 11).

## Round 15: the same five faults, in every other way

The owner quoted five faults of round 14 and asked for them to be solved. So each was provoked again on the finished program, in ways that
had not been tried: by radio instead of by phone, inside the place instead of on the way to it, with a restart in between, one request
or one file at a time, and with every kind of request on a full disk. The chance sequences of round 13 now also let the units walk about, call for
help and turn out to be the one who called.

### Measured before and after

| What was tried | Before | Now |
|---|---|---|
| The control room types in the SOS that a unit has called in by radio, and that unit is the nearest | sent to itself: "assigned to A03" | somebody else, if it was said who called; if not, the answer says who stands there already, and one press sends somebody else |
| The same as a medical case: "fell down the stairs", and it is the first-aider there | sent to itself, and given the next task | the same question in all three consoles, and nothing else to do |
| A scout stands in the place that an officer marks as dangerous | reads nothing | GET OUT, with everybody and with the way, in red, again and again until it is read |
| The server starts again before a scout has read "GO ON" | the words are gone | they are there, also on a standby that takes over |
| Each of the 12 requests of the web console fails, one at a time | no figures and no SOS with **6 of them**, under the word LIVE | figures and SOS with all 12; PARTLY LIVE, and what is missing |
| One of the files that a page needs does not arrive, once (15 files on four pages) | the page looks as always and nothing works until somebody loads it again: **15 of 15** | it says so after 3 seconds, loads again by itself and works after 7: 15 of 15 |
| The answer to a visitor's call for help is lost | after 15 seconds "No connection", although it had arrived | sent again by itself, counted once |
| Requests of all 89 kinds while the disk is full | 23 of 3,233 got no answer: every message with a photo, and its words were gone as well | all of 6,667 answered, and the words arrive |
| Chance sequences in which units also walk about and call for help (`SeveralAtOnceTest`) | (not tried) | nothing wrong in **3,600 of 3,600**, nor in 390 of 390 with two restarts in each. Before the repairs the first one went wrong after 11, 1 and 28 sequences in the three sample venues |

### Faults and what the program does now

| Fault | Now |
|---|---|
| **Whoever called for help by radio could still be sent to themselves**: nobody had asked the control room who it was | "Who needs help" stands above the place in all three consoles. Said later, in the open case, somebody else goes at once (`SosResponse.caller`) |
| The same if the control room did not press SOS but reported a medical case | so does "It needs help itself" there, for every case about somebody in danger; only somebody with the skill is sent |
| A person could choose the caller for their own SOS, or for another task | refused, and why |
| A unit that had called for help still counted among those who hold people back from a crush | the alert says where somebody else has to stand |
| **Whoever stood in a place that somebody called dangerous read nothing**, and nobody in the control room read that they were in there | GET OUT, by a way around the danger and, if there is one, around a crush (`Dangers.getOut`); the lists say who has not come out; "NO UNIT is there to bring 40 people out" |
| An alarm that an officer had named as the danger still counted as a suspicion, and an SOS there got a unit | certain from then on, also after a restart |
| "On scene", pressed in front of the fire, was taken for being with the person inside. When the case was closed that unit counted as standing in the fire, and got the next SOS there | the phone asks "Are you INSIDE?", and the control room hears the answer |
| Whoever had got out of the fire, as ordered, was led back into it by the task there | STOP before it, and a person decides |
| Whoever had got out never heard that the place was safe again, if it was opened while they were somewhere else | they are told when it is opened, or when they come back to it |
| A shift began in the smoke, or ended there | nobody begins by walking into it, and nobody is signed off before they are out |
| **"GO ON", and every other message on a phone, was kept in memory only** | saved, encrypted, for 24 hours, and sent to the standby (table `INBOX`) |
| When a part of an evacuation was over, a restart told everybody else once more what they had to do | only whoever has another order now |
| **One request of the web console that hung or failed hid everything**, SOS too, and the page said LIVE | each part is asked for, kept and judged by itself (`cwParts`). What is missing is named with the time it came last; an SOS is seen and heard from the incidents or from the alerts, whichever comes |
| While nobody could say who was signed in, the page was hidden | it stays; a late answer signs nobody out |
| While the alerts were missing, nothing was heard | an SOS, and an evacuation that is proposed or has begun, sound from the other parts |
| **A page of whose files one never came looked as always**, and "Send for help" did nothing without a word | a script in the page itself notices it, says so and loads again, twice as patiently each time (`web/boot.js`); what was typed comes along. The policy that keeps other scripts out of the pages names this one by its hash |
| A fault of the server looked like "no news" on a scout's phone | NO CONNECTION: use the radio |
| **With a full disk a photo took the words with it**: "server fault 1" | the words arrive, and the answer says that the photo did not and to describe what it shows |
| A device code that was cancelled while the disk was full worked again after the next start | the answer says NOT SAVED YET, and it is saved as soon as there is room |
| While a disk hung, a second SOS could wait up to 1.5 seconds for it as well, on a busy computer | whoever has waited in vain says so to the others. The first version of this repair said it also to the copy for the standby, which may wait 30 seconds, and refused it; GitHub's Windows computer showed that after the merge (`Autosave.inVain`) |
| In Arabic the column "Load" of the areas read "download" | the right word |

## Round 14: "OK" means saved, and a drill played through

The owner asked for what could be done without waiting for anybody. The answer to a phone was timed against the save, and the plan for
a first drill was not only written but played: in real time, with four scouts' pages and a console, reading everything that each showed.

### Measured before and after

| What was tried | Before | Now |
|---|---|---|
| An SOS or an evacuation; the server is killed as soon as it has answered "OK"; started again | there in **0 of 12** trials | in 12 of 12 |
| The same with a standby that takes over | in 0 of 12 | in 12 of 12; pressed again after the takeover it counts once |
| The same standby after 90 days of use (26 areas, 328 MB) | in **0 of 30** | in 30 of 30 |
| What a main server writes in a day with that database and a standby | 976 GB, and the standby 136 GB: a copy of everything every 30 seconds | 1 GB, and the standby next to nothing |
| The memory that standby needs | 792 MB; with 300 MB it ended itself | 119 MB |
| An SOS from one phone, from the press to the answer | 4 ms | 6 ms |
| 300 SOS from 50 phones at the same time | 0.6 s | 0.5 s |
| Incidents reported while the server's disk is full | **2 of 1,600** got no answer at all | all of 3,600 answered |
| Whoever pressed SOS is the only free unit, or the colleague's phone is silent, or does not answer | sent to their own SOS, or named as its backup: "assigned to A02" | the SOS stays open at the top until somebody else is free; the control room reads NO UNIT AVAILABLE |

### Faults and what the program does now

| Fault | Now |
|---|---|
| A change was saved up to 2 seconds after its answer, and sent to the standby 0.2 seconds after it: what a phone had been told "OK" for could be gone | the answer waits for the save (1.5 s at most) and for a connected standby (1 s at most); one save serves everybody who waits (`Autosave.saved`, `StandbyLink.awaitStandby`) |
| After a restart or a takeover a press that was sent again counted twice | its mark is saved with the change (`MadeBefore`) |
| A standby or a witness that was gone was noticed by nobody until it was needed | NO STANDBY, NO WITNESS: an alert after a minute, again every hour, and when it is back |
| A standby that could not take over (disk full, another data key, a damaged copy) said so in its own window only. It asked the witness first, so the main server had to stop, and then failed | everything is made ready before the witness is asked; THE STANDBY IS NOT READY is an alert at the main server |
| A takeover that was interrupted in the middle, as by a virus scanner that holds a file, began again and put the new database aside as the old one | it is finished |
| A mistake in one step ended the standby | it is written down, and the next step tries again |
| When Derby closes itself after an error, such as a full disk, it interrupts whoever is in it. Java then cut the connection of the phone that thread was about to answer. The thread that writes the audit log later on could end as well, and nothing more was written until the next start | the interruption is taken back at once (`AuditTrail`, `ApiServer.answerAllTheSame`) |
| Closing a database while its backup was being written made Derby hang for minutes | one copy of a database at a time (`Database.COPYING`), on a thread of its own, which no SOS waits for; a database is closed when its backup is done |
| When the desktop console changed the venue, its network server went on with the old venue's database | it follows |
| **Whoever had pressed SOS was given the next task**, was asked to count people, or was sent to a crowd, as if nothing had happened | nothing else to do until that SOS is closed (`Unit.free`); both consoles show the unit in red, and its phone says whether somebody comes, and that the SOS was closed, perhaps by mistake |
| On the phones "let people through again" read **"HOLD FLOW NORMAL into CHECKIN-1"**: the word for the kind of message stood in front of the text | the first word says what to do: HOLD FLOW, LET NOBODY INTO, OPEN |
| **An open incident covered "Report incident", "Evacuate" and "SOS"** in both consoles, and in a control room an incident is open most of the time | its panel begins below them; what somebody has to decide stands first in it |
| The message for the public named every exit, also one inside the zone that staff led people away from | the exits the plan can use |
| **Whoever waited before a fire was not told on the phone that they may go in now**: the yellow STOP went away and the phone rang, but "GO ON" stood nowhere, nor "GO IN" when the control room had decided so | a green box says it until it is acknowledged; "you may go in now" never stands there while it is dangerous |
| **"Nobody is sent there unless you choose the unit yourself"** is what an officer read who marked a place as dangerous. For an SOS or a medical case units were sent all the same, unless the place was also being evacuated; and at the end of the evacuation whoever waited before it went in, although the mark was still there | a person's word counts like an evacuation (`Area.confirmed`): nobody is sent, and a person decides |
| The sheet for the safety officer had one sentence that was not true and eight that were not exact | each of its sentences has a test that proves it and reads it in the sheet (`SafetySheetTest`) |
| A lost child counted as urgent if the description said so in English ("boy", "7 years"), not in Arabic, the other language of the consoles | in both |
| What a scout had written was kept back until the photo with it had arrived | the text is there at once, the photo follows |
| The phone rang and showed nothing when a lost person had been found, and when a found child was to be brought to another meeting point because the first one was being evacuated. Whoever moved in an evacuation read, as news, the order for the place they had left | what is new is shown, what was said before is not |
| **"CANCELLED STOP: do not go to GATE-B any more"** could be read as: the stop is cancelled. "LOOKOUT" stood in front of "STAND DOWN" | an order stands alone (`UnitMessage.saysItself`, and the same rule on the scouts' page) |
| **One lost connection could keep the whole web console dark**: it waited for the venue's drawing without a limit, and if just that request hung, it showed no figures and no SOS until the page was loaded again | nobody waits for the drawing, and it is asked for again; no request is without a limit |
| A server that hangs was shown as OFFLINE after up to 15 seconds, not 12 | after 12 at most |
| "say" in a drill script counted as the check-in of an officer called "drill": the exercise never missed an officer | somebody has to check in |
| `CrowdMonitor`, `Database`, `FxApp` and `Accounts` had 1,300 to 2,200 lines | 667 to 1,475. Moved by a script and compared statement by statement, so that nothing got lost on the way |

## Round 13: two emergencies at the same time, and one slip of the hand

Until then one emergency at a time had been tried. An evacuation in one place and a crush in another had never met in a test, and
nobody had asked what happens when somebody presses the button next to the right one.

### Measured before and after

| What was tried | Before | Now |
|---|---|---|
| An area is at 130 % and staff hold people back from it; then a zone is evacuated from which nobody comes that way (145 cases in the three sample venues) | told to let everybody through in **97** (before round 12 in none) | in none; in 4 cases nobody can hold them back, because the only staff there stand in the zone and lead people out |
| One press on "End evacuation" while a scout waits before the fire | the fire counts as over, and the scout is told to go in | all three consoles ask first, and say both |
| One press on "Dismiss" for a fire alarm | routes and units lead through the fire again | the same question |
| A second fire is reported while that question is on the screen | (there was no question) | NOT DONE: something has changed since you were asked |
| A scout presses Acknowledge for a task where there is no network; the press arrives after a fire has broken out there | it counts for STOP: no sound, no reminder, and the consoles show it as read | it counts for nothing, and STOP sounds until the scout has seen it |
| The server is started again, or the standby takes over, without an evacuation | every phone reads: EVACUATION of null in progress | nothing |
| Chance sequences of crowds, fires, false alarms, evacuations, blocked doors and calls for help, 90 steps each (`SeveralAtOnceTest`) | something wrong for somebody in **600 of 600** | nothing wrong in **3,600 of 3,600** |
| The same with two restarts of the server in each, at chance moments | (not tried) | nothing wrong in **390 of 390** |
| What the question before an end, a dismissal or an opening says, against what then happens (in the same sequences) | (there was no question) | the same in all 44,248 questions; 5,383 times a waiting unit was sent on |

### Faults and what the program does now

| Fault | Now |
|---|---|
| As soon as any zone was evacuated, every area of the venue counted as a way out, and nobody was held back anywhere | every passage is looked at by itself (`FlowHolds`): whoever leaves a zone or a danger is let through, everybody else is held back as before, also afterwards if it is still too full |
| Staff in front of the zone who held people back from it were told to "let people through" - into the zone | "LET NOBODY INTO SEC-1 any more ... Let everybody out"; the order of the evacuation says it as well to whoever stands next to the zone |
| After a fire alarm staff in its zone went on holding people back who were leaving it | they are let through from the first second |
| Whoever had been told to let people through somewhere heard nothing when it began to burn there; so did a unit that had gone away and come back | everybody who was told anything about a place hears of every change; the regular check looks after it every 15 seconds |
| A unit that was called to a task on its way elsewhere had the evacuation order for the place it was going to | it hears the one for the place where it is |
| An evacuation called a unit back, and somebody in danger went on waiting although it was free now; the same when a case became CRITICAL | it is sent at once, and the regular check looks for such cases too |
| People were led out through an area at 130 % because there is no other way, and nobody said so | an alert that sounds: THE WAY OUT IS TOO FULL |
| "Please wait here" stood on the signs for an area that was being evacuated itself | withdrawn |
| Since round 11 every start of the server and every take-over by the standby had told every phone of an "EVACUATION of null" | told only if there is an evacuation; the tests read every text for such holes |
| After a restart in the middle of it some staff did not hear any more that their order had changed, for example whoever was away on a task just then | who was told what is saved with everything else; whoever holds people back finds that on the phone again |
| A press on Acknowledge that had to wait for the network counted for the newest order, also for STOP that nobody had read; so did "Acknowledged by radio" at the desktop, and an answer through a gateway | each says which order it means |
| "The danger is over" was said of whatever was dangerous when the answer came, also of a second fire that was reported while the question stood on the screen | the answer counts only for what was on the page when the question was asked (`CrowdMonitor.ifStill`); the same before a place is opened again and before a unit is sent in |
| Dismissing an alarm or opening a place can send a waiting unit in at once, and the question did not say so | it does |
| If a person had marked the place of the alarm as well, nobody told the unit after the dismissal that it may go on: it waited, and the consoles showed it on its way | it is told |
| The simple console took its question off the button with the next refresh, after 3 seconds at most: whoever read first had to press again and again | it stays for 10 seconds |
| The simple console wrote its answers at the top of the page, out of sight of whoever pressed a button further down | they stay in sight |
| Found because a test hung: the witness answered one request at a time. Half a request from anybody in the network, without a key, held up all the others for 5 seconds; with one every second a main server without a connected standby paused after 19 to 37 seconds and took no SOS any more. It had been so since there is a witness. With 256 threads, the first repair, 300 half requests a second still made it pause after 12 seconds | an unfinished request costs no thread (`SmallServer`). With 1,500 a second, 60,000 in all, the witness answers at once and the main server goes on |
| Everybody without the control key shared one limit for each address. One stranger behind the same router or proxy who tried keys used it up, and every scout there was told "too many requests", for an SOS as well | a browser in which a right key was used has a limit of its own (`Passes`); a stranger still cannot try many keys, nor learn whether one was right |
| A photo that took longer than 5 seconds to send was cut off, and the phone tried it again and again in the same size: over a slow connection, as in a crowd, it never arrived | if other requests get through and the photo does not, the phone sends a smaller one |

## Round 12: one fire, followed by the people in it

Until then every rule had been tested on its own. This time a whole fire at the sample airport was played through, from the alarm to the
all-clear, and *everything that each of the eight units, the control room and a visitor were told* was read line by line, first in the old
version, then in the repaired one, until nothing in it was wrong, late or contradictory.

### Measured before and after

| What was tried | Before | Now |
|---|---|---|
| A fire in each of 40 public areas of the three sample venues, one after the other: does the plan lead anybody through it? | **in 22 of 40**: 32 ways out led through the fire, and for 26 of them there was another | in no case |
| People led through the fire when DUTYFREE-1 burns | 900 (GATE-A) | 0: by CURB-2, around it |
| An officer hears of a fire by radio and starts the evacuation at once | the plan may lead through the fire; nobody has told the program where it burns, and nothing says so | the dialog asks "Where is the danger?"; as long as nobody has said it, the answer, the alert and the page say that the ways out may lead through it |
| "This door is jammed", "this corridor is full of smoke" | could not be said | every plan, route and order leads around it within a second; no way left is an alert |
| "Where can I buy water?", asked in the burning area | a scout was sent into the fire | NOBODY IS SENT; a person can still choose somebody |
| A scout who is on the way when a fire breaks out there | walked in; in the first version of the repair too | STOP above everything on the phone, no way in, heard again every 10 s until it is acknowledged; the control room decides |
| A reinforcement whose way leads through a place that burns half a minute later | walked through it | told to stop at once |
| A lost child, reported while the meeting point burns | "bring the child to ARRIVALS-1", which was burning | the meeting point is never in the zone or a danger; everybody hears of the new one |
| A visitor in an evacuated area who asks for help | "Please stay where you are" | "please leave it now towards Terminal 1 Kerbside" |
| Somebody with a broken leg waits because no unit is free, and then a fire breaks out there | a unit went into the fire as soon as one was free; in the first version of the repair nobody went, *and nobody was told* | "NOBODY IS SENT ... TELL THE EMERGENCY SERVICES: this person may not get out alone", with a sound, and at the top of both consoles until somebody has decided |
| An SOS that goes to a unit whose phone fell asleep 10 minutes ago | the control room hears of it after 2 minutes, the next unit after 4 | both in the same second |
| The same after a restart of the server, if no phone comes back | nobody hears of it | after a minute every such unit counts as silent |
| A critical task next to a place where a unit was sent a moment ago, from 18 minutes away | given to that unit, "3 min" | to whoever is nearest now; the same for an SOS |
| "Send SOS" pressed with nothing chosen | an SOS for the first area of the list | nothing is sent before a place is chosen |
| The web console 31 minutes after the last touch, when an SOS comes in | the sign-in page: nothing to see, nothing to hear | the place in large letters, and a sound every 15 s until somebody comes |
| QR codes for visitors, printed on the server's own computer | they led to `localhost`, on every phone the phone itself | to the address phones can reach |
| The desktop console's SOS button on a laptop at 1366 x 768 with letters at 150 % | "..." | SOS |

### Faults and what the program does now

| Fault | Now |
|---|---|
| A fire alarm changed no route; the danger was only a line in the list of alerts | the place of an alarm is dangerous until an officer dismisses it or ends the evacuation (`Dangers`) |
| Units were sent into an evacuated zone for anything, and whoever could not get out alone (a wheelchair, a lost child) waited in the NORMAL queue | the other way round (`Dispatch.heldBack`, `cannotLeaveAlone`) |
| The second try went wrong as well: a rule "only CRITICAL is sent into the zone" would have left everybody in a wheelchair without help, because venue files give them NORMAL | they become CRITICAL there |
| The rule "nobody is sent into a fire" had a hole that was found on the last day: whoever had been waiting there already was dropped without a word, and the list went on saying "waiting in the queue" | told once, and shown as "nobody is sent - decide" (`Dispatch.tellNobodySent`) |
| After the end of an evacuation a unit that had been told to stop would have waited for ever; its reminders repeated the way in; after 10 minutes the program urged it to "press On scene when you arrive" | told to go on; reminded of the STOP; the control room is asked, not the unit |
| "Resume normal duties" went to everybody while another area was still full of smoke | "... Keep everyone away from SEC-1 (Smoke)" |
| After a fire alarm the desktop console named the old meeting point for a lost child for up to a minute, although it was in the fire | the new one within a second |
| The control room did not learn that a unit could not get to somebody any more, or that 210 people had to leave an area without any of its units | two new alerts |
| Units were moved into a zone "to cover the sector" while the officer was deciding about the fire there; crowds that were leaving were held back, and signs asked them to wait | not in a zone with an alarm |
| An SOS went to a free unit 25 minutes away while a nearer one was on its way to a question about a toilet | a task that can wait waits |
| Passwords went over the network unencrypted, and nobody said so | the start, the sign-in page and the administrator's console do |
| The guide did not mention that a PC falls asleep, that Windows' firewall keeps phones out, or that an address can change | it does; the program keeps the computer awake, says so if it slept, and `allow-phones.bat` opens the firewall |
| In the Arabic console "no way out" would have read "no danger", because the heat index uses the same English word | found before it was built; words that mean two things are different words now |

## Round 11: what the attacks found, and what was done

Nearly every fault was first shown on the running program, not only read in the code. The faults of the program have
tests now, and 48 of them were planted again afterwards, to see that the tests notice.

### Measured before and after

| What was tried | Before | Now |
|---|---|---|
| Buttons of the open incident in the desktop console ("On scene", "Resolve..."), pressed as people do, for 0.12 s, while sensors report 10 times a second | **60 of 60 presses did nothing**; with 2 reports a second 41 of 60 | 0 of 60 |
| "Start evacuation" on a proposal, in the same way | **30 of 30 presses did nothing** | it counted at the first (since round 16 it asks before it starts) |
| SOS in the web console, pressed the same way | 5 of 250 presses did nothing | 0 of 250 |
| Network cable of the main server pulled | it took changes for 20 to 24 s, once also after the standby had been given the venue | it stops after 14 s; the standby starts after 21 to 22 s |
| Witness switched off, everything else fine | the venue stopped | nothing happens: 0 of 107 changes refused |
| Radio gateway down when somebody calls SOS | the call was never sent | the control room hears at once; the call goes out within 5 s of the gateway's return |
| Radio gateway hangs during an evacuation | the orders on the working radio came 45 s late | at once |
| SOS on the screen of a phone while the scout has a task (iPhone SE, iPhone 15, Galaxy S23) | **below the edge**: it ended at 850 of 557, 867 of 742 and 836 of 670 pixels | always in sight, and so are Acknowledge, On scene and Resolved: on nine screens from 320 x 480 to a tablet, upright and on the side, also with large text |
| SOS in a browser whose question boxes are switched off | nothing was sent, and nothing was said | sent; two presses in the same place are enough, nine send one |
| A finger that slips by 15 or 20 pixels while it is on SOS | 0 of 10 presses counted: the browser took them for scrolling | 10 of 10 |
| What the control room sends to a phone (message, broadcast, order, lookout, end of an evacuation) | nothing of it on the screen without scrolling, and only orders made a sound | all of it at the top until "Seen" is pressed, and all of it is heard |
| A scout's phone after its page was loaded again | silent for every new task, and nobody knew | the page says "SOUND IS OFF" until it is touched |
| The same without a connection | the browser's error page | the page opens with SOS on it (over HTTPS), and what is pressed is sent later |
| SOS pressed on a phone without a connection | nothing happened, and the page said "retrying" | it waits, the phone says "NOT SENT YET", and it arrives once |
| Server hangs, or its cable is pulled | the web console went on showing LIVE with old figures | OFFLINE within 12 s, with the time the figures are from |
| Company directory hangs while somebody signs in | an SOS took 14.8 s | at once |
| 400 characters of Hindi in one report | no save worked any more, until the server stopped and lost the rest | saved |
| Disk full for a minute | nothing was saved until the program was started again | saving goes on by itself after 2 to 11 s, with every incident and every audit entry |
| The night the clocks go back | a reminder after 62 minutes | after 2 |
| The night the clocks go forward | 22 false alarms in one minute | none |
| Own change read back while six screens refresh | 35 of 4,132 answers out of date | 0 of 3,692 |
| Looking up an area | 195 ns, 572 bytes of garbage | 64 ns, none |
| 90-day report | everybody waited 1.5 s | nobody waits |
| Arabic console | 231 of 368 kinds of alert in English | none |

### Emergency rules and orders

| Fault | Now |
|---|---|
| A second fire alarm replaced the first proposal; an alarm during an evacuation proposed nothing | every zone has its own proposal |
| A running evacuation could not grow: it had to be ended first, which told every unit "resume normal duties" | zones can be added and ended one by one; only units whose orders changed are told |
| The consoles replaced their buttons while somebody was pressing them (after every change on the desktop, every 3 s in the browser, on the phone page too), so the press did nothing | nothing is drawn anew between pressing and releasing; after 5 s in any case |
| With the cursor in a field, the page of the web console stood still for as long as it stayed there: 38 s after a fire alarm the proposed evacuation was not on the page | it goes on around the field somebody writes in |
| A double click on "Send SOS" sent two units if the answer took 0.3 s; one on "Escalate" went up two steps, on the desktop too | the second click is not another wish |
| After every redraw the keyboard was nowhere, an open incident jumped back to the top while somebody was reading it, and a marked text was gone before it could be copied; a dialog opened with the keyboard left it on the page behind, where Enter pressed SOS again | all stay where they are; the web console can be used without a mouse, rows of tables too |
| A new user's password, and the ticks on personal data to erase, were gone at the next redraw; a closing note begun for one incident stood in the form of the next | what is entered stays, and only where it was entered |
| On a page scrolled down neither SOS nor the menu was to be seen | both are always in sight |
| In light colours the names and percentages on the web console's map were dark on dark; in Arabic four kinds of alert, "on scene" and "off duty" stayed English | readable on any drawing; a test goes through every name there is |
| The replay's slider moved the picture only at the first click, not with the keys and not when dragged | the picture follows |
| A message covered the one before it at once: of several answers after a broken connection only the last could be read, and in the desktop console an alert covered a refusal | every message stays for its own time, a refusal for longer; a phone says which answer belongs to what |
| With several things waiting on a phone, "NOT SENT YET" named only the first | it names all of them |
| What a unit has to do in an evacuation stood among old messages at the end of the phone's page | at the top for as long as the evacuation lasts |
| When a lost person's case was closed, every phone rang for an old message, because its text had changed | a message is known by its time |
| On a server without keys, or with the control key in the phone, what a scout wrote came back to the same phone as a message from the control room, which never saw it; the photo was lost | it reaches the control room whatever key is in the phone |
| In a venue without a drawing a scout could not say where they are | every place is offered; SOS asks for it too, in case the control room has an old one |
| The simple console asked before an evacuation with the browser's own box. Where such boxes are switched off, none could be started from it, without a word | it asks in the button itself; the web console asks with its own dialogs |
| A visitor's answer ("Staff have been told") stood below the edge of the phone's screen | the page scrolls to it |
| An order, or an urgent alert to the officer's phone, was sent once; if that failed nobody was told | tried again until it is delivered or out of date, and the control room is told both times |
| All messages waited for the slowest one | SOS first, each unit and each channel on its own |
| Timers used the difference of two local times | they count the time that really passed (`WallTime`) |
| A scheduled peak past midnight never ended; one just after midnight never started | both work |
| After a restart or takeover nobody of the day shift was on duty, and units holding a flow were never released | what the rules need is saved (`SavedState`) |
| A mistake in one automatic check stopped all the checks after it | the others run, and the control room is told (`CheckRunner`) |
| On the venue's Wi-Fi the fourth visitor asking for help was turned away; ten witnesses sent ten units | counted per phone; what is over the limit is shown to the control room |
| After a takeover people had to know the standby's address and type it | the console and the phones offer it; a phone goes on there as the same unit |
| The web console never made a sound; only the desktop did | it rings for urgent alerts, also behind another window |
| In the desktop console the SOS button was half outside the window as it opens, and on a small screen the top bar was out of reach | the whole button on every screen; the window is never larger than the screen |
| Somebody "unwell" got the least urgent category in venues without first aid | the most urgent one |

### Security and privacy

| Fault | Now |
|---|---|
| The audit log held passwords and descriptions of missing persons, readable by every officer | it says who did what, never what was typed; old entries are cleaned once |
| An empty or damaged accounts file opened the server to everybody | a checksum and a last good copy; without either the program does not start |
| Five wrong passwords from anywhere locked the administrator out | counted per name and device |
| A code from the authenticator app worked for 90 seconds, for anybody | once |
| Without users and keys the server was open to the network | it listens to its own computer only, unless started with `--open` |
| A page of another website could send changes | refused |
| Alerts, histories and messages repeated personal details in plain text; erasing did not reach them | encrypted, and erasing reaches all of them |
| A contact given as "the control room" took these words out of every other order when the case was closed | words that name nobody stay |
| Keys were visible on the command line | they can be given in the environment, and the service scripts do that |

### Data safety and failover

| Fault | Now |
|---|---|
| Failed saves and backups were only written to a log | an alert on every console at once, a banner while it lasts, `/health` |
| After a full disk the database stayed read-only | it is opened again |
| Audit entries were lost while the disk was full, and looked for ever as if somebody had removed them | they wait and are added in order; at the next start the database is completed from the daily files |
| One damaged byte in an audit file, as after a power cut, kept the server from starting | the check names it |
| `--restore` refused a damaged database, the one thing it is for | it refuses only while a server has it open, and a server that cannot open its database names the newest backup |
| The HTTPS certificate ran out without a warning: every phone and console is refused on that day | an alert every day from 14 days before |
| Changes to a venue file were ignored without a word | used at the next start, with all counts and incidents |
| After a slip of the pen in the venue file, or without it, the server did not start any more, nor did a standby that had to take over | it starts with the layout from before, and the control room is told what is wrong with the file |
| From a folder with a space in its path, such as `C:/Users/First Last`, no venue file with a drawing could be opened, on any system; and the Windows scripts cut the path short, so neither the service nor `run-server` started with such a file | every folder will do, `Program Files (x86)` too; `stop-server` takes the file as well |
| A unit in a misspelled area, a capacity of 0, an ID used twice: the venue ran without that unit or that alert, and nobody knew. Two IDs that differ after 20 characters stopped every save | such a file is refused with its line number (`VenueCheck`) |
| The main server's lease counted from the answer, by a clock that can be set | from the request, by one that cannot; every change is checked against it |
| A standby started without the main server's keys turned sensors and phones away after a takeover (with `--open` it let everybody in), and only then would anybody notice | the control room of the main server is told as soon as such a standby connects |
| A standby waited 30 s after a failed first copy, and brought back users deleted since | it tries again within seconds; the old users stay away |

### The code and its tests

| Fault | Now |
|---|---|
| 5,500 lines of tests were part of the product | `source/tests`, in a jar of their own |
| The web pages were never tested by CI | 79 tests in Chrome on every push, 72 of them also in WebKit, the engine of every browser on an iPhone |
| The tests of both consoles set off a button's action instead of pressing it, so they could not notice a press that does nothing | some press with a mouse, hold, and release, as people do |
| CI ran each JUnit test twice and counted the suite's cases again | each once, also measured in the programs they start |
| **The two scripts that plant faults had been broken since the first tests that need the database (16 December)**: those tests failed anyway, so every fault counted as found | they begin with a control run without a fault. The "12 of 12" in the testing report is from before that and stands |
| TC-180 failed now and then on Ubuntu | Java's HTTP client drops about one request in 2 million; the test no longer counts that against the server |
| Some browser tests lived on what the others had left behind, and failed now and then | each begins with a tidy venue; they pass in reverse and in random orders too |
| Some tests judged how busy the computer was, and failed now and then | their limits sit just below what the fault itself would take |
| `CrowdMonitor` was growing with every fix | `SavedState`, `DutyPhone` and `CheckRunner` are classes of their own |
| Every search in the balanced tree wrote down its path for a display only the tests use | only when asked to |

### How it was checked (rounds 11 to 16)

| Check | Result |
|---|---|
| The review's attacks again, on the finished program (real servers, a disk that is really full, `kill -9`) | 28 of 28 safe; the flood of half-sent requests delays others for up to 6 seconds (a known limit, below) |
| Failover with real network cards taken away (Linux network namespaces) | 4 runs: never two servers in charge |
| The server killed right after its answer, alone and with a standby (`kill -9`) | everything that was answered is there: 24 of 24 |
| The first drill, 20 minutes in real time: the server started again with the script, four scouts' pages, a console, a visitor | played five times from beginning to end; in the end a script compared the 55 things that the plan promises with what the phones and the console showed: all 55 were there |
| JUnit, the 190-case suite included | **1,410 tests, 0 failed** (each system leaves out the one to three that are only for another one) |
| Coverage | **95.2% of lines, 86.5% of branches** (round 9: 92.3 and 81.1) |
| A fire in every public area of the three sample venues (`DangersTest`) | nobody is led through it, and everybody who has another way gets one |
| 145 faults planted in the program on purpose, 120 of them faults of rounds 11 to 16 | all 145 noticed; five of them only after this check had shown that a test was too weak |
| 72 faults planted in the web pages (`web_faults.py`) | all 72 noticed; four of them only after this check had shown that a test was too weak |
| Web consoles, scouts' and visitors' pages in Chrome | 79 of 79 |
| The same in WebKit | 72 of 72; the other 7 need what only Chrome can be told to do, such as losing the network |
| The finished jar in containers: start, crash, restart, a standby that takes over | 7 of 7 |
| On Windows (GitHub's computers): the firewall lets phones through after `allow-phones.bat`, and Windows says itself that it is kept awake until the server ends | both seen by a test |
| Compiler warnings (`-Xlint:all`), tests included | none |

## What still keeps it from 10

1. **No person who knows about fires has read what the program tells people in one.** The rules of rounds 12 to 15 (who is sent in,
   who stops, who is held back, what a visitor is told) are common sense put into code by an assistant. A safety officer has to read them:
   `docs/CrowdWatch_Questions-for-the-Safety-Officer` is a sheet of 25 of them to say yes or no to.
2. **No person has reviewed the code.** `REVIEW-GUIDE.md` is ready for one, and says where to begin.
3. **No real control room has used it, and no real phone.** The owner tested the version before round 11 on Windows. This one has
   changed a lot, so it needs that test again, and then the exercise of `docs/CrowdWatch_Drill-Plan`, before any real venue depends on it. The scouts'
   page was tried with the screens and the touch of phones, in Chrome and in WebKit, not on a phone: above all, whether an iPhone
   that is switched to silent rings is not known. Firefox was not tried.
4. **Nobody from outside has tried to break in.** The attacks were made by the assistant that wrote the fixes.
5. **Every new feature is built three times**, for the desktop, the web and the simple console, and pull request 21 holds five rounds of
   work at once. `App` also writes many class names in full where an import would do.
6. **The desktop console is the least tested part**, at 74% of its branches.
7. **Known limits:** the program does not see smoke, a locked door or a blocked exit by itself; somebody has to raise the alarm or
   mark the place. Where a unit is between two places is an estimate from the walking times. A laptop whose lid is closed sleeps,
   whatever the program asks for. Counts of sensors from the last 2 seconds are lost with a killed server; what was answered is not.
   While somebody floods the server with 700
   half-sent requests, whoever connects anew is cut off for up to 6 seconds and has to try again, which the pages do by
   themselves; an SOS from a phone that was already connected arrived at once (6 of 6). While such a flood goes on (1,000 a second)
   every SOS arrives at the first try, but 5 seconds late. While a stranger behind the same router tries keys, a phone that has
   never been used there before has to wait. Daily backups keep erased personal data
   for up to 7 days.

# Earlier rounds

Their ratings were too high, for the reason given at the top. What they describe was done. Results of `line_mutants.py` and
`seeded_faults.py` from after 16 December mean nothing; PIT's do, because it checks first that the tests pass.

First rated on 15 December 2026 on `main` after PR #17 (6.5 out of 10), then cleaned up on the branch
`claude/ecstatic-planck-6r4y3j` in nine rounds (7.5, 8, 8.5, 9, 9.5, 9.5, 9.5, 9.5, then 9.7). Round 7 measured it with the usual
quality tools against set targets; round 8 fixed the slow requests it found and tested the rarer paths; round 9 worked through
the list of what kept it from 10. Round 10 is the Windows work, tested by the owner on a real Windows PC, and the
faults found while bringing it to `main` in PR #19. Method lengths are measured from the compiled line tables, on versions
formatted the same way, so they compare fairly.

## Round 10: Windows, and what bringing it to `main` found

**Faults in the program, found on Windows.** The owner ran it on a real Windows PC; CI now runs the JUnit tests there too
(`testing/run-junit.bat`, headless on `windows-latest`).

| Fault | Effect | Fix |
|---|---|---|
| A user profile that refuses local socket files | On such a PC Java's network selectors failed ("Unable to establish loopback connection"): no server, web console, feed or standby, and not one main-suite case ran | `App.useSocketFolder` puts those files in `crowdwatch-data\sockets` (or `%ProgramData%\CrowdWatch\sockets`); 190 of 190 on that PC |
| Launchers called `find-java.bat` by bare name | With `NoDefaultCurrentDirectoryInExePath` set (security hardening) every launcher failed | They call `"%~dp0find-java.bat"` |
| Ending the task on Windows gives no chance to save | Up to a minute of changes lost on "end task", closing the window or uninstalling the service | `stop-server.bat` / `.sh` ask the server to save and exit through `crowdwatch-data/stop-<venue>` and wait for it; the service uninstaller does the same |
| `add-user` on Java 22+ | `System.console()` exists without a terminal there, so a script read two empty passwords and was told "The passwords differ" | It now says "No console: set CROWDWATCH_PASSWORD" |
| Derby kept its error log open wherever the first database put it | Windows could not delete that folder | `Database` sets `derby.stream.error.file` explicitly; the test scripts put it in `build/` |
| The main suite had no guard per scenario | One exception ended the run: every later part silently did not run and no total was printed (a break in SOS hid 136 cases) | Each part and scenario runs in a guard and counts as one failure; a full run checks it reached all 190 cases. Proved by a `SuiteTest` case that breaks SOS on purpose |

**Faults found in PR #19.**

| Fault | Effect | Fix |
|---|---|---|
| `Accounts.save()` judged old sessions by the real clock | Every other `Accounts` method uses the time its caller gives (the server's clock, which a drill can set). Under a test's fixed date or a drill clock, saving dropped live sessions. It broke TC-119 on 2 Dec and `AccountsTest` on 18 Dec | `save()` uses the latest time given to `login()` or `session()`, and keeps every session until one is given. `AccountsTest` is back on its fixed date (fails before, passes after); a new test pins that sessions expired over a day ago are still left out |
| `FolderFeed`, `PollFeed` and `DrillScript`: `stop()` did not wait | A scan, poll or drill step under way could still change the monitor, or hold the feed folder open, after `stop()` returned. Windows CI failed `FeedsTest` on 1 of 2 runs of the same commit, as the temp folder could not be deleted | `Feeds.shutDown()` waits up to 5 s for that run, outside the feed's lock, and not when the caller holds the monitor's lock (a venue switch, where the run waits for that lock); `CrowdMonitor.heldByThisThread()` tells which |

**Tests that were wrong, not the program.** `AutosaveTest` closed its database while a save could still run, and waited
only 5 s for a first save that takes longer on a CI runner. `LauncherTest` read the output just before the autosave line
it checks. All three now wait for what they check.

**Also added.** Desktop console tests for the warnings an operator must not miss (an unreachable unit, a lost person still
missing, doubtful sensor data, an evacuation in progress: each shows while true and goes when it ends) and for starting
and stopping the network server.

**Checked.** 190/190, JUnit **994/994** on Linux (was 988), lint clean, and CI on Ubuntu and Windows on PR #19's last
commit. Coverage was not measured again this round, so the round 9 figures stand.

## Round 9: the list of what kept it from 10

| Item | Before | After | How it was checked |
|---|---|---|---|
| Desktop console (`fx`) branches | 60.4% | **66.1%** (lines 90.5%) | JaCoCo; new operator tests for file pickers (report export, CSV import, a broken venue file), switching venue and back, reset to sample data, a fresh console's venue chooser and sign-in with two-step set-up, a cancelled sign-in, and quitting with Cancel and Yes |
| `CrowdMonitor` | 1,848 lines | **1,670** | Views, officer actions and unit actions moved to `Views`, `OfficerActions` and `UnitReports`; old vs new 0 differences (301,800 model answers, 3,062 web requests) |
| Planted faults caught in the automatic rules (PIT, core tests) | `AutoRules` 52.9%, `Staffing` 40.9% | **85.3%, 87.4%** | 6 new test classes that pin the exact words and counts: sensor health, scheduled events, reinforcement messages and edges, crowd flow, follow-through messages |
| Changes lost if a server with no standby is killed | up to 60 s | **about 2 s** | a save 2 s after each change; a test kills the real server 5 s after a change and finds it after the restart (lost with the new save switched off) |
| Speed limits | a proposal | **set, and checked on every build** | `SpeedLimitsTest` (real server, real HTTP) and `OperationLimitsTest` (the JMH operations) |
| Review | none | **`REVIEW-NOTES.md`** | an independent pass by the assistant, labelled as such; not a teammate's review |
| JUnit | 892 | **988**, all passing | `run-junit.sh` |

**Four real faults found and fixed.**
1. **A deadlock when switching venue in the desktop console.** The switch held the monitor's lock and then loaded from the database. A save takes those two locks in the other order. The new switching test hung about 1 run in 22, and the thread dump showed both threads waiting. The switch now stops the autosave and loads outside the monitor's lock. The test then passed 30 runs in a row.
2. **The witness answered every request about 40 ms late.** The JDK reads its HTTP settings when a process creates its first server. Only `ApiServer` set TCP_NODELAY, and the witness never loads it. On the real jar: 44 ms a reply before, 1 ms after. A launcher test starts the real witness; it failed at 43 ms without the fix.
3. **Staging for a scheduled event could pull a unit off another area of the same zone,** which then needed a unit of its own. Units already in the zone now stay where they are.
4. **Dead code in the event rule:** two automation checks that could never be false. They are gone, and a test pins what really happens with automation off.

Details, and what was noted but left alone with the reasons, are in `REVIEW-NOTES.md`.

**Checked.** Against the round 8 jar: MonitorCheck 0 differences (150,900 answers per seed, 2 seeds), the API checker 0 of 3,034, accounts 0 of 28. Those checkers have no scheduled events, so fault 3 is covered by `ScheduledEventsTest` instead. 190/190, JUnit 988/988, lint clean, and CI on Ubuntu and Windows.

## Round 8: slow requests, the desktop console and the rare error paths

| Item | Before | After | How it was checked |
|---|---|---|---|
| Slowest request under stress | 2,474-3,009 ms | **286 ms** | JMeter stress run again (100 consoles, 50 sensors, 10 operators, no waits, 60 s, a save every 20 s): 399,309 requests, 0 errors, p95 57 ms |
| Desktop console (`fx`) branches | 49.5% | **60.4%** (lines 83.7%) | JaCoCo; 11 new operator tests, the class run 6 times in a row without a failure |
| `db` / `net` branches | 79.9% / 77.7% | **86.8% / 79.4%** | JaCoCo |
| Whole program | 78.2% branches, 88.9% lines | **81.1%, 92.3%** | JaCoCo; core logic 91.4% |
| JUnit | 849 | **892**, all passing | `run-junit.sh` |

**The slow requests were the autosave.** In round 7 the slowest requests (up to 2.5 s) were all
changes and all in one second, which was the first autosave. A thread dump showed every change
waiting in `Database.auditSink`: each change writes an audit row, and that write took the same lock
that `save` holds for its whole database write. Reads never waited. Audit rows now have their own lock.
A save never touches the audit table, so the two do not need to wait for each other. The first audit
row may have to create the tables, so it still waits for a save. `copyMarked` (a standby's starting copy)
and `replay` take both locks, so a copy and its journal mark still agree. The lock order is always the
database first, then the audit lock, so they cannot deadlock. A new test holds the save's lock and checks an audit row is still written.

**Rare error paths tested.** `ApiErrorPathsTest` calls the less used endpoints over HTTP with bad
input: words where numbers go, an unknown source, unknown areas and incidents, missing text, the account
endpoints with no logins, the classic page's redirect, and the health check failing when saving
stops. `StorageFailureTest`: a save that cannot write hands its records to the next save; a backup
copy that cannot be written is reported and the save still works; a broken backup is not restored and
the current data is put back; a standby replay that fails halfway is rolled back; the journal drops its
oldest entries past its limit. `VenueFileTest`: missing, non-text and broken venue files, and a map
drawing that is deleted or is a folder.

**Two error messages changed, nothing else.** A word in a number field answered
`For input string: "bc"` for `abc` (the first letter was cut off as if it were the I of I1001). It
now says `not a number: abc`. An unknown source now lists the allowed ones instead of naming the Java
enum. Both are still HTTP 400.

**Checked as before.** Against the round 7 jar: MonitorCheck 0 differences (150,900 answers per seed,
2 seeds); accounts 28 of 28 the same; the API checker 7 differences in 3,034 requests, every one the
`not a number` message above (same status, same headers). 190/190, JUnit 892/892, lint clean, and CI
on Ubuntu and Windows.

## Round 7: measured against targets

| Check | Tool | Target | Result | Met |
|---|---|---|---|---|
| Branch coverage of the core logic | JaCoCo 0.8.12 | ≥ 80% | **90.5%** of branches in `core`, `ds`, `model`, `util` (whole program 78.2%, lines 88.9%) | yes |
| Mutation score | PIT 1.17.1, default mutators | ≥ 70% killed | **75.7%** (2,103 of 2,779; test strength 80%) on `core`, `model`, `ds`, `util`; was 41.9% | yes |
| Static analysis | SpotBugs 4.8.6 + FindSecBugs 1.13, PMD 7.7 | no serious issues | none in SpotBugs' "scariest" rank; one "scary" (lazy init on the FX thread only); every security finding triaged as a false positive with its reason. Fixed: locale bug, a field read without the lock, a dead parameter, default charset | yes |
| Integration tests | Testcontainers 2.0.5 (Docker) | main paths and failures | 7 tests on the real jar in containers: start, incident life, restart, wrong key, bad input, process killed, standby takeover. In CI (Ubuntu) | yes |
| Dependencies | OWASP Dependency-Check 11.1.1 | no open high/critical | none in what ships (Derby 10.17.1.0, JavaFX 21.0.5). Test tools: commons-lang3 upgraded to 3.18.0 (a medium CVE); the rest are false matches (monocle matched as the JDK, "LINE" app) | yes |
| Code scan | Semgrep (java, owasp-top-ten, security-audit, secrets) | no open high/critical | **0 findings** in 141 files; 7 reviewed and suppressed with the reason above each | yes |
| Speed | JMH 1.37, JMeter 5.6.3 | none set: proposal | `testing/perf/README.md`, `testing/load/README.md`: 6,540 requests/s at p95 59 ms, no errors | proposal |

**A real bug fixed: Turkish locale.** On a computer set to Turkish, `"critical".toUpperCase()` gives
"CRİTİCAL", so a venue file with lower-case priorities was refused and `--user name officer` failed.
Every case conversion now uses `Locale.ROOT`; two tests run under a Turkish locale.

**Faster evacuation planning.** The planner reads each area once per plan instead of once per link of
every search: a 400-area plan went from about 270 ms to 65 ms while holding the write lock. Same plans
(old and new jars identical on six venues at three seeds), 190/190, and the checkers show 0 differences.

**Tests.** 289 more focused JUnit tests (849 in all, all passing): occupancy and trend, evacuation,
an incident's life, SOS and the gate count, message delivery, crowd levels, routes, the handover
report, lost persons found, records and reports. Each was written against the rule, and PIT confirms
it: the classes it covers went from 0-55% to 72-100% of mutants killed.

**Found, not changed:** a server with no standby loses up to one autosave interval (60 s) of changes
if its process is killed (shown by an integration test). A standby follows each change as it happens,
so it is the protection against this.

**For the reviewer:** `REVIEW-GUIDE.md` gives a reading order and the five parts hardest to explain.


## Round 6

| Area | Round 5 | Now | What changed |
|---|---|---|---|
| Structure | 9 | **9.5** | The three large classes are split, with no change in behaviour. `ApiServer` 1,585 → **1,021** lines (`SignIn` takes sign-in, sessions and permissions). `AutoRules` 1,530 → **664** (`PublicSigns`, `LostPersons`, `HandoverReport`, `Shifts`, `Staffing`). `CrowdMonitor` 2,024 → **1,847** (`VenueLoader`, `TimedChecks`). |
| Tests | scenarios | **one behaviour each** | 14 new JUnit classes with **248 focused tests**, each checking one rule: timed checks, venue loading, public signs, shifts, lost persons, follow-through, evacuation proposals, the control room, venue profiles, accounts, the database, staffing, sign-in and the API extras. JUnit **560 tests** (was 312), all passing. |
| Coverage | 85.9% / 70.5% | **88.0% / 75.1%** | Lines / branches. `core` branches are at 82%, `net` 78%, `db` 80%. |

**Why `CrowdMonitor` keeps one lock.** It is still right. One action (an SOS, a unit report, a
resolve) changes several parts at once: the incident, the unit, the occupancy and the audit trail.
Under one lock each action is all-or-nothing: a screen or API answer never sees half of it, and there
can be no deadlock between parts. The class comment now says this.

**The tests find faults.** Every new test class was tried against planted faults (a changed limit, a
missing check, a reversed comparison): **47 of 50** were caught. The 3 that were not all behave like
the correct code in real use, for example a second guard behind one that already stops the case.

**Checked as before.** After each split: lint clean, the 190-case suite 190/190, and the checkers
against the jar from before it, **0 differences** (MonitorCheck 150,900 answers per seed, the API
1,517 requests per seed, accounts 28). A fault planted in the `AutoRules` move (drafts not withdrawn
when a person is found) was caught by MonitorCheck, the suite and JUnit. CI passes on Ubuntu and Windows.


## Round 5

| Area | Round 4 | Now | What changed |
|---|---|---|---|
| Correctness and tests | 9.5 | **10** | The one flaky test is understood and fixed (below). Every part of the evidence suite is proven independent: `SuiteTest` runs each of the 25 parts on its own in a fresh copy of the program folder and compares every case with the whole run. Coverage **85.9% of lines, 70.5% of branches** (was 82.5 and 66.8). JUnit **312 tests** (was 269). |
| Structure | 8.5 | **9** | Two more owners out of `CrowdMonitor`: `Occupancy` (counts, levels, trend, automatic incidents) and `UnitReports` (messages, position, duty, battery, status). 2,243 → **2,024** lines. |
| Test set-up | needs a display | **runs anywhere** | The desktop console tests run without a display on JavaFX's headless platform (Monocle). CI runs everything without one, and the console tests once more on a virtual display. |

**The flaky console test.** It failed three times (twice in CI, once in a local coverage run), never on
its own, with "no button Escalate" or "no button Resolve...". The cause: the console rebuilds the
incident panel every few seconds, and the buttons inside its scroll pane only join the scene at the
next layout pass. A probe confirmed it: straight after a rebuild the panel's heading is found and its
buttons are not; one pass later they are. The console was right; the test looked too early. It now
waits for a button before pressing it. The test has passed every run since, including 25 runs in a row
on one CPU (15 without a display, 10 with one).

**The launcher.** Round 4 called the `gui` package "the old Swing console". That was wrong: it is the
command line (`crowdwatch.gui.App`: server, drill, standby, witness, hand-back, restore, users, sites,
audit check). `LauncherTest` now runs it as a separate program in its own data folder, as an
administrator would, and checks its output, exit codes and files. The servers are real: one answers
HTTP, saves when stopped and loads what it saved; a standby with a witness takes over when the main
server stops. Coverage of `gui`: 7% → **67%**. `FeedsTest` covers the sensor feeds: `feed` 66% → **83%**.

**Independent parts.** Run alone, 24 of the 25 parts already gave the same results. Part O did not:
it used whatever time the part before it had left on the test clock. It now sets its own start time,
and the whole run's 190 results are unchanged.

**Checked as before.** Each move out of `CrowdMonitor` was compared with the jar from before it
(MonitorCheck, the API and accounts checkers): **0 differences**. A planted fault in the trend warning
gave MonitorCheck 110 differences. A planted fault in the battery warning (15% made 14%) was found by
neither checker, so `UnitReportsTest` pins those rules at their edges, and it finds it.


## Round 4

| Area | Round 3 | Round 4 | What changed |
|---|---|---|---|
| Correctness and tests | 9.5 | **9.5** | Coverage is measured now (`testing/run-coverage.sh`, JaCoCo): **82.5% of lines, 66.8% of branches** (core 92%, net 89%, desktop console 71%). JUnit grew from 59 to **269 tests**: each of the 190 suite cases is now its own JUnit test (`SuiteTest`), and CI runs the whole JUnit set, console tests included, under a virtual display and keeps the coverage report. |
| Structure | 8 | **8.5** | `CrowdMonitor`'s state now has six owners: `Routing`, `CrowdLevels`, `AlertLog`, `ArchiveQueue`, `Supervision` and `Dispatch` (queues, assignment, escalation). 2,522 → 2,243 lines. |
| Duplication | 8 | **9.5** | Hand-written JSON: 28 → **0**. One writer, `util.Json`, for the API, the gateway, the witness, the notifier and the reports. |
| Desktop console | smoke test only | **behaviour tests** | `DesktopConsoleTest` uses the console as an operator does (buttons, fields, dialogs): report an incident, escalate and resolve it, start and end an evacuation, cancel a confirmation, put out and close a lost-person lookout, plan a route, filter alerts. It found a deliberate fault (Escalate wired to the wrong action) that FxSmoke cannot. |

The data folder can be set (`-Dcrowdwatch.data=...`, `App.DATA_DIR`), so the tests never touch a real
`crowdwatch-data` folder. Reports' JSON now escapes control characters, as the API does, instead of
dropping them; this is the only change in output, and it was decided, not slipped in.

Checked as before: every change compared with the jar from before it (MonitorCheck, the API and
accounts checkers, start-up, FxSmoke): **0 differences**. A planted fault in `Dispatch` (a unit that
stays busy) gave MonitorCheck 2,596 differences. Another one (the language penalty 5 → 15) was **not**
found by MonitorCheck, so `DispatchTest` was written, and it finds it.

## Round 3

| Area | On main | Round 1 | Round 2 | Now | What changed in round 3 |
|---|---|---|---|---|---|
| Correctness and tests | 8 | 9 | 9.5 | **9.5** | The checkers grew: MonitorCheck now also moves people, runs gate counts, hands over between servers, sends to unit radios that fail every 7th message, and compares the report files; the console smoke test presses every report and data-structure button and opens the account dialogs (17 screens). |
| Naming and comments | 8 | 8 | 8 | **8.5** | The test groups are named for what they test (`webConsole`, `standbyChangeStream`, ...) instead of `partA` to `partAC`; the part letters stay in their comments and printed headings. |
| Structure | 5 | 6.5 | 7.5 | **8** | 9 new classes, each with one job (below). `FxApp` 2,818 → 1,672 lines, `CrowdMonitor` 2,837 → 2,522. No production method is over 60 lines. |
| Density | 5 | 8.5 | 8.5 | **9** | One format (palantir-java-format, 120 columns); lines over 120 characters: 10% → 1%. |
| Duplication | 6 | 7 | 8 | **8** | Hand-written JSON pieces: 282 on main → 50 → 28. |
| Compiler warnings | not checked | | | **10** | None with `-Xlint:all`, and CI now fails on any new one. The only category left out is `[try]`, for the lock idiom `try (var lockHeld = m.read())`, which never names the variable on purpose. |

### New classes in round 3

| Class | Was in | Holds |
|---|---|---|
| `core.Evacuation` | `CrowdMonitor` | the running evacuation: zone, plan, units told, clear time, restore after a restart |
| `core.GateCounts` | `CrowdMonitor` | the gate-count check: baseline, people in and out, the reconcile alert |
| `core.UnitDelivery` | `CrowdMonitor` | messages to unit radios and phones, failed deliveries, standby hand-over |
| `core.SosResponse` | `CrowdMonitor` | an SOS: nearest unit, backup alerts, taking a unit off a low-priority task |
| `fx.OverviewScreen` | `FxApp` | key numbers, floor plan, charts |
| `fx.EmergencyScreen` | `FxApp` | SOS, evacuation with its plan on the drawing, the proposal, lost persons, public messages |
| `fx.IncidentDrawer` | `FxApp` | the incident details panel |
| `fx.AccountDialogs` | `FxApp` | sign-in, two-step set-up, users, device codes, the audit log |
| `fx.ScreenTexts` | `FxApp` | the Reports and Data-structures texts |

`CrowdMonitor` keeps its public methods, each taking the lock and handing over to the class that does
the work, so nothing that calls it had to change.

## Long methods

| | On main | Round 1 | Round 2 | Now |
|---|---|---|---|---|
| Production methods over 100 lines | 14 | 9 | 0 | **0** |
| over 80 lines | 20 | 15 | 1 | **0** |
| over 60 lines | | | | **0** |
| over 50 lines | 48 | 45 | 33 | **6** (longest: `ApiExtras.handle`, 54) |
| Longest test method | 4,467 (`TestRunner.main`) | 459 | 459 | **311** (`serverExtras`: one server, many requests) |

Split in round 3 (round 2's list is in the git history of this file): `Reports.json/csv/html` (one
helper per row type), `ApiViews.overview/venue/unit`, `ApiExtras.metrics/handle`,
`AutoRules.reinforce/found/followShift`, `QrCheck.decode` (format, modules, codewords, blocks, syndrome),
`App.main` (server and desktop), `Database` upgrades (a table of steps), `Restore`, `Accounts`,
`EvacuationPlanner.bestExit`, and in the tests Part M (now Parts M and N) and Part O (five methods).

## How each change was checked

Every change was compared against the jar from before it, never just "the tests pass".

| Change | Safety net | Result in round 3 |
|---|---|---|
| `CrowdMonitor` and the classes taken out of it, `AutoRules`, `Reports` | `testing/refactor/MonitorCheck.java`: old and new jars in separate class loaders, on a clock the check moves, through simulated hours of events on 4 venues (crowds, incidents, people moving, gate counts, hand-over, failing radios, lost persons, reports) | 4 seeds, 452,700 answers each: **0 differences** |
| HTTP API | `testing/refactor/api_check.py`: the old jar twice (as a control) and the new jar answer the same requests | 3 seeds, 1,517 requests each: 0 differences |
| Account and data-protection endpoints | `testing/refactor/accounts_check.py` | 28 of 28 answers the same |
| Start-up (`App`) | server, drill and drill-with-script started from both jars, console output compared | The same lines in all 3 modes (two threads print at start-up, so their order varies, as it does between two runs of the old jar) |
| Desktop console | `testing/refactor/FxSmoke.java` under a virtual display, old and new jar run at the same time of day | 17 screens, the same scene graphs line for line (3,979 lines) |
| Test suite renames and splits | the suite's whole output compared line by line | The same 190 results; only timings differ, and one trace that printed array hash codes now prints its rows |
| Everything | 190-case suite, 59 JUnit tests, GitHub CI on Ubuntu and Windows, and now a warnings check | All pass |

Each checker was first run with the old jar on both sides (it must find nothing), and then against a
deliberate fault (it must find it): the API checker gave 126 differences for one changed character,
MonitorCheck 559 for one changed comparison in the follow-up rules.

`.git-blame-ignore-revs` lists the formatting commit. Run
`git config blame.ignoreRevsFile .git-blame-ignore-revs` and `git blame` shows who really wrote each
line.
