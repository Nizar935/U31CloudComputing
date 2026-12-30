# Parallel GOA-GA on ECS Fargate (Member 2)

GOA-GA picks the feature subset. Scoring one subset means training a random forest on those columns and checking it
on the validation rows, which is the slow part. Parallel GOA-GA sends those scoring jobs to several Fargate
containers at once, and we measure how much faster the search finishes with 1, 2, 4 and 7 workers.

```
laptop: ids.Main fitness=cloud                     ECS Fargate: ug31-fitness service (N workers)
  GOA-GA search (unchanged)
  new subsets ──> SQS ug31-fitness-jobs ──────────> worker takes 1 job, trains the forest, scores it
  waits      <── SQS ug31-fitness-results <─────── puts the score back
  data once ──> S3 goaga/<run>/data.bin.gz ───────> each worker downloads it once per run
```

**Checking the selection.** The workers run the same scoring code as the laptop (`GoaGa.fitness`), on the same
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

## Recorded experiment

We used `sample=0.05 w=0.1 seed=42 fstrees=10` for the feature search. Each cloud run scored 82 subsets in 29 batches. The same seven features came back each time, including when the search took longer. The dashboard uses a separate pair of trained models from the larger sample.

| Workers seen | Search time (s) | Speed-up over one cloud worker |
|---|---|---|
| 1 | 152.84 | 1.00× |
| 2 | 93.15 | 1.64× |
| 4 | 63.37 | 2.41× |
| 7 | 71.42 | 2.14× |

The measurements are in `ug31-cloud-ids/results/goaga-cloud-*w.json`. Seven workers took longer than four in this trial. Many batches have just one or two subsets to score. Eight workers appear in the theoretical estimates only.

For the laptop comparison use **GOA-GA local (laptop baseline)** in IntelliJ with the same code and settings. Save `results/goaga-local.json` and record the machine specs. The older `sample0.05-seed42.json` logged 88 trainings, so keep that timing separate from these 82-job runs.

## Running a new experiment in London

Agree a time with the team first. Finish any dashboard session and check the shared state with `./Team.ps1 Check`. Set the same AWS profile in the terminal and IntelliJ. Run one coordinator at a time because it clears both fitness queues on startup. The coordinator stays on the laptop and Fargate runs the scoring jobs.

From the repo root, after signing in with the team profile and checking the credit balance, start with one worker.

```powershell
$env:AWS_PROFILE = 'ug31-team'
$env:AWS_REGION = 'eu-west-2'
$tag = (Get-Content infra/replay-image.txt -Raw).Trim()
terraform -chdir=infra init -lockfile=readonly
terraform -chdir=infra apply -var=goaga_enabled=true -var=goaga_workers=1 "-var=image_tag=$tag"
aws ecs wait services-stable --cluster ug31-cluster --services ug31-fitness
```

Review the plan before confirming. The fitness service uses its own task role, data prefix and queues. The supervisor needs permission to manage the fitness queues and upload and remove the temporary training data. Run **GOA-GA cloud (parallel)** in IntelliJ. Rename `results/goaga-cloud-new.json` after each run. Check the worker count in the result before using its time. Repeat with the other agreed counts if needed.

After the coordinator finishes, remove only the experiment resources and restore the idle configuration. Check that the models, results table, deployment bucket and replay queues stay in place.

```powershell
terraform -chdir=infra apply -var=goaga_enabled=false -var=run_services=false
./Team.ps1 Check
```
