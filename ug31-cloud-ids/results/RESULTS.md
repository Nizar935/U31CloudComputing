# Results: UNSW-NB15, leakage-free pipeline (Member 1)

## Main result

Raw UNSW-NB15 files, `sample=0.2 minclass=2000` (512,356 of 2,540,047 records), 10 classes, 41 features after dropping `srcip,dstip,sport,dsport,Stime,Ltime`, random forest with 35 trees (10 inside GOA-GA), GOA-GA with 15 agents, 30 iterations and `w=0.01`. Test set: 128,089 records never used for training, balancing or feature selection. Mean ± standard deviation over seeds 42, 7 and 2027 (`results/seed<N>.json`).

| Setting | Features | Accuracy | Weighted F1 | Weighted precision | Weighted recall | Macro false alarm rate | Train time (s) |
|---|---|---|---|---|---|---|---|
| All features | 41 | 97.34% ± 0.02 | 97.14% ± 0.03 | 97.20% ± 0.03 | 97.34% ± 0.02 | 0.57% ± 0.01 | 7.9 |
| GOA-GA selected features | 14–20 | 97.27% ± 0.07 | 97.08% ± 0.07 | 97.15% ± 0.08 | 97.27% ± 0.07 | 0.59% ± 0.03 | 4.6 |

Times are from a 2-core cloud machine; compare them with each other rather than as absolute values.

## Selected features

* seed 42: 20 features, GOA-GA 101s (57 forests trained, 859 repeats from cache): `sbytes sttl dloss service Dload Spkts dwin stcpb dtcpb smeansz dmeansz res_bdy_len Sjit is_sm_ips_ports ct_state_ttl ct_flw_http_mthd ct_srv_src ct_dst_ltm ct_src_ltm ct_src_dport_ltm`
* seed 7: 17 features, GOA-GA 81s (43 forests trained, 873 repeats from cache): `state dur dbytes sloss dloss Dload dwin smeansz trans_depth Djit Sintpkt synack ackdat is_sm_ips_ports ct_srv_src ct_dst_sport_ltm ct_dst_src_ltm`
* seed 2027: 14 features, GOA-GA 99s (67 forests trained, 849 repeats from cache): `state sbytes dbytes dttl service trans_depth res_bdy_len Djit ct_state_ttl ct_flw_http_mthd ct_ftp_cmd ct_srv_dst ct_src_dport_ltm ct_dst_sport_ltm`

## Per-class results (selected features, seed 42)

| Class | Test records | Precision | Recall | F1 | False alarm rate |
|---|---|---|---|---|---|
| Normal | 110938 | 99.5% | 99.6% | 99.5% | 3.50% |
| Generic | 10774 | 99.7% | 98.2% | 98.9% | 0.03% |
| Exploits | 2226 | 53.4% | 82.7% | 64.9% | 1.28% |
| Fuzzers | 1212 | 61.3% | 50.1% | 55.1% | 0.30% |
| DoS | 818 | 29.5% | 14.5% | 19.5% | 0.22% |
| Reconnaissance | 699 | 91.5% | 75.7% | 82.9% | 0.04% |
| Analysis | 500 | 39.7% | 11.6% | 18.0% | 0.07% |
| Backdoor | 500 | 40.1% | 16.6% | 23.5% | 0.10% |
| Shellcode | 378 | 64.3% | 89.7% | 74.9% | 0.15% |
| Worms | 44 | 53.0% | 79.5% | 63.6% | 0.02% |

## Experiments: what changes the accuracy (seed 42, one run each)

| Setting | Accuracy, all features | Accuracy, selected features (count) |
|---|---|---|
| Main setting (sample 0.2, w 0.01, 35 trees) | 97.35% | 97.35% (20) |
| Smaller sample (0.05), w 0.1 | 94.43% | 93.91% (7) |
| Smaller sample (0.05), w 0.01 | 94.43% | 94.37% (16) |
| Sample 0.2, w 0.1 | 97.35% | 96.97% (7) |
| Sample 0.2, w 0.01, 100 trees | 97.38% | 97.38% (20) |
| Sample 0.05, keep IP/port/time columns, w 0.1 | 94.75% | 94.49% (14) |
| Sample 0.05, Normal vs Attack (2 classes), w 0.1 | 99.23% | 98.95% (7) |
| Sample 0.05, Normal vs Attack, keep IP/port/time, w 0.1 | 99.29% | 99.09% (15) |

Earlier three-seed runs with the smaller sample are kept as `results/sample0.05-seed<N>.json` (w 0.1) and `results/seed<N>-w0.01.json` (w 0.01).

## What the numbers say
* **More data is the biggest gain:** going from a 5% to a 20% sample raises accuracy from about 94.4% to 97.3%. Part of this is more attack examples to learn from, and part is that the larger sample has the dataset's real share of Normal traffic (87%), which is easy to classify.
* **`w` controls the size of the selection.** The fitness is validation accuracy + w × (1 − selected/total). With w = 0.1 the reward for dropping features (up to 0.1) outweighs the small accuracy differences, so GOA-GA keeps only about 7 features and loses some accuracy. With w = 0.01 it keeps 14–20 of 41 features (about half) with almost no loss, and the smaller forests train faster.
* **More trees do not help:** 100 trees gave the same accuracy as 35 at about three times the training time.
* **IP, port and time columns add only about 0.3 points**, so dropping them costs little and the model does not depend on these shortcuts.
* **Normal vs Attack is much easier (about 99%) than naming the attack type.** Check which task a paper reports before comparing.
* **The remaining errors are mostly DoS, Analysis, Backdoor and Exploits confused with each other.** Their traffic features overlap heavily in UNSW-NB15. The weighted accuracy, dominated by Normal, hides this, so report the per-class table.
* **GOA-GA converges quickly:** most fitness evaluations repeat feature sets already tried (the cache count).
* **Comparison with the paper:** its 97.05% (48 features) and 98.54% (25 features) are validation accuracies read from Figures 2 and 3. Ours are on an untouched test set, after splitting before feature selection, on a sample, without IP/port/time columns, so they are not directly comparable, but they are at a similar level.
