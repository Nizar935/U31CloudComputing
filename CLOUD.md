# UG-31 Cloud IDS on AWS

We're using one project in London (`eu-west-2`). The replay sends records to API Gateway, Lambda puts them on SQS and the Fargate workers save their predictions in DynamoDB. The dashboard reads that same table.

## Checks before a test

Run these from the project root with Java 17 or later. The Lambda build produces the jar Terraform needs. The infrastructure tests use a mock AWS provider.

On the deployment laptop I use this in PowerShell to pick up the local tools and IntelliJ's Maven. Skip it if they're already on your path.

```powershell
$tools = "$env:LOCALAPPDATA\Programs\UG31Tools"
$maven = "C:\Program Files\JetBrains\IntelliJ IDEA 2024.2.3\plugins\maven\lib\maven3\bin"
$env:Path = "$tools\Terraform;$tools\AWS\Amazon\AWSCLIV2;$maven;$env:Path"
```

```powershell
mvn -f ingestion/pom.xml verify
terraform -chdir=infra init -lockfile=readonly
terraform -chdir=infra validate
terraform -chdir=infra test
```

For the real project we use AWS CLI browser login. On the deployment laptop, `ug31-tools` gets temporary credentials from the `ug31` CLI profile. Keep the profiles, local settings and Terraform state off GitHub. Only one person should manage the project state. We only need to log in again when the session expires.

```powershell
aws login --profile ug31 --region eu-west-2
$env:AWS_PROFILE = "ug31-tools"
terraform -chdir=infra plan
```

A plan previews changes. Applying it can use credits even with the workers switched off. Check the balance and agree the test window before applying anything.

## Starting and stopping a session

1. The first deployment uses `run_services = false`. This sets up the private model bucket, both model files, the image repositories, queues, results table and service permissions. There are no running tasks, dashboard load balancer or replay route.
2. Use the CodeBuild steps below to put both images in ECR. If the commit is already there we can reuse its tag.
3. Set `run_services = true` in `infra/terraform.tfvars`. Set `image_tag` to the worker tag and `dashboard = { image_tag = "your-commit-tag" }` for the dashboard. Leaving out `dashboard` runs the workers alone. Review the plan before applying.
4. Wait for ECS to stabilise before sending rows. The main dashboard endpoint requires AWS-signed requests. For browser access, follow the sign-in steps below before applying the plan.
5. When the test finishes, stop sending records and check that both waiting and in-flight messages reach zero. Check the dead-letter queue too. Set `run_services = false`, review and apply the plan. Check that ECS tasks and the load balancer are gone. Storage, logs and images remain and can still use credits.

## Opening the dashboard in a browser

For a demo, set both image tags and enable the services as above. Run these in the same PowerShell window from the root. The first command builds the Java sign-in function.

```powershell
mvn -f results-api/pom.xml verify
$code = ./infra/New-DashboardSession.ps1 -Minutes 30
terraform -chdir=infra plan
terraform -chdir=infra apply
terraform -chdir=infra output -raw browser_login
```

Open the login address and paste the value of `$code`. Keep the code out of screenshots and recordings. The session is read-only by default. The timer starts when we generate the code. If the browser shows Forbidden, go back to `/login`.

### Starting replays from the dashboard

For a replay session, use the commands below in place of the code command above. We need all four Git LFS files, both saved models and the same updated commit tag for both images.

```powershell
mvn -f ug31-cloud-ids/pom.xml package
$code = ./infra/New-DashboardSession.ps1 -Minutes 30 -EnableReplay
```

The exporter repeats the sampling and 75/25 split from `results/seed42.json`. It checks both saved models against all 128,089 test records. The split groups rows by class, so we shuffle just the test indices with seed 42 before taking 10,000 rows. The first 1,000 still match our earlier tests. Terraform uploads the sample to the private bucket for the session. The local `infra/.terraform/heldout-reference.csv` maps each record ID to the original file and line, label and local predictions. Keep it out of Git.

Open **Replay controls**, choose a model, the number of rows and the target rate, then click **Start replay**. **Both models** sends the same rows twice with separate run IDs. The Java sender runs alongside the dashboard in Fargate and signs each request to the ingestion API. The worker loads both models from S3 and uses the version on each message. Older senders still use the worker's default model.

We can send up to 10,000 records per model at a target of 1–100 records/s. The dashboard sender allows up to six requests in flight. It retries temporary failures twice with the same IDs. Responses can arrive out of order, so we match predictions by record ID. The sender waits for the first run's predictions in DynamoDB before starting the next model. Allow extra session time for the queue to drain. The page shows how many records the API accepted and how many predictions were stored. Only the current session tracks sender progress. Stored predictions stay in DynamoDB.

After choosing **Both models**, click **Compare models** on the replay page or open either saved run. The table checks both sets of row IDs and model versions before showing timings. Click a class under **Prediction differences** to open that record. Latency includes time in SQS and stops just before the database write.

Runs marked `h42` use the verified test sample. Labels stay out of the API requests and queue. During replay sessions the dashboard sends stored predictions to the local scorer in the same Fargate task. It uses the experiment's weighted precision, recall and F1, and averages one-vs-rest false alarm rates across classes present. The page reports scores only for the rows replayed. Shorter runs use the same prefix each time. Older file 4 demos are for timing checks only and may need the original record count.

Expiry locks the page. The AWS services keep running until we shut them down. Clear the session settings below, set `run_services = false` and follow step 5 above.

```powershell
Remove-Variable code
Remove-Item Env:TF_VAR_browser_access
Remove-Item Env:TF_VAR_enable_replay
```

### Comparing performance

For the team demo, open **Saved comparisons** and pick **Compare models**. Use **Differences** to open a prediction, then switch models on the same record. The saved list checks up to 32 DynamoDB scan pages at a time, looking for the first row of each paired replay. Load more to search the next batch. Live progress is under **Replay controls**.

For a fresh comparison set `min_workers = 1` and `max_workers = 1` before starting the session. Use **Both models**, 10,000 records each and a target of 50 records/s. Allow about eight minutes plus a few minutes for CloudWatch. Leave other replays off during the test. Open **CPU & cost** and click **Refresh metrics** once the readings arrive. Restore the usual worker limits at shutdown.

We use complete UTC minutes within each replay so the first model's CPU samples don't spill into the next one. The table shows mean ECS worker CPU utilisation and the number of minutes used. Short runs, missing readings and expired one-minute data show as unavailable.

For each minute we multiply the average CPU and memory reservation per worker by the running task count. We average the resulting hourly prices, multiply by the measured replay duration in hours and scale by 10,000 divided by the record count. The [London price list](https://pricing.us-east-1.amazonaws.com/offers/v1.0/aws/AmazonECS/current/eu-west-2/index.json) gives $0.04656 per vCPU-hour and $0.00511 per GB-hour for on-demand Linux x86 Fargate. This estimates active worker compute only. The [AWS bill](https://aws.amazon.com/fargate/pricing/) also depends on time outside the replay and other services. A paced replay can limit throughput, so repeat the test before claiming a speed-up.

### Checking worker autoscaling

For a short scaling test we used these extra settings in the local `infra/terraform.tfvars` before starting the replay session. The usual settings are 512 CPU units and a target of 100. Keep the scaling test separate from the model speed comparison because the number of workers can change halfway through.

```hcl
worker_cpu     = 256
backlog_target = 5
min_workers    = 1
max_workers    = 2
```

Start with an empty queue and one running worker. Allow 45 minutes for the session. Choose **Both models**, 10,000 rows each, at a target of 100 records/s. Leave the worker count alone. In CloudWatch we divide the visible records in `ug31-records` by the running tasks in `ug31-worker`. A short spike can clear before AWS adds a worker.

Run this from the root while the service is up. Repeat after the queue drains and AWS scales back to one. Allow time for CloudWatch to publish the last few minutes.

```powershell
$report = ./infra/Get-ScalingReport.ps1
$report | Format-Table -AutoSize
$report | Export-Csv infra/.terraform/scaling.csv -NoTypeInformation
```

The second worker can start after the first replay finishes. Once two workers are running, try 600 rows per model at 20 records/s. Copy each run ID from the dashboard into the Java report and check **Workers used** and **Records stored**.

```powershell
$cp = "ug31-cloud-ids/target/cloud-ids.jar;ug31-cloud-ids/target/lib/*"
java -cp $cp ids.cloud.Report "run=REPLACE_WITH_RUN_ID"
```

Look for both successful policy actions and a change from one running worker to two and back to one. Blank readings mean CloudWatch had no sample. Our London alarms required three high readings to add a worker and 15 low readings to remove one. Check the stored totals and make sure the main and dead-letter queues are empty. Save the report before shutdown. Remove the four test settings and follow the shutdown steps above. Stopping the service ourselves doesn't count as automatic scale-in.

## Building the images in AWS

From the repo root, use the commit that passed CI. This only packages the two Docker build folders and the worker's bundled model. The CSVs stay out of the build. Start with services off and check the plan only adds five build resources.

```powershell
$commit = git rev-parse HEAD
New-Item -ItemType Directory -Force -Path infra/.terraform | Out-Null
git archive --format=zip --output="infra/.terraform/$commit.zip" $commit ug31-cloud-ids/Dockerfile ug31-cloud-ids/.dockerignore ug31-cloud-ids/pom.xml ug31-cloud-ids/src ug31-cloud-ids/models/ids-model.bin results-api/Dockerfile results-api/.dockerignore results-api/pom.xml results-api/src
if ($LASTEXITCODE) { throw 'Archive failed' }
terraform -chdir=infra apply "-var=build_tag=$commit" -var=run_services=false
if ($LASTEXITCODE) { throw 'CodeBuild setup failed' }
$id = aws codebuild start-build --project-name ug31-images --query build.id --output text
if ($LASTEXITCODE) { throw 'Build did not start' }
aws codebuild batch-get-builds --ids $id --query 'builds[0].buildStatus' --output text
```

Repeat the last command until the build finishes. CodeBuild tries a synthetic row, runs the dashboard tests with DynamoDB Local and checks that a saved record appears on the page. It only pushes the images once these checks pass. Check the commit tag and scan results in both ECR repositories. If the build fails, check the logs before cleaning up.

Run `terraform -chdir=infra apply -var=run_services=false` without `build_tag` afterwards. Check that it only removes the temporary project, log group, role, policy and ZIP. Both images stay in ECR. Tags starting with `candidate-` are tests of uncommitted changes. Use a commit tag for the demo.

## Checking both models

For a small connection check we can use the first few CSV rows. Use a fresh run ID each time.

```powershell
mvn -f ug31-cloud-ids/pom.xml package
$endpoint = terraform -chdir=infra output -raw records_endpoint
$cp = "ug31-cloud-ids/target/cloud-ids.jar;ug31-cloud-ids/target/lib/*"
java -cp $cp ids.replay.AwsTrafficReplay data/UNSW-NB15_4.csv check-1 10 2 $endpoint
java -cp $cp ids.cloud.Report run=check-1
```

For the comparison, use the same held-out rows in the same order and at the same rate. Start with `model_version = "selected-features"`. Let the queue drain, switch to `"all-features"` and wait for the previous workers to stop before starting the second run. The setting changes both the S3 file and the label stored with each result.

Compare accepted and stored IDs, detection quality, throughput, CPU use and estimated cost per 10,000 records. Worker latency includes time waiting in SQS and ends just before the database write. Time the dashboard requests separately.

## GitHub Actions

CI tests the Java code, worker image and Terraform. The dashboard container has its own checks. The manual Deploy workflow updates an active worker service using the `latest` tag. It stays disabled until a restricted GitHub OIDC role is configured in AWS and its ARN is set in `AWS_DEPLOY_ROLE_ARN`. We don't put personal AWS credentials in GitHub.
