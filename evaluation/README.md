# M5 review workflow and preserved M4 regression

M5 adds an **offline human-review workflow**, not a new claim of recommendation
quality. The current application catalogue contains 38 works. The committed
`rounds/m5-review-intake/` contains eight **developer-drafted development queries**,
a frozen copy of that catalogue, and two blank review forms. There are 27 candidate
labels and eight expected outcomes per reviewer. No grades, reviewer identities or
independence claims have been filled in by the implementation team.

`reports/annotation-m5-readiness.json` therefore records `pending_human_review`,
zero completed reviews and 70 pending judgments. It intentionally has no ranking
scores. The review gate must stay blocked until the required artifacts exist;
even completed forms do not prove a person's identity, independence or a blind
experiment. The CLI keeps `humanIdentityVerified=false`,
`blindHoldoutVerified=false` and `promotionGate=blocked_pending_external_audit`.

## Prepare and review a new round

Use the installed agent development environment from the repository root. The
delivered round already exists; preparation requires a **new directory** and
never overwrites it:

```bash
apps/agent/.venv/bin/python scripts/review-benchmark.py prepare \
  --dataset data/catalogue.v1.json \
  --intake evaluation/intake.m5.json \
  --output evaluation/rounds/m5-local-review
```

An intake declares its query provenance (`developer_draft` or `human_supplied`),
round ID and one to 50 cases. Each case has an ID, `dev`/`heldout` split and a
request. A split named `heldout` alone never makes the test blind. A changed corpus
or query definition requires a new round; do not edit an existing `round.json`
after reviewers have received it.

For each query, the candidate pool is **every work satisfying its explicit
category, entity, Chinese-edition and exclusion filters** in the frozen corpus.
It is not a ranker's top-k. Natural-language meaning is left for the reviewers to
judge. Candidate order is a deterministic hash of round/case/work IDs and contains
no algorithm rank, score or generated recommendation. Retaining irrelevant
candidates prevents an artificially small recall denominator.

Two actual reviewers should work separately on `review-a.json` and `review-b.json`
using the supplied corpus and its source links. Each must declare a distinct
reviewer ID, record whether they are independent of implementation/tuning, and
only set `attestation.completed=true` when every outcome and candidate is judged.
IDs can be study pseudonyms; identity verification happens outside this CLI.

Use this rubric consistently for this metadata-relevance task:

| Grade | Meaning |
| --- | --- |
| 0 | The available evidence does not support recommending this work for the request. |
| 1 | A peripheral match that needs a clear explanation of its limited relevance. |
| 2 | A relevant match supported by the work's recorded sources. |
| 3 | A direct match to the requested subject and reading intent. |

These grades concern the documented recommendation request, not literary quality,
full-text content or whether a reader will enjoy a novel. Every candidate,
including grade zero, needs a written rationale. Positive grades additionally
need at least one existing work-linked `sourceId`. Reviewers must open and assess
those sources themselves: the software checks that the reference exists and
belongs to the work; it cannot establish that a passage supports a subjective
grade. Source membership is not automatic factual validation.

Each query also needs explanatory `notes` and one outcome: `ranked` requires at
least one positive grade; `empty` and `clarification` require all candidates to
have grade zero. Empty candidate pools still need a human outcome and notes.
Unjudged candidates cannot be removed, and booleans, strings or fractions are
not valid integer grades.

```bash
apps/agent/.venv/bin/python scripts/review-benchmark.py check \
  --round evaluation/rounds/m5-review-intake/round.json \
  --review-a evaluation/rounds/m5-review-intake/review-a.json \
  --review-b evaluation/rounds/m5-review-intake/review-b.json \
  --output reports/annotation-local-01.json
```

Exit `2` means pending work or disagreements; `0` means two completed,
self-attested reviews agree; `1` means an invalid artifact. Output files must be
new paths. The delivered blank forms correctly produce exit `2`.

## Adjudicate, freeze and score

If completed reviewers disagree on any outcome or grade, use
`adjudication-template` with the same arguments as `check` and a new output path.
A third, distinct reviewer fills its entire form. It binds the hashes of both
reviews and the exact disagreement list, and cannot rewrite values on which the
first two reviewers agreed. Pending reviews, missing adjudication, reused reviewer
IDs, removed candidates and changed corpus hashes block freezing and scoring.

After real reviews are complete and agree, run:

```bash
apps/agent/.venv/bin/python scripts/review-benchmark.py freeze \
  --round evaluation/rounds/m5-review-intake/round.json \
  --review-a evaluation/rounds/m5-review-intake/review-a.json \
  --review-b evaluation/rounds/m5-review-intake/review-b.json \
  --output evaluation/rounds/m5-review-intake/benchmark.v1.json

apps/agent/.venv/bin/python scripts/review-benchmark.py score \
  --round evaluation/rounds/m5-review-intake/round.json \
  --review-a evaluation/rounds/m5-review-intake/review-a.json \
  --review-b evaluation/rounds/m5-review-intake/review-b.json \
  --benchmark evaluation/rounds/m5-review-intake/benchmark.v1.json \
  --output reports/reviewed-local-01.json
```

Where adjudication is needed, add `--adjudication PATH` to **both** commands.
The frozen annotation status is `two_reviews_self_attested_human`; it is not
automatically promoted to independent human gold. Scoring reconstructs the frozen
benchmark from the reviews before invoking the actual five workflow strategies
against the frozen HTTP fixture. It uses the policy planner, makes zero external
model calls, and has a 120-second overall bound. Pending M5 forms have not been
scored. Tests use clearly identified synthetic reviewers solely to exercise this
software path.

Each scoring attempt writes and fsyncs a `started` event to
`execution-log.jsonl` **before** any ranker executes, then records completion or
failure. A local exclusive lock prevents concurrent scoring, existing reports
cannot be replaced, and retries retain their attempt number and exposed status.
An interrupted run may leave a lock: inspect its audit record and confirm the
process has stopped before removing that lock. This filesystem audit is not
tamper-proof and cannot prove external experiment controls or reviewer behavior.
Preserve all attempts in the study's own controlled record. First local execution
and a `heldout` label never produce a software claim of a blind result.

## Preserved M4 provisional retrieval evaluation

`queries.v1.json` contains **34 frozen cases**: 20 development and 14 held-out;
25 have positive relevance labels and nine test empty/clarification behavior.
It was frozen at `2026-10-21T15:15:18.325456+00:00`, before viewing M4 strategy
outputs. Its SHA-256 is
`2f531a8341cc09b07d9cff0a4d6c96fe0ccef8a5c369a00742fd26d67e9ad4bc`.

The annotation status is **`provisional_not_independent_human_gold`**. Labels were
created by the implementation team from the existing 30-work catalogue. Every
positive relevance label references existing work or source-checked relation
source IDs. These judgments identify bibliographic matches, not story facts,
reading quality, complete franchise coverage or rights to novel text. The split
does not make the labels independently reviewed. No independent human review is
claimed. The promotion gate remains **blocked**.

## Run

Run from the repository root with the installed agent development environment:

```bash
apps/agent/.venv/bin/python -m pytest evaluation/test_metrics.py -q
apps/agent/.venv/bin/python scripts/evaluate-retrieval.py --split dev --output reports/retrieval-dev-local.json
apps/agent/.venv/bin/python scripts/evaluate-retrieval.py --output reports/retrieval-m5-regression.json
apps/agent/.venv/bin/python scripts/retrieval-smoke.py --api http://127.0.0.1:18080 --agent http://127.0.0.1:18081 --output reports/retrieval-smoke-local.json
npx playwright test tests/e2e/retrieval.spec.ts
```

Use development cases for implementation work. Run held-out once the algorithm
and parameters have been fixed. Do not change a held-out annotation to improve a
score. A substantive corpus or annotation change requires a new version; the
runner checks both the frozen query bytes and the original seed hash. M5 preserves
the exact original 30-work seed at `fixtures/catalogue.m4.json` (SHA-256
`28b3450275b8a97a6d85d815e2cc529e767be612e5b5db1d7caf08c7130daea7`).
The expanded live seed does not silently replace that frozen evaluation universe.
Reports record both the original logical path and the resolved frozen-file path.
The M5 regression uses the original 34 queries/labels without modification and
remains an exposed regression, not a new 38-work quality experiment.

The offline evaluator invokes the actual
`RecommendationWorkflow(client).run(RecommendationRequest(...))` for baseline,
BM25, hybrid, feature rerank and conditional policy. Its constructor deliberately
does not load a provider from the environment. Nonzero model calls are a failure.
Each run gets a fresh HTTP fixture over an identical hydrated catalogue snapshot.
The baseline `/works` fixture implements Java's literal whole-query substring
search, category/entity/Chinese AND filters and ordering. It does not use the new
retrieval scorer, tokenizer or ranker. The snapshot fixture provides the same work,
entity and source records; it is not a second relevance oracle.

The offline revision hashes canonical fixture content; it is not expected to
equal Java's serialized snapshot hash. The report records both source-file hashes
and the exact Python code-file hash manifest, plus Git HEAD and whether code
changed during the run. A working-tree hash matters because a Git commit alone
does not identify uncommitted code.

The first full run is preserved as
`reports/retrieval-m4-evaluation-first-heldout.json`, with its exact hash in
`heldout-exposure.v1.json`. It exposed a partial Chinese lexical match for one
synthetic unknown query in four strategies; the baseline returned empty. Labels
and parameters were not changed for this observation. Subsequent runs automatically
include the exposure record and are labeled `exposed_regression_reexecution`.
Use `--rerun-note` to record an intervening fix. They cannot be described as a new
blind held-out test. The original failed result remains reviewable.

The subsequent disclosed regression run in
`reports/retrieval-m4-evaluation.json` completed all 170 workflow executions and
passed all 45 empty/clarification checks, with zero hard-constraint or telemetry
violations and zero model calls. The intervening general contract rule requires
all content terms to be supported by the hard-filtered metadata vocabulary when
no entity has been resolved. Verified entity queries keep their evidence path.
The ranker constants and frozen labels were unchanged. This successful rerun is
an exposed regression result, not independent evidence of recommendation quality.

## Measures and interpretation

- `effectiveK = min(--k, frozen expected maximum item count)`. Default `--k` is
  three. A natural-language maximum-one query is evaluated at one.
- nDCG uses gain `2^grade - 1`, discount `log2(rank + 1)`, and the ideal ordering
  of all positive frozen qrels.
- Recall is distinct relevant IDs in the first k slots divided by all positive
  qrels for that case. If six books are relevant and only three are requested,
  recall cannot exceed one-half; this is intentional.
- MRR is the reciprocal rank of the first relevant result within the first k
  slots. Missing relevant results score zero. Duplicate IDs retain their slots
  but add no second gain, and are also contract violations.
- Empty/clarification cases have no positive relevance denominator. Their ranking
  metrics are **null**, never a fabricated perfect score, and they are omitted
  from ranking means. Their expected terminal behavior is reported separately.
- Hard constraints are checked against the frozen expected constraints and the
  actual corpus, not the response's own `verifiedChinese` or category claims.
  Work exclusion, source evidence, verified relation and edition requirements,
  duplicate IDs and returned limits are checked independently of ranking scores.
- `httpToolCalls` counts actual catalogue HTTP reads. Local retrieval operations
  appear in `execution.retrievals`; they are not counted as network tools.
- Reports contain per-query paired results and deltas, separate dev/heldout
  aggregates, real `perf_counter_ns` wall measurements, interpreter/platform and
  package versions, execution trace and revision evidence.

An evaluation exits nonzero for an execution, constraint, expected empty/
clarification or telemetry failure. A legitimate baseline retrieval miss reduces
its ranking metrics; it does not masquerade as infrastructure failure. Numeric
quality differences are descriptive results for this fixture, not a promotion
criterion. Single-process, single-observation in-memory fixture times do not
measure network/database latency, live-model performance, service percentiles or
scalability. No significance or real-world superiority claim is supported.

`retrieval-smoke.py` is separate: it verifies a real PostgreSQL-profile Java API,
an unchanged complete snapshot, all five strategies, evidence/constraint
preservation, multi-field lookup, unknown queries, Chinese empty results,
conditional policy paths and errors. It requires an unconfigured policy planner
and makes no provider calls. It also checks that legacy read hydration and the
snapshot agree. Its elapsed HTTP timings are runtime diagnostics, not benchmarks.

The four new browser tests preserve the existing suite and exercise strategy
selection, evidence navigation, visible execution and scores, an expanded mobile
trace, honest unknown results, and the authenticated Java recommendation bridge
with server-owned read exclusions. The account test uses a random temporary
session, removes its test shelf entry and logs out; it never saves browser state,
traces, screenshots, video, passwords, cookies or CSRF values to reports.

## Independent review required before promotion

A future version needs reviewers who did not implement or tune the algorithm,
explicit task definitions, disputed-label adjudication, broader catalogue
coverage, a new locked holdout, and representative user queries. Record those
review artifacts and their provenance before changing annotation status or the
blocked promotion gate. Existing source permissions remain unchanged: metadata
only, no embedding, LLM context or novel full-text permission.
