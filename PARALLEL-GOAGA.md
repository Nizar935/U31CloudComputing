# Parallel GOA-GA on ECS Fargate (Member 2)

GOA-GA picks the feature subset. Scoring one subset means training a random forest on those columns and checking it
on the validation rows, which is the slow part. Parallel GOA-GA sends those scoring jobs to several Fargate
containers at once, and we measure how much faster the search finishes with 1, 2, 4 and 8 workers.

```
laptop: ids.Main fitness=cloud                     ECS Fargate: ug31-fitness service (N workers)
  GOA-GA search (unchanged)
  new subsets ──> SQS ug31-fitness-jobs ──────────> worker takes 1 job, trains the forest, scores it
  waits      <── SQS ug31-fitness-results <─────── puts the score back
  data once ──> S3 goaga/<run>/data.bin.gz ───────> each worker downloads it once per run
```

**Same answer, less time.** The workers run the same scoring code as the laptop (`GoaGa.fitness`), on the same
data, with the same seed, so every run must select exactly the same features. Only the time changes.
`GoaGaEvaluatorTest` checks this in the unit tests.

## What each file does

| File | Plain words |
|---|---|
| `ids/fs/GoaGa.java` | The scoring step is now swappable (an `Evaluator`). The default still trains on the laptop, and the results are identical to before. Each phase sends only the subsets that are not cached yet, in one batch |
| `ids/cloud/CloudFitness.java` | The coordinator: uploads the data to S3 once, sends one job per subset, waits for all the scores, and logs each batch |
| `ids/cloud/FitnessWorker.java` | Runs in each Fargate container: takes one job, trains and scores, sends the score back |
| `ids/cloud/FitnessData.java`, `FitnessJob.java` | The data file and the job/result messages |
| `ids/Main.java` | New option `fitness=cloud`; the data upload happens before the GOA-GA timer starts |
| `infra/goaga.tf` | The queues and the `ug31-fitness` service. **Off unless `goaga_enabled=true`** |
| `.run/GoaGa_cloud.run.xml`, `GoaGa_local.run.xml` | IntelliJ run configs for the experiment |

## The experiment (one Learner Lab session, about 1–1.5 hours)

Settings: `sample=0.05 w=0.1 seed=42 fstrees=10`, the same as Nizar's published `results/sample0.05-seed42.json`.
That run selected **7 features: `proto dbytes Dload smeansz dmeansz synack is_ftp_login`**, and every run below
should select the same 7.

Use your own **Learner Lab**, not the shared team account (its roles don't include the fitness queues).

### 1. Start and log in
1. Start the lab, wait for green, then paste the new keys: **AWS Details → Show**, then
   `notepad $HOME\.aws\credentials`, select all, paste and save.
2. Start **Docker Desktop** and wait for *Engine running*.
3. In PowerShell:
   ```powershell
   cd $HOME\Documents\GitHub\IN2009_projects\U31CloudComputing\infra
   aws sts get-caller-identity
   ```

### 2. Build and push the image (it now includes the fitness worker)
```powershell
terraform apply '-target=aws_ecr_repository.worker'
$ECR = terraform output -raw ecr_url
$pw = aws ecr get-login-password --region us-east-1
docker login --username AWS --password $pw $ECR.Split("/")[0]
docker build -t "${ECR}:latest" ..\ug31-cloud-ids
docker push "${ECR}:latest"
```

### 3. Start 1 fitness worker
The model bucket from before still exists. If `terraform apply` says it's missing, run
`aws s3 mb "s3://ug31-models-$(aws sts get-caller-identity --query Account --output text)"`.
```powershell
terraform apply -var goaga_enabled=true -var goaga_workers=1
```
Type `yes`. Check it's running (wait until it says `1`):
```powershell
aws ecs describe-services --cluster ug31-cluster --services ug31-fitness --query "services[0].runningCount"
```

### 4. Run GOA-GA in the cloud
In IntelliJ, run **GOA-GA cloud (parallel)**. It already writes `results=results/goaga-cloud-1w.json`. You'll see:
* `uploaded ... rows (.. MB) to s3://...`
* one `Batch N: X subsets scored in Y s by 1 worker` line per batch
* at the end: `GOA-GA: 7 of 41 features selected in ...s` and `Selected: proto dbytes Dload smeansz dmeansz synack is_ftp_login`
* `Best possible speed-up with 2/4/8 workers for these batches: ...x`

Screenshot the end of the output.

### 5. Repeat with 2, 4 and 8 workers
For each N in 2, 4, 8:
1. ```powershell
   terraform apply -var goaga_enabled=true -var goaga_workers=N
   ```
   then wait until `runningCount` shows N (use the describe-services command above).
2. In IntelliJ: **Run → Edit Configurations → GOA-GA cloud (parallel)**, change `goaga-cloud-1w.json` to
   `goaga-cloud-Nw.json`, then run it.
3. Screenshot the output and the ECS page showing N running tasks (`ECS → ug31-cluster → ug31-fitness → Tasks`).

If 8 tasks won't start (Learner Lab limits), use 6, and say so in the report.

### 6. Laptop baseline (optional, no AWS needed)
Run **GOA-GA local (laptop baseline)**. It writes `results/goaga-local.json`, and should select the same 7 features.

### 7. Shut down
```powershell
terraform destroy
```
Type `yes`. This is Learner Lab only. **Never** run `terraform destroy` on the shared team account.

## Results table for the report

Fill in from the `goaga-cloud-Nw.json` files: `goaGaSeconds`, `goaGaTrainings`, `fitnessBatches`,
`fitnessWorkersSeen`, `fitnessIdealSpeedup`, `selectedFeatures`.

| Workers | GOA-GA time (s) | Speed-up vs 1 worker | Best possible speed-up | Subsets scored / batches | Same 7 features? |
|---|---|---|---|---|---|
| 1 | | 1.00× | 1.00× | | |
| 2 | | | | | |
| 4 | | | | | |
| 8 | | | | | |
| laptop | | — | — | | |

Speed-up = time with 1 worker ÷ time with N workers.

**Why it won't reach 8× (Amdahl's law), with our own numbers:**
* GOA-GA must finish one batch before it can make the next, so the batches always run one after another.
* Only the first batch is large (all 15 starting subsets). After that the search settles and most subsets come from
  the cache, so later batches often have just 1–5 new subsets, and extra workers have nothing to do in them.
  `fitnessIdealSpeedup` is the best any number of workers could achieve with those batch sizes.
* Overheads: each worker downloads the data on its first job, and every batch has a short SQS round trip.
* So the measured speed-up sits below the best-possible line, and the gap shows the overhead.

That's still a real finding: cloud parallelism pays off most early in the search, when there are many new subsets to
score, and for bigger searches (more agents, larger samples). A bigger population (e.g. `agents=40`) gives larger
batches and more speed-up. You can mention that as an option to scale it.
