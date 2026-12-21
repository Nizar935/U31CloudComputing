# Results: UNSW-NB15, leakage-free pipeline (Member 1)

Settings for every run: raw UNSW-NB15 files, `sample=0.05 minclass=2000` (135,623 records), 10 classes, 41 features after dropping `srcip,dstip,sport,dsport,Stime,Ltime`, random forest with 35 trees (10 inside GOA-GA), GOA-GA with 15 agents and 30 iterations. Test set: 33,908 records never used in training, balancing or feature selection. Mean ± standard deviation over seeds 42, 7 and 2027. Produced by `ids.Main ... results=results/<run>.json`.

| Setting | Features | Accuracy | Weighted F1 | Weighted precision | Weighted recall | Macro false alarm rate | Train time (s) |
|---|---|---|---|---|---|---|---|
| All features | 41 | 94.44% ± 0.05 | 94.51% ± 0.03 | 94.75% ± 0.01 | 94.44% ± 0.05 | 0.83% ± 0.01 | 2.45 |
| GOA-GA selected, w = 0.1 (default) | 9.3 (7–12) | 94.23% ± 0.33 | 94.27% ± 0.33 | 94.56% ± 0.25 | 94.23% ± 0.33 | 0.90% ± 0.09 | 1.05 |
| GOA-GA selected, w = 0.01 | 15.7 (15–16) | 94.25% ± 0.15 | 94.30% ± 0.14 | 94.66% ± 0.13 | 94.25% ± 0.15 | 0.86% ± 0.05 | 1.38 |

Train and predict times are from a 2-core cloud machine; laptop times will differ. Compare relative, not absolute, times.

## Selected features per run

* w = 0.1 (default), seed 42: 7 features, GOA-GA 39s (90 forests trained, 826 repeats served from cache): `proto dbytes Dload smeansz synack is_ftp_login ct_dst_sport_ltm`
* w = 0.1 (default), seed 7: 12 features, GOA-GA 32s (65 forests trained, 851 repeats served from cache): `state dur dbytes sloss dloss Dload smeansz trans_depth Sintpkt is_sm_ips_ports ct_dst_sport_ltm ct_dst_src_ltm`
* w = 0.1 (default), seed 2027: 9 features, GOA-GA 45s (124 forests trained, 792 repeats served from cache): `sbytes dttl dmeansz Djit ct_state_ttl ct_flw_http_mthd ct_srv_dst ct_src_dport_ltm ct_dst_sport_ltm`
* w = 0.01, seed 42: 16 features, GOA-GA 39s (84 forests trained, 832 repeats served from cache): `proto state sbytes dbytes service Dload dwin smeansz dmeansz Dintpkt synack ackdat ct_state_ttl is_ftp_login ct_src_dport_ltm ct_dst_sport_ltm`
* w = 0.01, seed 7: 16 features, GOA-GA 20s (36 forests trained, 880 repeats served from cache): `state dur dbytes sloss dloss Dload dwin smeansz trans_depth Djit Sintpkt ackdat is_sm_ips_ports ct_srv_src ct_dst_sport_ltm ct_dst_src_ltm`
* w = 0.01, seed 2027: 15 features, GOA-GA 23s (52 forests trained, 864 repeats served from cache): `proto state sbytes sttl service Spkts Dpkts swin dmeansz trans_depth Dintpkt ct_flw_http_mthd ct_ftp_cmd ct_src_dport_ltm ct_dst_src_ltm`

## Per-class results (all features, seed 42)

| Class | Test records | Precision | Recall | F1 | False alarm rate |
|---|---|---|---|---|---|
| Normal | 27735 | 99.3% | 99.3% | 99.3% | 3.26% |
| Generic | 2694 | 99.9% | 98.1% | 99.0% | 0.01% |
| Exploits | 557 | 61.8% | 45.1% | 52.1% | 0.46% |
| Fuzzers | 500 | 65.4% | 54.4% | 59.4% | 0.43% |
| DoS | 500 | 27.9% | 44.6% | 34.3% | 1.73% |
| Reconnaissance | 500 | 89.1% | 77.0% | 82.6% | 0.14% |
| Analysis | 500 | 37.6% | 30.0% | 33.4% | 0.75% |
| Backdoor | 500 | 29.8% | 30.2% | 30.0% | 1.06% |
| Shellcode | 378 | 77.5% | 95.5% | 85.5% | 0.31% |
| Worms | 44 | 39.3% | 79.5% | 52.6% | 0.16% |

## What the numbers say
* Normal and Generic traffic are detected almost perfectly; Reconnaissance and Shellcode well.
* DoS, Analysis, Backdoor and Exploits are often confused with each other. Their traffic features overlap heavily in UNSW-NB15, a known property of the dataset, so weighted accuracy (dominated by Normal) hides weak per-class results. Report the per-class table, not only accuracy.
* Feature selection costs about 0.2 percentage points of accuracy either way. With `w = 0.1` GOA-GA keeps 7–12 of 41 features (about a 77% cut) but the result varies more between seeds; with `w = 0.01` it keeps 15–16 (about a 62% cut) and is more stable. The selected-feature forests train in roughly half the time. The weight `w` decides this size/accuracy trade-off.
* GOA-GA converges quickly: most of its fitness evaluations are repeats of feature sets already tried (the cache count). A more diverse search (higher mutation, more agents) could be explored.
* These are not directly comparable with the paper's Table 7: we use a sample, split before feature selection (no leakage), and drop IP/port/time columns.
