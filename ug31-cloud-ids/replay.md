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

This sends the first 12 rows of `UNSW-NB15_4.csv` to our receiver. The check loads Nizar’s saved model, predicts from the queued traffic fields and checks each stored ID against its CSV row. We can repeat the same run to check redelivery. If the model changes, pass a new run ID after the command.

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

