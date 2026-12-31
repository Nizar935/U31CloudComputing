# UG-31 Cloud IDS on AWS

We're using one project in London (`eu-west-2`). The replay sends records to API Gateway, Lambda puts them on SQS and the Fargate workers save their predictions in DynamoDB. The dashboard reads that same table.

## Running a replay from PowerShell

One of us starts the London session and stops it when everyone has finished. We share the Terraform state in S3. Use a fresh PowerShell window in the folder with `Team.ps1`. We need Terraform 1.13.5, AWS CLI v2 and access to UG31CloudIDS. Use your own login. If the team profile is already set up, skip these commands until the login expires.

```powershell
aws login --profile ug31-login --region eu-west-2
aws configure set credential_process "aws configure export-credentials --profile ug31-login --format process" --profile ug31-team
aws configure set region eu-west-2 --profile ug31-team
```

1. Run `.\Team.ps1 Check`. For an idle session look for three zeros, zero load balancers and no changes in Terraform.
2. Run `.\Team.ps1 Start`. Read the plan before typing `yes`. Wait for the dashboard, then paste the private session code. Keep it out of screenshots and recordings. If we need to check progress in another window we can use `.\Team.ps1 Status`.
3. Open **Start / view replay**. Choose a preset, adjust the model, count or rate, then press **Start replay**. For a quick demo try both models with 200 records each at 20/s. Rows 101 and 187 give different predictions.
4. Wait for the predictions to finish. Run `.\Team.ps1 Stop`, check the queues and the plan, then type `yes`. Check for zeros and an unchanged idle plan again. The login expires after 30 minutes by default. Expiry and closing a browser both leave AWS running.

For the owner's existing CLI profile add `-ProjectProfile ug31-tools` to each command. The package and repo both use the versions in `infra/replay-image.txt` and `Team.ps1`. The script can fetch missing Lambda jars from private S3. If a local development build differs, run the commands in the separate team folder.

## Held-out records

We recreated the split recorded in `results/seed42.json` and verified both saved models once using `ids.data.HeldOutReplay`. The 128,089 test rows come from the 512,356-row sample. A fixed shuffle keeps the first 10,000 records in the same order as earlier runs. In the private models bucket, `datasets/seed42-v1/inputs/heldout-42.csv` holds 47 inputs per row and `datasets/seed42-v1/scoring/labels.csv` holds the matching record IDs and classes. The sender checks both files against their pinned hashes. Detection workers only read the models. We keep the files between sessions.

Allow about 86 minutes for both models at 50/s plus setup, processing and queue drain time. For a planned long test, use `.\Team.ps1 Start -Minutes 180`. Check credits first. We use smaller runs for demos.

Open **Start / view replay**, choose a model, the number of rows and the target rate, then click **Start replay**. **Both models** sends the same rows twice with separate run IDs. The Java sender runs alongside the dashboard in Fargate and signs each request to the ingestion API. The worker loads both models from S3 and uses the version on each message. Older senders still use the worker's default model.

We can send up to 128,089 records per model at a target of 1–400 records/s. Sending both full runs at 400/s takes at least 10 minutes 41 seconds. The actual rate depends on request latency and how quickly workers drain the queue. The dashboard sender allows up to six requests in flight. It retries temporary failures twice with the same IDs. Responses can arrive out of order, so we match predictions by record ID. The sender waits for the first run's predictions in DynamoDB before starting the next model. Allow extra session time for the queue to drain. For runs over 10,000 rows we show accepted counts and verify storage at the end to avoid repeated full reads. Only the current session tracks sender progress. Stored predictions stay in DynamoDB.

After choosing **Both models**, click **Compare models** on the replay page or open either saved run. The table checks both sets of row IDs and model versions before showing timings. Click a class under **Prediction differences** to open that record. Latency includes time in SQS and stops just before the database write.

Runs marked `h42` use the verified test sample. Labels stay out of the API requests and queue. During replay sessions the dashboard sends stored predictions to the local scorer in the same Fargate task. It uses the experiment's weighted precision, recall and F1, and averages one-vs-rest false alarm rates across classes present. The page reports scores only for the rows replayed. Shorter runs use the same prefix each time. Older file 4 demos are for timing checks only and may need the original record count.

## Comparing performance

For the team demo, open **Saved comparisons** and pick **Compare models**. Use **Differences** to open a prediction, then switch models on the same record. The saved list checks up to 32 DynamoDB scan pages at a time, looking for the first row of each paired replay. Load more to search the next batch. Live progress is under **Start / view replay**.

The rate is a target for the sender. For example, in `h42-d2eb9542-41c-n10000-r50` the target was 50 records/s for both models. The all-features run processed 41.60 records/s and the selected-features run processed 43.41 records/s. That measurement includes waiting for requests and predictions. It doesn't isolate the time inside the random forest.

For repeat tests, use the same sample size at 20, 50, 75 and 100 records/s. Look at the rate actually reached, queue depth, 95th percentile latency and CPU together. Repeat the comparison before drawing a conclusion. The load preset alone doesn't guarantee that AWS adds a worker.

For a fair comparison, run `.\Team.ps1 Start -Experiment Comparison` instead of the usual Start command. This keeps one 512-unit worker for both models. Choose **Both models**, 10,000 records each and a target of 50 records/s. Allow about eight minutes plus a few minutes for CloudWatch. Leave other replays off during the test. Open **CPU & cost** and click **Refresh metrics** once the readings arrive. Finish with `.\Team.ps1 Stop`.

The target controls how fast we send records. At low rates both models may keep up. Compare the measured throughput, the time 95% of records took (p95) and any queue build-up. A slow sender can also limit the rate. Repeat at the same settings before attributing a difference to the model.

We use complete UTC minutes within each replay so the first model's CPU samples don't spill into the next one. The table shows mean ECS worker CPU utilisation and the number of minutes used. Short runs, missing readings and expired one-minute data show as unavailable. The CPU and cost panel also skips comparisons spanning more than two hours.

For each minute we multiply the average CPU and memory reservation per worker by the running task count. We average the resulting hourly prices, multiply by the measured replay duration in hours and scale by 10,000 divided by the record count. The [London price list](https://pricing.us-east-1.amazonaws.com/offers/v1.0/aws/AmazonECS/current/eu-west-2/index.json) gives $0.04656 per vCPU-hour and $0.00511 per GB-hour for on-demand Linux x86 Fargate. This estimates active worker compute only. The [AWS bill](https://aws.amazon.com/fargate/pricing/) also depends on time outside the replay and other services. A paced replay can limit throughput, so repeat the test before claiming a speed-up.

## Checking worker autoscaling

For a separate session, run `.\Team.ps1 Start -Experiment Scaling`. This gives us 45 minutes of dashboard access, one or two workers with 256 CPU units each and a target of five waiting records per worker. The usual demo uses 512 CPU units and a target of 100. We can use `Preview` in place of `Start` to check either plan. Both experiments use the usual `.\Team.ps1 Stop` command and leave the defaults in place for the next demo.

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

From the repo root, sign in with the London profile and run `.\Team.ps1 Check` first. Use the commit that passed CI. This only packages the two Docker build folders and the worker's bundled model. The CSVs stay out of the build. Start with services off and check the plan only adds five build resources.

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

Run `terraform -chdir=infra apply -var=run_services=false` without `build_tag` afterwards. Check that it only removes the temporary project, log group, role, policy and ZIP. Both images stay in ECR. Tags starting with `candidate-` are tests of uncommitted changes. To promote a new build, verify both images and update `infra/replay-image.txt` to their common tag. Keep using the tested tag until then.

## GitHub Actions

We can start and stop the same Terraform deployment from **Actions → UG31 session → Run workflow** on `main`. One person runs it for everyone. Wait for each job to finish before choosing another action.

- **Check** verifies access and the idle setup. **Status** shows task, service and load balancer counts in the job log.
- **Preview** shows how many resources Terraform would change. Use **Demo** for a normal run, **Comparison** for one fixed worker or **Scaling** to test autoscaling.
- **Start** uses the selected settings after CI passes on the latest commit. Open **Systems Manager → Parameter Store** in London. Open the URL in `/ug31/dashboard/login` and use **Show** on `/ug31/dashboard/access` for the temporary code. Keep both out of recordings. Choose the model, record count and rate on the dashboard.
- **Stop** after the replay finishes. If a queue still contains records, check both queues before retrying. Verify zero tasks, services and load balancers with **Status**. Expiry only closes access. If a job fails or gets cancelled, check **Status** and use **Stop** or the current PowerShell package.

CI tests the worker, dashboard, ingestion and Terraform. It publishes **UG31-London** under the successful main run's **Artifacts**. Extract the latest package into a fresh folder for PowerShell. Older packages predate the shared IAM policies. A push leaves the running session alone. To release different container images, follow the build and scan steps above and change the pinned tag in the same commit as the code.

### One-time setup

The AWS owner manages the GitHub role separately in `infra/github` using Terraform 1.13.5 and the provider lock file from `infra`. Its state is separate from the session. The three dashboard policies in the application stack must exist before the first session. Only the owner applies those changes during idle setup.

The repo owner creates the `ug31-london` environment, allows only the `main` branch and sets the environment variable `AWS_DEPLOY_ROLE_ARN` to the Terraform output `deploy_role_arn`. GitHub uses temporary AWS credentials. The role checks the repo, branch, environment, reusable workflow and our three GitHub IDs. Each of us needs write access to run the workflow and our own AWS access to read the two dashboard parameters.

See [the parallel experiment](PARALLEL-GOAGA.md) for the separate feature search. Leave it off during a traffic replay.
