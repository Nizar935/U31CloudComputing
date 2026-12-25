# UG-31 Cloud-IDS: detection pipeline (Member 1)

Leakage-free Java version of the Bakro et al. (2024) pipeline: ADASYN + random under-sampling, GOA-GA feature
selection and a random forest (Smile 3.0.0), trained and tested on UNSW-NB15.

## Pipeline order (`ids.Main`)
1. Load the data (raw UNSW-NB15 files, a CSV with a header, or built-in synthetic data).
2. Stratified 75/25 split. The test set is not touched again until step 8.
3. Carve a validation set (20%) out of the training part.
4. Learn the numbering of the text columns (proto, state, service) and fit the min-max scaler, both on the
   training part only. Text values never seen in training (e.g. only in the test set) become -1.
5. Balance the training part only (paper's Algorithm 3: classes under 1,000 grown to about 3,000 with ADASYN;
   classes over 100,000 cut to 80%).
6. GOA-GA feature selection: fitness = validation accuracy + w × (1 − selected/total).
7. Train the final random forest twice on the same data: all features, then the selected features.
8. Evaluate both once on the untouched test set (accuracy, weighted precision/recall/F1, false alarm rate,
   train and predict time), optionally save the selected-features model and a JSON results file.

The difference from the paper: we split **before** feature selection, balancing, text numbering and scaling, so
no test record ever influences training. The paper's method section appears to select features before splitting.

## Running it in IntelliJ
Run configurations are included (top-right dropdown next to the green Run button):

| Configuration | What it does |
|---|---|
| **Pipeline (UNSW-NB15 real data)** | full run on `../data` (`sample=0.2 w=0.01`), saves `models/ids-model.bin` and `results/seed42.json` |
| **Predict (demo with saved model)** | loads the saved model and classifies 5,000 records from `UNSW-NB15_4.csv` |
| **Main (Smile, synthetic data)** | quick check on built-in fake data (seconds) |
| **All tests** | the unit tests |

The real-data run needs the dataset in `U31CloudComputing/data` (Git LFS: run `git lfs install`, or let
GitHub Desktop initialise LFS, before cloning). Expect a few minutes; most of it is GOA-GA. It uses up to 4 GB of memory.

From a terminal: `mvn compile exec:java -Dexec.args="unsw=../data seed=42 ..."` and `mvn test`.

## Options (`key=value`)
| Option | Default | Meaning |
|---|---|---|
| `unsw=DIR` | | folder with `UNSW-NB15_1..4.csv` and `NUSW-NB15_features.csv` (the raw files, no header) |
| `csv=FILE` | | instead: a CSV with a header row (e.g. the official training/testing sets) |
| `label=` | `attack_cat` | `attack_cat` = 10 classes; `Label` = Normal vs Attack. The other label column is always dropped. |
| `drop=a,b` | | columns to leave out (see below) |
| `sample=` | `0.2` | fraction of each class to keep from the raw files |
| `minclass=` | `2000` | but keep at least this many records per class (all of them if a class is smaller) |
| `model=` | `centroid` | `smile` = the random forest. `centroid` is a stand-in for quick tests only. |
| `trees=` | `35` | trees in the final forest (the paper's 35) |
| `fstrees=` | `trees` | trees per forest *inside* GOA-GA (fewer is much faster; we use 10) |
| `agents=` `iters=` | `15` `30` | GOA-GA population and iterations (the paper's M and T) |
| `w=` | `0.01` | weight of the "fewer features" reward in the fitness (0.1 keeps only ~7 features and loses accuracy) |
| `seed=` | `42` | everything random uses this; same seed = same result |
| `save=FILE` | | save the trained selected-features model |
| `results=FILE` | | write settings and all metrics as JSON |

### Why sample, and why drop those columns
* The raw files hold 2,540,047 records (2,218,764 of them Normal). Keeping all of them needs several GB of
  memory and makes GOA-GA, which trains hundreds of forests, impractically slow on a laptop. With `sample=0.2
  minclass=2000` we keep 512,356 records: 20% of every class, but at least 2,000 of Analysis and Backdoor, and all
  1,511 Shellcode and 174 Worms records. Normal is still 87% of the sample, as in the full data. A 5% sample gave
  about 3 points lower accuracy (see `results/RESULTS.md`). **State the sampling in the report.**
* `drop=srcip,dstip,sport,dsport,Stime,Ltime`: IP addresses, ports and timestamps identify *which machine at
  which time* rather than *how the traffic behaves*. In UNSW-NB15 the attacks come from a small set of lab
  machines, so a model can score highly by memorising addresses, which would not carry over to a real
  network. This leaves 41 behavioural features. (Remove the `drop=` to compare.)

## Using the trained model (Member 2 and Member 3)
`ids.model.IdsModel` holds everything needed to classify a new record exactly as in training:
text encoding → min-max scaling → the GOA-GA selected columns → the forest.

```java
IdsModel model = IdsModel.load(Path.of("models/ids-model.bin"));

Map<String, String> record = Map.of("proto", "tcp", "state", "FIN", "service", "http",
                                    "sbytes", "1540", "dbytes", "1300", "sttl", "31" /* ... */);
String verdict = model.predict(record);          // e.g. "Normal", "Exploits", "DoS"
boolean alert = IdsModel.isAttack(verdict);

List<String> many = model.predictAll(listOfRecords);  // faster for batches
model.inputColumns();  // the raw column names it understands
model.usedColumns();   // the columns GOA-GA kept
model.info();          // when/how it was trained, test accuracy
```
* Keys are the raw UNSW-NB15 column names (see `NUSW-NB15_features.csv`, spaces removed: `ct_src_ltm`);
  values are the raw text as it appears in the CSV. Missing keys count as blank; text values not seen in training
  (e.g. a new protocol) are allowed and encoded as -1.
* The backend needs this project (or its jar) and Smile on its classpath. Only load model files we made
  ourselves: Java deserialization of untrusted files is unsafe.
* `ids.Predict` is a small command-line example of the same calls (used in the demo).
* For the cloud side, `results=` gives a JSON file per run (settings, selected features, all metrics, timings)
  and `save=` the model file; both are plain files to upload to S3. GOA-GA's fitness evaluations are
  independent of each other (see `GoaGa.evaluateAll`), which is the natural unit to spread across workers.

## Files
| File | Job |
|---|---|
| `data/UnswLoader` | reads the raw files: names from the features file, label clean-up, exact stratified sampling |
| `data/CsvLoader` | reads a CSV with a header row |
| `data/Schema` | text → number encoding, learned from training rows only and saved with the model (hex ports, blanks, unseen values) |
| `data/Splitter`, `data/MinMaxScaler` | stratified split, scaling |
| `balance/Adasyn`, `balance/Balancer` | ADASYN and the paper's balancing rule |
| `fs/GoaGa` | the hybrid GOA-GA search |
| `model/SmileForest` | **the only file that uses Smile**; seeded so results repeat |
| `model/IdsModel` | the saved, ready-to-use detector |
| `model/CentroidClassifier` | stand-in for quick tests, not the project's model |
| `eval/Metrics`, `eval/Results` | confusion-matrix metrics; JSON results file |
| `Main`, `Predict` | the pipeline; the prediction demo |

## Results
See `results/` (one JSON per seed) and `results/RESULTS.md` for the summary table.

## Notes and limitations
* Data cleaning: blank `attack_cat` = Normal; `Backdoors` merged into `Backdoor`; stray spaces trimmed;
  hex and `-` ports handled (although ports are dropped in our runs).
* GOA constants (f=0.5, l=1.5, cMax=1, cMin=0.00004) come from the original GOA reference code, not the Bakro
  paper. The paper does not say how positions become feature subsets; we use a 0.5 threshold. `w=0.01`, the
  mutation settings, `fstrees=10` and the sampling are our choices, compared in `results/RESULTS.md`.
* Smile only applies a tree's seed if it is greater than 1, so `SmileForest` draws seeds from 2 upwards;
  without that, about half the trees were unseeded and results changed from run to run.
* Comparing with the paper: our numbers are on a sample, after a leakage-free split and without IP/port/time
  columns, so they are not expected to match the paper exactly. Main result: about 97.3% accuracy on all 41
  features and on the 14–20 GOA-GA selected features (mean of 3 seeds).

## AI use
Parts of this code (the loader, GOA-GA, balancing, model saving, tests and this README) were drafted with
Claude (Anthropic) and then reviewed, run and tested by the group. Edit this section to describe what each of
us actually did.
