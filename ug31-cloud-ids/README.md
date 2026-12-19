# UG-31 Cloud-IDS: Java detection pipeline (Member 1)

Leakage-free version of the Bakro et al. pipeline. Random forest from Smile; everything else is plain Java.

## Pipeline order (Main.java)
1. Stratified 75/25 split. The test set keeps the real class proportions and is not touched until step 7.
2. Carve a validation set (20%) out of the training part.
3. Fit the min-max scaler on the training part only.
4. Balance the training part only (paper's Algorithm 3: classes < 1,000 grown to ~3,000 with ADASYN; classes > 100,000 cut to 80%).
5. GOA-GA feature selection: fitness = validation accuracy + w * (1 - selected/total).
6. Train the final random forest twice on the same data: all features, then selected features.
7. Evaluate both once on the untouched test set (accuracy, weighted precision/recall/F1, FAR, train/predict time).

## Files
| File | Job |
|---|---|
| `data/CsvLoader` | read CSV, label-encode text columns |
| `data/Splitter`, `data/MinMaxScaler` | stratified split, scaling |
| `balance/Adasyn`, `balance/Balancer` | ADASYN and the paper's balancing rule |
| `fs/GoaGa` | the hybrid search; fitness evaluations are independent (parallel hook) |
| `model/SmileForest` | **the only file that uses Smile** |
| `model/CentroidClassifier` | stand-in used for smoke tests, not the project's model |
| `eval/Metrics` | confusion-matrix metrics |

## Run
```
mvn compile exec:java -Dexec.args="csv=UNSW-NB15_training-set.csv label=attack_cat drop=id,label model=smile trees=35"
```
No `csv=` runs built-in synthetic data. Check your CSV header: `label` (the binary column) and `id` must be dropped for multi-class, otherwise the model sees the answer.

## What was and wasn't checked
- Everything except `SmileForest` compiled and ran end-to-end on synthetic data with the stand-in classifier.
- `SmileForest` was written from the smile-core 3.0.0 javadoc and was NOT compiled (no Maven access where it was written). Fix compile errors in that one file only. Newer Smile uses `RandomForest.fit(Formula, DataFrame, RandomForest.Options)`.
- GOA constants (f=0.5, l=1.5, cMax=1, cMin=0.00004) are from the original GOA reference code, not the Bakro paper. The paper does not say how positions become feature subsets; a 0.5 threshold is used. `w=0.1`, mutation settings are our choices.
- Smile's forest is itself multi-threaded and GoaGa evaluates agents in parallel, so expect oversubscription on small machines; set `parallel=false` in the Config if timings look odd.

## Next steps
- Compare results with the paper honestly (differences are expected after fixing the leakage).
- Cloud hooks: run `GoaGa.evaluate` as separate container tasks; load the saved model from S3 in the worker.
- Save the selected mask and trained model (Smile models are Serializable).
