# Results: UNSW-NB15, leakage-free pipeline (Member 1)

Every step that learns from data uses the training rows only: the text numbering (proto, state, service), the min-max scaler, ADASYN balancing and GOA-GA feature selection all happen after the 75/25 split.

## Main result

Raw UNSW-NB15 files, `sample=0.2 minclass=2000` (512,356 of 2,540,047 records), 10 classes, 41 features after dropping `srcip,dstip,sport,dsport,Stime,Ltime`, random forest with 35 trees (10 inside GOA-GA), GOA-GA with 15 agents, 30 iterations and `w=0.01`. Test set: 128,089 records never used for training, balancing, text numbering, scaling or feature selection. Mean ± standard deviation over seeds 42, 7 and 2027 (`results/seed<N>.json`).

| Setting | Features | Accuracy | Weighted F1 | Weighted precision | Weighted recall | Macro false alarm rate | Train time (s) |
|---|---|---|---|---|---|---|---|
| All features | 41 | 97.35% ± 0.04 | 97.13% ± 0.04 | 97.21% ± 0.04 | 97.35% ± 0.04 | 0.58% ± 0.00 | 10.6 |
| GOA-GA selected features | 10–16 | 97.27% ± 0.09 | 97.08% ± 0.06 | 97.15% ± 0.07 | 97.27% ± 0.09 | 0.58% ± 0.01 | 5.4 |

Times are from a 2-core cloud machine; compare them with each other rather than as absolute values.

## Selected features

* seed 42: 14 features, GOA-GA 156s (77 forests trained, 839 repeats from cache): `proto state sbytes dbytes service Dload smeansz dmeansz synack ct_state_ttl is_ftp_login ct_srv_src ct_srv_dst ct_dst_sport_ltm`
* seed 7: 16 features, GOA-GA 101s (43 forests trained, 873 repeats from cache): `state dur dbytes sttl sloss dloss Dload dwin smeansz trans_depth Sintpkt ackdat is_sm_ips_ports ct_srv_src ct_dst_sport_ltm ct_dst_src_ltm`
* seed 2027: 10 features, GOA-GA 239s (114 forests trained, 802 repeats from cache): `sbytes dbytes dttl res_bdy_len Djit ct_state_ttl ct_flw_http_mthd ct_srv_dst ct_src_dport_ltm ct_dst_sport_ltm`

## Per-class results (selected features, seed 42)

| Class | Test records | Precision | Recall | F1 | False alarm rate |
|---|---|---|---|---|---|
| Normal | 110938 | 99.5% | 99.6% | 99.5% | 3.43% |
| Generic | 10774 | 99.7% | 98.2% | 98.9% | 0.03% |
| Exploits | 2226 | 52.3% | 84.6% | 64.7% | 1.36% |
| Fuzzers | 1212 | 62.1% | 50.8% | 55.9% | 0.30% |
| DoS | 818 | 30.6% | 9.4% | 14.4% | 0.14% |
| Reconnaissance | 699 | 92.3% | 77.0% | 83.9% | 0.04% |
| Analysis | 500 | 38.2% | 11.0% | 17.1% | 0.07% |
| Backdoor | 500 | 32.5% | 13.6% | 19.2% | 0.11% |
| Shellcode | 378 | 67.9% | 89.7% | 77.3% | 0.13% |
| Worms | 44 | 39.3% | 79.5% | 52.6% | 0.04% |

## Smaller sample (5%, 135,623 records), three seeds

| Setting | Features | Accuracy | Weighted F1 | Weighted precision | Weighted recall | Macro false alarm rate | Train time (s) |
|---|---|---|---|---|---|---|---|
| All features | 41 | 94.52% ± 0.07 | 94.57% ± 0.07 | 94.82% ± 0.10 | 94.52% ± 0.07 | 0.82% ± 0.01 | 3.5 |
| Selected, w = 0.1 | 7–12 | 94.22% ± 0.35 | 94.21% ± 0.38 | 94.54% ± 0.25 | 94.22% ± 0.35 | 0.93% ± 0.09 | 1.5 |
| Selected, w = 0.01 | 12–16 | 94.49% ± 0.13 | 94.54% ± 0.11 | 94.82% ± 0.11 | 94.49% ± 0.13 | 0.83% ± 0.04 | 1.7 |

Files: `results/sample0.05-seed<N>.json` (w 0.1) and `results/seed<N>-w0.01.json` (w 0.01).

## Experiments: what changes the accuracy (seed 42, one run each)

| Setting | Accuracy, all features | Accuracy, selected features (count) |
|---|---|---|
| Main setting (sample 0.2, w 0.01, 35 trees) | 97.40% | 97.36% (14) |
| Sample 0.2, w 0.1 | 97.40% | 96.98% (7) |
| Sample 0.2, w 0.01, 100 trees | 97.39% | 97.38% (14) |
| Sample 0.05, w 0.1 | 94.44% | 93.91% (7) |
| Sample 0.05, w 0.01 | 94.44% | 94.47% (13) |
| Sample 0.05, keep IP/port/time columns, w 0.1 | 94.69% | 94.64% (16) |
| Sample 0.05, Normal vs Attack (2 classes), w 0.1 | 99.23% | 98.96% (7) |
| Sample 0.05, Normal vs Attack, keep IP/port/time, w 0.1 | 99.29% | 99.08% (15) |

## What the numbers say
* **More data is the biggest gain:** a 20% sample instead of 5% raises accuracy from about 94.5% to 97.3%. Part of this is more attack examples to learn from, and part is that the larger sample has the dataset's real share of Normal traffic (87%), which is easy to classify.
* **`w` controls the size of the selection.** The fitness is validation accuracy + w × (1 − selected/total). With w = 0.1 the reward for dropping features (up to 0.1) outweighs small accuracy differences, so GOA-GA keeps about 7 features and loses about 0.4 points. With w = 0.01 it keeps 10–16 of 41 with almost no loss, and the smaller forests train in about half the time.
* **More trees do not help:** 100 trees gave the same accuracy as 35 at about three times the training time.
* **IP, port and time columns add only about 0.25 points**, so dropping them costs little and the model does not depend on these shortcuts.
* **Normal vs Attack is much easier (about 99%) than naming the attack type.** Check which task a paper reports before comparing.
* **The remaining errors are mostly DoS, Analysis, Backdoor and Exploits confused with each other** (see the per-class table). The weighted accuracy, dominated by Normal, hides this.
* **GOA-GA converges quickly:** most fitness evaluations repeat feature sets already tried (the cache count).
* **Text numbering after the split:** moving the numbering of proto/state/service after the split (to match the proposal) changed results by at most about 0.1 point. In the main runs, every protocol, state and service value in the test set also appears in the training rows, so the earlier version did not leak information either.
* **Comparison with the paper:** its 97.05% (48 features) and 98.54% (25 features) are validation accuracies read from Figures 2 and 3. Ours are on an untouched test set, with a leakage-free order, on a sample and without IP/port/time columns, so they are not directly comparable, but they are at a similar level.

## Issues found in the dataset (measured on the four raw files)
* **Duplicates:** only 2,016,862 of the 2,540,047 records are distinct; 523,185 (20.6%) repeat another record's features exactly. A random split can put copies of a test record in the training set, so test accuracy on UNSW-NB15 (ours and the paper's) is probably optimistic.
* **Conflicting labels:** 2,579 distinct feature rows (42,282 records) appear with more than one attack label, which no model can classify fully correctly.
* **Shortcut features:** 100% of attack records come from one subnet (175.45.176.x), and 92.8% of attacks have a source time-to-live (`sttl`) of 254 against 1.5% of normal traffic. These reflect the lab setup rather than attack behaviour. We drop IPs, ports and timestamps; the TTL features (`sttl`, `dttl`, `ct_state_ttl`) are kept and are sometimes selected by GOA-GA.
* **Imbalance:** Normal is 87.4% of records; Worms has 174 of 2.54 million.
* **Messy raw format:** no header row, blank labels for normal traffic, "Backdoor"/"Backdoors", stray spaces, hex and "-" ports, blank values, a byte-order mark at the start of each file, and a column name containing a space. All handled by `UnswLoader`.
* **Lab-generated, around 2015:** traffic from a test lab rather than a real network, so performance on a real cloud network is not guaranteed.
