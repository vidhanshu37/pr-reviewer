# Evaluation

## Method
- 19 real pull requests, replayed from saved diffs (no live GitHub, repo search off, critic off) so runs are repeatable.
- All 59 findings were labelled by hand: **real**, **nitpick**, or **false alarm**. Rule: "would I have fixed this in my own PR?"
- Scripts: `evals/collect.py` (fixtures), `run.py` (run the graph), `label.py` (labelling), `score.py` (metrics).

## Baseline (baseline-v1)

| Metric | Value |
|---|---|
| Findings labelled | 59 (29 real, 18 nitpick, 12 false alarm) |
| Precision, strict / loose | 49% / 80% |
| Bugs specialist precision | 40% (12 of 30) |
| Conventions specialist precision | 48% |
| Security | 6 of 6 real (only 6 findings) |
| Findings on lines never shown to the model | 3.2% (2 of 63) |
| Avg per PR | ~48 s, ~7.2K tokens |

## Limits
- My own PRs, one labeller, one run. Labels were assigned after seeing the output, so this is a baseline, not a golden dataset.
- **Recall is not measured** (no expected-issue set yet).
- The **critic is not evaluated**: in this harness it had no file content, so the baseline is critic-off.
- Prompt-injection behaviour is not tested.

## Next
Critic replay against the same 59 labels, a golden set for recall, retrieval and faithfulness metrics for the conventions node, an injection test set.