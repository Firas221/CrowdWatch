# CrowdWatch as a software testing project

Five testing techniques applied to CrowdWatch, each with scripts you can run again. The results and what
they found are in `CrowdWatch-Testing-Report.html` at the top of the project.

| Technique | What it does here | Run (Linux or macOS, JDK 21+) |
|---|---|---|
| Unit testing (JUnit 5) | 269 tests: the data structures, crowd levels, dispatch, routes, the venue parser, the JSON writer, the desktop console used as an operator uses it (buttons, fields and dialogs; needs a display, so `xvfb-run -a ./run-junit.sh` on a Linux server), and each of the 190 cases of the main suite (`SuiteTest` runs it in the program folder) | `./run-junit.sh` |
| End-to-end testing (Selenium) | Drives the real web console in Chrome: sign in, every view, report an incident, live counts, Arabic, sign out | `python3 selenium/test_web_console.py` |
| Differential fuzzing | Random inputs to CrowdWatch's structures and to the Java library's, answers compared; mutated venue files checked against the parser's contract | `java -cp "build/main:build/fuzz:../source/lib/*" DiffFuzz [seed] [rounds]` |
| Mutation testing | PIT changes the compiled code automatically; `line_mutants.py` deletes chosen lines by hand. A good test suite fails for each change | `./run-pit.sh` and `python3 mutation/line_mutants.py` |
| Coverage | JaCoCo measures which lines and branches the main suite and the JUnit tests reach (the test code itself is left out); `build/coverage/index.html` shows each class line by line | `./run-coverage.sh` |
| Debugging | Reproducers and a scripted `jdb` session that traced the threshold bug to its cause | `debug/` (see the report) |
| Seeded faults and wrong tests | 12 realistic bugs planted to measure the suites (Mills' estimate); 8 deliberately wrong tests that must fail | `python3 mutation/seeded_faults.py` and `./run-wrong-tests.sh` |
| Refactoring | `VenueProfile.parse` restructured in 4 steps (Extract Method, remove duplication); every step checked against the build saved before refactoring on 20,004 venue files, error messages included | `refactor/check.sh` (save `build/main` to `build/pre-refactor` first) |
| Refactoring the HTTP API | `ApiServer` split into `ApiServer`, `ApiViews` and `AccountsApi`; the old jar (twice, as a control) and the new jar answer the same requests side by side (status, headers, body) | `python3 refactor/api_check.py [seed] [requests]` (save the old jar to `build/api-old/CrowdWatch.jar` first) |
| Refactoring the account endpoints | The account, device-code, two-step, audit and data-protection answers moved onto the `Json` writer; an administrator signs in (the two-step code is worked out by the check), manages users and devices, reads the audit log, searches personal data, and the old and new jars must answer the same (random codes, tokens and times masked). A run of the old jar against itself gives 0 differences | `python3 refactor/accounts_check.py OLD.jar NEW.jar` |
| Refactoring the monitor | Evacuation planning moved out of `CrowdMonitor` into `EvacuationPlanner`, and the longest methods (`VenueProfile.parse`, `AutoRules.handoverReport` and `followThrough`, `Reports.build`) split into named steps; the old jar and the new jar (each in its own class loader) get the same venues and random crowds, then two simulated hours on a clock the check moves (reports, acknowledgements, arrivals, SOS calls, closures, the automation after each) and the plans, clear times, routes, handover report and monthly report are compared; 40 venue files per round with one fault each (a line deleted or doubled, an area ID misspelt) must give the same loading error. Checked first with the old jar on both sides (0 differences), and it catches a seeded bug (a lost clear time) | `javac -d out refactor/MonitorCheck.java && java -cp out MonitorCheck OLD.jar NEW.jar seed rounds file.venue...` |
| Desktop console smoke test | `FxApp` started for real under a virtual display in an empty folder; each of the ten screens and the incident drawer is opened, then an officer checks in, evacuates a zone, reports a lost child, approves a public message and marks the child found; each screen's scene graph (numbers masked) written out with a picture, and any exception fails it. Two runs of the same jar give identical scene graphs and, apart from the clock and the pulsing glow on busy areas, identical pictures, so the old and new jars can be compared | `xvfb-run -a java -Dprism.order=sw -cp CrowdWatch.jar:javafx/*:out FxSmoke airport OUT` (compile `refactor/FxSmoke.java` against the jar first) |

Tools in `lib/`: JUnit Platform Console Standalone 1.11.3, PIT 1.17.1 with its JUnit 5 plugin 1.2.1,
Apache Commons Text 1.12.0 and Lang 3.17.0 (needed by PIT's reports). Selenium is the Python package
(`pip install selenium`); set `CHROMEDRIVER` to a driver that matches your Chrome's major version, and
`CHROME` to the browser if it is not the default one.

`run-junit.sh` compiles everything into `build/` first; the fuzzer, PIT and the mutation scripts use that build.
