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
2. Build the worker image from `ug31-cloud-ids` and the dashboard image from `results-api`. Push them to the repositories from `terraform output` in `infra`. Use a new commit tag for each dashboard image.
3. Set `run_services = true` in `infra/terraform.tfvars`. Set `image_tag` to the worker tag and `dashboard = { image_tag = "your-commit-tag" }` for the dashboard. Leaving out `dashboard` runs the workers alone. Review the plan before applying.
4. Wait for ECS to stabilise before sending rows. The dashboard endpoint requires AWS-signed requests. Opening it in a normal browser tab without signing in through an application won't work yet.
5. When the test finishes, stop sending records and check that both waiting and in-flight messages reach zero. Check the dead-letter queue too. Set `run_services = false`, review and apply the plan. Check that ECS tasks and the load balancer are gone. Storage, logs and images remain and can still use credits.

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
