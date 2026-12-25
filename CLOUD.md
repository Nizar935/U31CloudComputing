# UG-31 Cloud-IDS: cloud infrastructure and DevOps (Member 2)

This is how a record gets from Sohaib's replay tool to a result in the database, running in AWS Academy
Learner Lab. Terraform builds all of it.

```
TrafficReplay ──> API Gateway ──> Lambda (Sohaib's ingestion) ──> SQS queue ──> workers on ECS Fargate ──> DynamoDB
                                                    SendRecords ──┘    │          ▲  (Nizar's model from S3)
                                                    (test shortcut)    ▼          │
                                               failed 3 times: dead-letter queue  autoscaling on "backlog per worker"
```

## What each file does

| File | Plain words |
|---|---|
| `ug31-cloud-ids/src/main/java/ids/cloud/Worker.java` | The chef. Takes up to 10 records from the queue, runs Nizar's model on them, saves each result to DynamoDB, then deletes them from the queue. A record is only deleted after its result is saved, so a crash loses nothing. |
| `.../ids/cloud/RecordMessage.java` | Reads the order ticket: the JSON Sohaib's Lambda puts on the queue (`runId`, `recordId`, `features`). |
| `.../ids/cloud/SendRecords.java` | Test shortcut: puts records straight on the queue, skipping the API, to test workers and autoscaling on their own. |
| `.../ids/cloud/Report.java` | Measurement tool: reads one run's results and prints latency, throughput, workers used and alerts. |
| `ug31-cloud-ids/Dockerfile` | Packs the worker, its libraries and the model into one container image. |
| `infra/*.tf` | Terraform: the whole AWS setup as code (API Gateway + Lambda, S3, SQS + dead-letter queue, DynamoDB, ECR, ECS Fargate, logs, autoscaling). |
| `.github/workflows/ci.yml` | On every push: run the tests and check the image builds. |
| `.github/workflows/deploy.yml` | Run by hand: test, build, push to ECR, roll out to ECS. |

## One-time install (Windows)

In PowerShell:

```powershell
winget install Docker.DockerDesktop
winget install Hashicorp.Terraform
winget install Amazon.AWSCLI
```

Restart PowerShell afterwards, start Docker Desktop, and check: `docker --version`, `terraform -version`, `aws --version`.

## Every lab session: log in

1. In AWS Academy, open the Learner Lab and click **Start Lab**. Wait for the dot to go green.
2. Click **AWS Details**, then **Show** next to *AWS CLI*. Copy the whole block.
3. Paste it into `C:\Users\<you>\.aws\credentials` (create the folder and file if missing), replacing what was there.
   The first line must be `[default]`.
4. Check it works: `aws sts get-caller-identity` (prints your account number).

These keys expire when the session ends (about 4 hours), so repeat this every session.

## First deployment

From the repo folder in PowerShell:

```powershell
# 0. Build Sohaib's Lambda jar (Terraform uploads it). In IntelliJ you can instead run the Maven "verify" goal
#    on ingestion/pom.xml.
mvn -f ingestion/pom.xml verify

cd infra
terraform init

# 1. Create only the image store first (the workers need an image before they can start)
terraform apply -target="aws_ecr_repository.worker"

# 2. Build the worker image and push it
$ECR = terraform output -raw ecr_url
$pw = aws ecr get-login-password --region us-east-1   # two steps: piping it breaks in Windows PowerShell
docker login --username AWS --password $pw $ECR.Split("/")[0]
docker build -t "${ECR}:latest" ..\ug31-cloud-ids
docker push "${ECR}:latest"

# 3. Create the model bucket (once per lab account; Learner Lab won't let Terraform manage S3 buckets)
$ACCOUNT = aws sts get-caller-identity --query Account --output text
aws s3 mb "s3://ug31-models-$ACCOUNT"

# 4. Build everything else
terraform apply
```

Type `yes` when Terraform asks. At the end it prints `records_endpoint`, `queue_url`, `results_table` and so on.

Check the worker started: in the AWS console, open **ECS → Clusters → ug31-cluster → Services → ug31-worker →
Tasks** (one task should be *Running*), or watch its log:

```powershell
aws logs tail /ecs/ug31-worker --follow
```

You should see `Model loaded: uses 20 columns ...` and `Worker ... reading https://sqs...`.

## Send test records

Needs the dataset in `data/` (Git LFS; GitHub Desktop downloads it). Use a **new run ID for every test**.

**End to end (the real path)**, with Sohaib's replay tool and the API URL from `terraform output records_endpoint`,
from the repo folder:

```powershell
$replay = "ug31-cloud-ids/src/main/java/ids/replay/TrafficReplay.java"
java --source 17 $replay data/UNSW-NB15_1.csv e2e-1 100 10 "https://abc123.execute-api.us-east-1.amazonaws.com/records"
```

It should report 100 accepted. Then in IntelliJ run `ids.cloud.Report` with program arguments `run=e2e-1`.

**Workers only (test shortcut)**, straight onto the queue, much faster than one HTTP sender. In IntelliJ, a run
configuration for `ids.cloud.SendRecords` with (your queue URL from `terraform output queue_url`):

```
queue=https://sqs.us-east-1.amazonaws.com/123456789012/ug31-records unsw=../data/UNSW-NB15_4.csv run=load-1 limit=2000 rate=100
```

Then `ids.cloud.Report` with `run=load-1`. Sohaib's results-api can show the same run: set
`RESULTS_BACKEND=aws` and `RESULTS_TABLE=ug31-results` and start it with `serve`.

## Test autoscaling

Send a burst much faster than one worker can handle with SendRecords, for example `run=burst-1 limit=50000 rate=1000`.
Then watch:

* **SQS → ug31-records → Monitoring**: messages available goes up, then down.
* **ECS → ug31-worker → Tasks**: more tasks appear (up to `max_workers`, default 5), then go away when the queue
  is empty (scale-in is slower on purpose).
* **CloudWatch → Alarms**: target tracking creates its own alarms; they show when it decided to scale.

Autoscaling reacts within a few minutes, not seconds. That is normal, and the queue holds the records meanwhile.

## Deploy with GitHub Actions

1. GitHub repo → **Settings → Secrets and variables → Actions → New repository secret**. Add
   `AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY`, `AWS_SESSION_TOKEN` from **AWS Details** (update them each session).
2. **Actions → Deploy → Run workflow**. It runs the tests, builds the image, pushes it to ECR and rolls it out.

`CI` runs on its own on every push and needs no AWS keys.

## Finish every session

```powershell
cd infra
terraform destroy
```

This deletes everything except the model bucket (including results and images), so the lab credit is not used
up while nobody is testing. `terraform apply` rebuilds it all next time, exactly the same, but you need to push the image again
(step 2 above) because ECR is deleted too. Save `Report` output before destroying.

## Measurements for the report

For each model (all features vs GOA-GA selected features), with the same records at the same rate:

| Measure | Where from |
|---|---|
| Latency (median, 95th percentile), queue to stored | `Report` |
| Throughput (records per second) | `Report` |
| CPU use | ECS → ug31-worker → Metrics (CPU utilization), or CloudWatch Container Insights |
| Workers used | `Report`, ECS tasks |
| Cost per 10,000 records | (Fargate vCPU-hours × price + GB-hours × price + SQS/DynamoDB requests) ÷ records × 10,000. Fargate task hours come from the test duration × workers. |

To run the all-features model, ask Nizar to also save it (e.g. `models/ids-model-all.bin`), upload it with
`aws s3 cp` to the model bucket, set `MODEL_KEY` to that key in `infra/main.tf`, and apply with
`terraform apply -var model_version=all-features` so every result is labelled with the model that made it.

## If something goes wrong

| Problem | Likely cause |
|---|---|
| `ExpiredToken` / `InvalidClientTokenId` | Lab session ended. Start it again and paste new credentials. |
| Task stops straight away with `CannotPullContainerError` | No image in ECR yet. Do step 2 of the first deployment. |
| Task starts then stops, log says `Set the environment variable` | The task definition is old; run `terraform apply`. |
| `terraform apply` says `traffic-ingestion.jar` not found | Build it first: `mvn -f ingestion/pom.xml verify` (step 0). |
| TrafficReplay gets HTTP 400 | The row is not a 49-column raw UNSW-NB15 line, or a feature is missing. HTTP 503: the Lambda could not reach SQS; check its log in CloudWatch (`/aws/lambda/ug31-ingestion`). |
| Records stuck in the queue, no task running | Check the log (`aws logs tail ...`). |
| Records in the dead-letter queue | They failed 3 times; look at one in SQS → ug31-records-dlq → Send and receive messages → Poll. |
| Autoscaling never adds workers | Container Insights may be off or not allowed in the lab, so "running workers" has no data. Check CloudWatch → Metrics → ECS/ContainerInsights for RunningTaskCount. If it is missing, switch to step scaling on queue depth alone (ask Claude for that version). |
| `AccessDenied` creating something | Learner Lab blocks it. Note which resource and we change the approach. |
| `reading S3 Bucket ... GetBucketObjectLockConfiguration ... AccessDenied` | Learner Lab blocks Terraform managing buckets. Create the bucket with the CLI (step 3) and run `terraform apply` again. |
| `docker login` fails with `400 Bad Request` | Windows PowerShell breaks the piped password. Use the two-step `$pw = ...` login above. |

## Learner Lab limits we work around

* Only `us-east-1` / `us-west-2`.
* No creating IAM roles: everything uses `LabRole`. **In the report**, say that a production setup would give
  each part its own least-privilege role (worker: read this queue, write this table, read this bucket only).
* Credentials expire every session, so GitHub Actions uses session keys stored as secrets instead of OIDC.
