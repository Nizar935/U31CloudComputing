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

## Check the predictions

With DynamoDB Local running, we can check the whole path on the laptop. From the root, use the same `DYNAMODB_LOCAL_URL` and `RESULTS_TABLE` as the dashboard. The defaults are `http://127.0.0.1:8000` and `ug31-results`.

After a laptop restart, we can start a fresh local setup by running this in the folder containing `DynamoDBLocal.jar`. Leave that window open and use the defaults in a second terminal at the project root. This setup keeps the database on disk between sessions.

```powershell
java "-Djava.library.path=./DynamoDBLocal_lib" -jar DynamoDBLocal.jar -sharedDb -port 8000 -disableTelemetry
```

```powershell
.\results-api\check-local-replay.cmd
```

This sends the first 12 rows of `UNSW-NB15_4.csv` at up to 10 rows per second. To watch it happen, give the replay a fresh ID and slow it down. Here we send 30 rows at one per second:

```powershell
.\results-api\check-local-replay.cmd team-live data\UNSW-NB15_4.csv 30 1
```

Open `team-live` on the dashboard and choose **Start live updates**. The page refreshes every 10 seconds. We use a local file queue to pass the records to Muhammed’s worker in batches of up to 10. The worker runs Nizar’s saved model and writes the predictions to DynamoDB Local.

After the replay, we check every record ID, prediction and alert against the model’s output for the original CSV row. This checks that the parts work together. We still need the held-out rows and their labels to measure accuracy. Reuse a run ID to check redelivery, or use a fresh one for timing.

To open the dashboard after a fresh start, package `results-api/pom.xml` using IntelliJ’s Maven **package** goal or the first command below. Start the server with the second command using the same table settings.

```powershell
mvn -f results-api/pom.xml package
java -jar results-api/target/results-api.jar serve 8081
```

Open [the dashboard](http://127.0.0.1:8081/), choose **model-check**, and click **Start live updates** to follow that run. Each row shows the predicted class and model version. A manual `save` command shows whichever label we typed. The replay check runs the actual model.

## First test with the team worker

Use a fresh run ID for each model and replay the same file, row count and rate. Once the worker finishes, we can check the results from either backend. For example, if the sender reported 12 accepted for a run called `team-first`:

```powershell
java -jar results-api/target/results-api.jar check-run team-first UNSW-NB15_4.csv 12
```

We expect 12 matched IDs, zero missing and zero unexpected. This command reads all pages for that run. For dashboard response time, open the browser’s Network tab, click **Refresh**, and record the duration of the dashboard page request. Use the same page size and load for both models. For the evaluation we'll need the agreed held-out rows and both saved models.

## Comparing the two models

Use the same headerless 49-column CSV, row limit and send rate for both runs. Ask Nizar for the agreed test rows and both model files. The local launcher takes an optional fifth argument for the path to a trusted team model. It records a version derived from that file. For AWS, set a different worker `MODEL_VERSION` for each model.

After both runs finish, use the results JAR with the same backend and table as the dashboard. For example, if we replayed 30 rows from `held-out.csv` under these IDs:

```powershell
java -jar results-api/target/results-api.jar compare-runs baseline-run selected-run held-out.csv 30
```

The report checks for the expected CSV row IDs, distinct model versions and timing data on every record. It prints mean and maximum queue latency in milliseconds. On the laptop the clock starts at the queued file’s last write. On AWS it starts at SQS’s sent timestamp. Both stop at the timestamp taken just before the DynamoDB write. The reported rate divides the row count by the time from the earliest queued row to the last pre-write timestamp, so it includes the pace we set on the sender. Compare runs within the same environment. Record the page response time separately, and use the deployment metrics for CPU and cost.

