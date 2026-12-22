# Traffic replay

Nizar and Muhammed, I put this together so we can replay the same traffic rows when we test our parts together. If you guys want to see what the sender reads, here's the command I use from the `U31CloudComputing` folder in PowerShell. It needs JDK 17 or later.

```powershell
$replay = "ug31-cloud-ids/src/main/java/ids/replay/TrafficReplay.java"
java --source 17 $replay data/UNSW-NB15_1.csv demo 10 1
```

I called this run `demo`. It prints the first 10 rows at one row per second. Each row keeps an ID like `UNSW-NB15_1.csv:1` so we can match a prediction back to the original row later.

Each record has 47 traffic fields under `features`. I left `attack_cat` and `Label` out of the records we send because those are the answers we'll use to check the predictions.

## How I tested it

I used a small receiver on my laptop to check that the rows actually arrived. If either of you wants to try the same check, this command starts the receiver and runs the test. There's no account to set up.

```powershell
java --source 17 ug31-cloud-ids/src/test/java/ids/replay/TrafficReplayCheck.java
```

On the first run, all 10 rows should get through. On the second, I set the receiver to reject the last row so we can check the sender reports 9 accepted. The receiver stops when the test finishes.

When our API is ready, we can put its address at the end of the command. For example, if we run it on the same laptop as the sender, `localhost` means that laptop and `/records` is where our API would accept the rows.

```powershell
java --source 17 $replay data/UNSW-NB15_1.csv api-test 10 1 "http://localhost:8080/records"
```

