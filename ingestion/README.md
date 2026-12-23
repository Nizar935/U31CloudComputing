# Traffic record receiver

This is the part I added after the replay tool. It gives us a real `POST /records` endpoint to send rows to. On my laptop, the receiver checks each row and writes it to a local queue. We can open the queued file and match its ID to the row we sent.

## Try it locally

From the project root, build the receiver with Maven and JDK 17 or later. The first build downloads the Java libraries. If Maven isn't on your PATH, open `ingestion/pom.xml` as a Maven project in IntelliJ and run the `verify` goal there.

```powershell
mvn -f ingestion/pom.xml verify
java -jar ingestion/target/traffic-ingestion.jar
```

Leave that window open. In another PowerShell window at the project root, send ten rows to it.

```powershell
$replay = "ug31-cloud-ids/src/main/java/ids/replay/TrafficReplay.java"
java --source 17 $replay data/UNSW-NB15_1.csv first-run 10 1 "http://127.0.0.1:8080/records"
```

The sender should report ten accepted. The receiver prints the queue folder when it starts. By default it's `ug31-records` inside the system temp folder. Each accepted send leaves one JSON file there, including `runId`, `recordId` and the 47 traffic fields. The files stay there after Ctrl+C. To choose another port or queue folder, pass both after the JAR name.

## What counts as accepted

An HTTP `202` reply includes the run ID and record ID. It means the queue accepted the row. The worker will add the prediction later. The receiver checks for both IDs and the 47 named text fields from the dataset guide. Empty feature strings are allowed because some CSV fields are blank. A row with a missing feature or either answer column gets a `400` response.

If the queue can't confirm a send, the receiver returns `503`. Retrying with the same IDs lets the worker recognise a repeat delivery.

## When we connect the team queue

The local run needs no AWS account. For the AWS version I added a Java Lambda handler that uses the same checks and sends the record to a standard SQS queue. The handoff for Muhammed is:

- API Gateway HTTP API route `POST /records`, payload format `2.0`.
- Lambda handler `ids.ingest.IngestionLambda::handleRequest`, using the packaged `traffic-ingestion.jar`.
- Set `QUEUE_URL` to the queue URL and give the Lambda execution role `sqs:SendMessage` on that queue.
- The worker reads the JSON message body and keeps the original run ID and record ID with its prediction.

The Maven tests exercise both paths on the laptop. The SQS test uses a local stand-in, so the team still needs to run a send against its deployed queue.

## Worker and dashboard settings

The worker passes the message’s `features` map to `IdsModel.predict`. It saves the original `runId` and `recordId`, the model version and the returned class with `PredictionStore.save`. A successful save (including an identical retry) is the point where the worker can acknowledge the message. A conflicting result or failed write needs to go through the queue retry policy.

| Component | What we need in the team deployment |
| --- | --- |
| Results table | DynamoDB string partition key `runId` and string sort key `recordId`. Create the local secondary index `byStoredAt` with partition key `runId`, numeric sort key `storedAtMillis` and projection `ALL`. |
| Worker | The worker task role needs `dynamodb:PutItem` on the table. Use a different run ID for each model so their results can be compared. |
| Dashboard service | Package `results-api/pom.xml` and run `java -jar results-api.jar serve 8081`. Set `RESULTS_BACKEND=aws`, `RESULTS_TABLE` to the team table and `RESULTS_BIND_HOST=0.0.0.0` inside the container. Use the team region and an ECS task role. |
| Dashboard reads | `dynamodb:GetItem` for one result, `dynamodb:Query` on the time index for a run, and `dynamodb:Scan` on the table for the run picker. Browsing reads up to 100 records at a time. Live updates query only the selected run. |
| Load balancer | Forward to port 8081. `GET /health` checks that the service is responding. Open a known run to check the table connection too. Keep analyst access restricted to the team. |

The current sender posts plain JSON. We’ll need the endpoint and its access method before sending to AWS. If the team chooses IAM on API Gateway, the sender will need SigV4 request signing.
