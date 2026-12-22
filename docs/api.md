# HTTP API reference

Request bodies use the server's model definition, which embeds the libraries' JSON formats
directly: Combo's `DecisionSpaceDef`, Klause's `ProblemJson` and `ExactRealJson`, and
Kumulant's canonical statistic JSON.
This page covers the routes and how those formats appear in requests.

## Shared lifecycle

`POST /v1/models` creates an immutable definition with retained, mutable state.
It returns `201`, `{"id":"..."}` with a UUID model identifier, and a `Location` header.

| Request | Purpose |
| --- | --- |
| `GET /v1/models` | List model identifiers |
| `GET /v1/models/{id}` | Read `definition`, `capabilities`, `state`, and the `ticket` layout |
| `POST /v1/models/{id}/evaluate` | Check a supplied decision and evaluate its objective |
| `POST /v1/models/{id}/recommend` | Return the best known decision |
| `POST /v1/models/{id}/recommend/ticket` | Return the best known decision as a ticket |
| `POST /v1/models/{id}/propose` | Select decisions to gather evidence |
| `POST /v1/models/{id}/propose/ticket` | Select one decision as a ticket |
| `POST /v1/models/{id}/observe` | Add an observation |
| `POST /v1/models/{id}/observe/{ticket}` | Report the outcome of a ticket's decision |
| `DELETE /v1/models/{id}/proposals/{proposal}` | Cancel a pending proposal of the default learner |
| `POST /v1/models/{id}/reset` | Reset a standalone statistic or bandit |
| `DELETE /v1/models/{id}` | Release the model |

Each model advertises its supported operations in `capabilities`. A statistic can
observe; a bandit can also propose; a decision model can evaluate and recommend.
An observed objective adds proposals and feedback to that same decision model.
`GET /health` reports process health.

## Native problems

`problem` embeds Klause's canonical `ProblemJson` document directly. It retains every
registered native factor, sparse and open domains, 64-bit declarations, exact factor
constants, implied-factor flags, symmetry declarations, resource settings, and source
semantics. Combo delegates decoding and encoding to Klause. `space` remains the named
schema convenience; a definition selects either `problem` or `space`.

For example, constrain a sparse integer column using a native table:

```json
{
  "problem": {
    "ints": [{"lower": 0, "upper": 10, "values": [[0, 2], [9, 10]]}],
    "factors": [{"table": {"vars": [0], "tuples": [[1], [9]]}}]
  },
  "objective": {"minimize": "ints.0"}
}
```

Native columns are addressed as `bools.0`, `ints.0`, and `reals.0`, in their separate
native namespaces. `/recommend` returns `ints.0 = 1` here. `/evaluate` accepts
`{"values":{"ints.0":9}}`. Any subset of native columns can be held fixed using
`given`; `values` supplies the remaining columns for evaluation. The server returns
the supplied columns under `given` and the others under `values`.

To learn a measured objective over exactly the same problem, replace `objective`
with `{"maximize":"reward"}` and add `"outcome":"reward"`. `/propose` and
`/observe` then use the existing forest learner and retained proposal lifecycle.
The existing `learning` configuration also supports the native linear learner, whose
feedback echoes the proposal with its native `values` and `given` columns.
Native constraints always remain attached during proposal search.

A named statistic can supply an existing numeric column directly:

```json
{
  "problem": {"ints":[{"lower":0,"upper":8},{"lower":0,"upper":8}],
    "factors":[{"linear":{"vars":[0,1],"coefficients":[1,-1],"op":"GE","bound":0}}]},
  "objective": {"minimize":"ints.0"},
  "statistics": {"demand":"mean"},
  "inputs": {"ints.1":{"statistic":"demand","value":"mean"}}
}
```

After observing demand, each decision freezes its mean and pins `ints.1` with a
native equality. This works for known objectives and learned outcomes. Native
bindings select an explicit scalar projection; interval interpretation stays in
the named schema DSL. Callers cannot override bound columns.

Imported problems use Klause's source strategy. Open domains do not acquire finite
boxes, and native `unbounded`, `unattained_limit`, and `unknown` verdicts remain
distinct. Support for a mathematical fragment depends on Klause's selected native
route; accepting its document does not promise a proof for every factor combination.
Known-objective solving retains native exact assignments. Integer responses beyond
`Long` use decimal strings; rational reals that are not exactly binary64 use fraction
strings such as `"1/3"`. These values can be submitted again for evaluation.
Irrational and symbolic real values use an exact envelope, for example:

```json
{"exact":{"root":{"coefficients":["-2","0","1"],"index":2}},"approximation":1.4142135623730951}
```

`exact` is Klause's canonical `ExactRealJson` value. A root uses rational polynomial
coefficients in ascending exponent order and a one-based index among distinct real
roots. Closed analytic values use the same codec, such as `{"exact":{"exp":"1"}}`
or `{"exact":{"pi":{}}}`. Sums, products and powers retain structured native
expressions. Variable references and expression strings are not exact values.

The envelope can be submitted unchanged in `values` to `/evaluate`, or in `given`
to `/recommend`, `/evaluate`, and `/propose`. `approximation` is optional on input
and never constrains the solver; an approximation without `exact` is rejected.
Nonfinite display approximations are returned as `null`. Klause checks root
selection and function domains, and pins the authoritative value through native
constraints. Unsupported symbolic optimization or factor encodings retain
`unknown`; exact satisfaction can still return a feasible witness.

Learned numerical features and predictions use Double approximations. Native
candidate generation, retained proposal contexts and echoed linear proposals preserve
exact solver witnesses.
Exact matching and proposal identity never use the feature approximation.

## A moving average

Create a model:

```http
POST /v1/models
Content-Type: application/json

{"stat":{"ewma":{"alpha":0.1}}}
```

Feed the returned identifier an observation:

```http
POST /v1/models/{id}/observe
Content-Type: application/json

{"value":42.0}
```

The response is the current snapshot: `{"totalWeights":1.0,"mean":42.0}`.
Reading the model returns that snapshot under `state`.

To add one automatically to every observation, compose the statistic:

```json
{
  "stat": {
    "transform": {
      "expr": {"add":[{"input":"x"},1]},
      "inner": {"ewma":{"alpha":0.1}}
    }
  }
}
```

The same observation then produces a mean of `43.0`. Here `{"input":"x"}` names the incoming value in the canonical expression format;
expressions are structured JSON.
The server passes `stat` directly to the native serializable specification.
Filters, weighting, groups, and other compositions use that same format.

## Decisions with a known objective

Declare decision variables and context supplied at request time. An objective
names the variable to minimize or maximize:

```http
POST /v1/models
Content-Type: application/json

{
  "space": {
    "variables": {"workers":{"int":[1,8]}},
    "context": {"load":{"int":[1,8]}},
    "constraints": {
      "capacity": {"ge":[{"ref":"workers"},{"ref":"load"}]}
    }
  },
  "objective": {"minimize":"workers"}
}
```

This requires `workers >= load`. Recommend with the current load:

```http
POST /v1/models/{id}/recommend
Content-Type: application/json

{"given":{"load":3}}
```

```json
{
  "status":"optimal",
  "values":{"workers":3},
  "given":{"load":3},
  "objective":{"name":"workers","value":3}
}
```

To evaluate a supplied configuration, send
`{"given":{"load":3},"values":{"workers":4}}` to `/evaluate`.
It returns `status: "feasible"` and the objective value; `workers: 2` returns
`status: "infeasible"`. Every request must supply every context variable and,
when evaluating, every decision variable. Context is fixed for that request.

Linear relationships can define objective variables too. For example, declaring
`"cost":{"int":[0,20]}` and adding the named constraint
`{"eq":[{"ref":"cost"},{"mul":[2,{"ref":"workers"}]}]}`
allows `{"minimize":"cost"}`. There is no expression string language.

Without an objective, `/recommend` returns any feasible assignment. Search results
distinguish `feasible`, `optimal`, `best_found`, `infeasible`, `unbounded`, and
`unknown`. Real-valued optimization conservatively reports `best_found` rather
than claiming a proof of continuous optimality.

## Decisions with an observed objective

When an objective must be measured, name it as an `outcome` outside the search
domain:

```http
POST /v1/models
Content-Type: application/json

{
  "space": {"variables":{"workers":{"int":[1,8]}}},
  "outcome": "latency",
  "objective": {"minimize":"latency"},
  "stat": {"ewma":{"alpha":0.1}},
  "seed": 42
}
```

The optional `stat` tracks observed objective values. Request experiments:

```http
POST /v1/models/{id}/propose
Content-Type: application/json

{"count":2}
```

```json
{
  "status":"ready",
  "proposals":[
    {"id":1,"status":"pending","values":{"workers":3},"given":{}},
    {"id":2,"status":"pending","values":{"workers":6},"given":{}}
  ]
}
```

The values above are illustrative. Pending proposals reserve their configuration.
Execute them outside the server and report the measured outcome by proposal ID:

```http
POST /v1/models/{id}/observe
Content-Type: application/json

{"proposal":1,"values":{"latency":82.4}}
```

Feedback may arrive out of order. The default learner retains the original decision and
context, records feedback once, and updates the optional statistic. Model state
contains `observations`, `proposals`, and the optional `stat` snapshot. `proposals`
lists every pending proposal, and closed proposals until the server restarts.
Observation requests can also supply positive finite `weight` and nonnegative
finite `noiseVariance`.

Linear learning keeps nothing per proposal. Its proposals have no `id` or `status`, its
state has no `proposals`, and it does not offer `cancel`. Feedback echoes the proposal
object in place of its ID, with its `values`, `given` and any `inputs`:

```json
{"proposal":{"values":{"workers":3},"given":{"load":2}},"values":{"latency":82.4}}
```

The server checks that the echoed configuration assigns every decision variable and
satisfies the constraints under its context, then trains on it. An infeasible one
returns `400` with `infeasible_proposal`, and one the solver budget cannot check returns
`422` with `unverified_proposal`. Since nothing is retained, the same proposal can be
observed more than once, and any feasible configuration can be reported, proposed or not.

Use `/recommend` with the same `given` shape as a known objective. Its result has
`status: "estimated"` and `objective: {"name":"latency","estimate":...}`.
`/evaluate` similarly predicts the objective for supplied feasible decisions.
These operations require at least one observation; otherwise they return `409`
with `insufficient_evidence`. Estimates do not claim proven optimality.

Cancel a default-learner proposal to release its reservation without adding evidence.
Proposal IDs are issued in increasing order from 1. Feedback for or cancellation of a closed
proposal returns `409` with `proposal_closed`, whether or not it is still listed; an ID
the model never issued returns `404` with `unknown_proposal`. Batch proposals return `ready`,
`partial`, or `unavailable`, with up to 64 proposals per request.

## Tickets

A ticket is one decision packed into a short string of digits and letters, for passing
through URLs, file names or labels. Every model with a decision space or native problem
makes them. `/propose/ticket` takes the same body as `/propose` but at most one proposal,
and `/recommend/ticket` the same body as `/recommend`. Both answer with the ticket as
`text/plain`, or `409` with `no_decision` when there is none to pack:

```http
POST /v1/models/{id}/propose/ticket
Content-Type: application/json

{"given":{"load":3}}
```

```text
06uHZhg
```

Report the outcome with the ticket in the path and the rest of an observation in the body:

```http
POST /v1/models/{id}/observe/06uHZhg
Content-Type: application/json

{"values":{"latency":82.4}}
```

A ticket holds what feedback needs: under linear learning the decision's values, given
context and statistical inputs; for the default learner also its proposal ID. The default
learner takes feedback only for its own proposals, so a recommendation ticket is for reading.
A malformed ticket, or one from another model, returns `400` with `invalid_ticket`.

To read a ticket without the server, the model description's `ticket` field gives its layout:

```json
{"version":1,"check":40213,"columns":[
  {"name":"workers","type":"int","role":"value","min":1,"max":8},
  {"name":"load","type":"int","role":"given","min":1,"max":8}]}
```

The ticket and `check` above are illustrative. The SDKs decode with the layout, so callers
see the decision as a proposal object and never the encoding. The layout packs:

- A version byte, then the 16-bit `check`, which ties tickets to one model, most significant
  byte first. The rest is a bit stream, most significant bit first, padded with zero bits to
  a whole byte.
- A bit saying whether a proposal ID follows, then the ID as a varint: 7-bit groups, low
  first, each in a byte whose top bit says another follows.
- For each `chosen` column, in order, a bit saying whether the caller gave it. Native columns
  are `chosen`, since a request may pin any of them; other columns are `value` (under
  `values`), `given` or `input` (under `inputs`, keyed `name.value`).
- Each column's value, in order:
  - `bool`: one bit.
  - `int`: the offset from `min` in the fewest bits that hold `max - min`.
  - `nominal`: the label's index in the fewest bits that hold the last index.
  - `float`: an IEEE 754 binary64 value.
  - `integer`: a native integer of any width, zigzag encoded (`2n` or `-2n - 1`) as a varint.
    Decoders return it as a JSON number when it fits 64 bits and as a decimal string otherwise.
  - `real`: a two-bit tag; 0 is a binary64 number, 1 a rational as text, and 2 a binary64
    approximation (NaN for none) followed by the exact Klause real as compact JSON text, which
    decodes to `{"exact":...,"approximation":...}`. Text is a varint byte length and UTF-8.

Base62 turns the bytes into text, in blocks of 32 bytes. Each block is a big-endian number
written in a fixed count of digits from `0-9a-zA-Z`: the fewest that hold any number of the
block's bytes, increased where needed so that every block length has its own digit count.
That is kencode's `Base62`. `sdk/schema/ticket-vectors.json` holds golden tickets that every
decoder must reproduce.

## Statistics and bandits

The `stat` field also accepts discrete, paired, vector, and regression statistics,
as well as ordinary and contextual bandits. Send one observation to `/observe`:

| Model input | Observation |
| --- | --- |
| Series | `{"value":42.0}` |
| Discrete | `{"value":42}` |
| Paired | `{"x":1.0,"y":2.0}` |
| Vector | `{"x":[1.0,2.0]}` |
| Regression | `{"x":[1.0,2.0],"y":3.0}` |
| Ordinary bandit | `{"arm":0,"reward":0.8}` |
| Contextual bandit | `{"arm":0,"x":[1.0,2.0],"reward":0.8}` |

These observations accept finite `weight`, defaulting to `1.0`; zero and negative
weights follow the statistic's semantics. Stat observations also accept
`timestampNanos`; otherwise the server stamps nanoseconds since the Unix epoch,
monotonic within a process. Reads can specify
`GET /v1/models/{id}?timestampNanos=...` in that same clock domain.
Undefined or non-finite statistical outputs are JSON `null`.

For `bayesianRegression`, supply `priorMean` as a list of coefficients and
`priorCovariance` as a list of rows, for example `[1,2]` and `[[2,0],[0,3]]`.
When migrating a definition, unwrap the mean's `values` and convert each
column-major covariance buffer into rows. Regression responses keep the
`{"values":[...]}` vector format and `{"rows":2,"cols":2,"values":[...]}`
matrix format with values in column-major order.

For example, create a two-arm bandit:

```json
{"stat":{"multiArmed":{"nbrArms":2,"policy":{"epsilonGreedy":{"epsilon":0.0}}}},"seed":42}
```

`POST /v1/models/{id}/propose` with `{}` returns
`{"status":"ready","proposals":[{"values":{"arm":0}}]}`.
Report its reward through `/observe`. Arm selection does not reserve a
configuration, so these proposals have no identifier.

A contextual example:

```json
{
  "stat": {
    "regressionContextual": {
      "nbrArms":2,
      "regression":{"bayesianRegression":{"featureSize":2}},
      "posterior":{"linUcb":{}},
      "exploration":1.0
    }
  }
}
```

Propose with `{"x":[1.0,2.0]}` and observe with that same context, the chosen arm,
and the reward. Bandit state includes an `arms` array; pooled regressors also
include `global`. Grouped statistics retain their native snapshot structure.
`/reset` restores a standalone stat or bandit to its baseline.

Kumulant retired the `tracked` bandit wrapper. Before upgrading, export any
metrics you need from existing tracked models. Create a new model with the
former `inner` definition as its `stat` and record choices and rewards separately.
The server rejects tracked definitions with HTTP 400. Saved tracked states
cannot be restored into an unwrapped bandit.

## Statistical inputs in decision constraints

A model can own named native statistics and bind their outputs into Klause
constraints. Input names are references, not additional decision variables:

```json
{
  "space": {
    "variables": {"capacity":{"int":[0,200]}},
    "constraints": {
      "enough": {"ge":[{"ref":"capacity"},{"ref":"latency"}]}
    }
  },
  "objective": {"minimize":"capacity"},
  "statistics": {"timings":{"band":{"inner":"variance","k":1}}},
  "inputs": {"latency":{"statistic":"timings"}}
}
```

Observe the statistic using its existing native input fields:

```json
{"statistic":"timings","observation":{"value":80}}
```

After observations of 80 and 120, this native band has lower/upper outputs of
80 and 120. A recommendation chooses capacity 120, because `capacity >= latency`
must hold throughout the interval. The response includes the selected projections
under `inputs`; only capacity appears under decision `values`. Each solve reads
one snapshot per named statistic, then creates fixed native declarations. The
solver cannot choose a convenient statistical value, and callers cannot override
inputs through `given` or `values`.

Bare interval references support comparisons and linear integer arithmetic with
known integer coefficients, including negative coefficients and cancellation.
Equality must hold at both endpoints; inequality must exclude the entire interval.
Conjunctions and implication with a decision-only condition are supported.
Uncertain disjunctions, compound negations, and nonlinear arithmetic require
explicit projections. For example:

```json
{"le":[{"mul":[{"ref":"latency.upper"},{"ref":"workers"}]},1000]}
```

A projection selects its same-named native numeric output. Optional aliases use
structured paths: `"projections":{"mean":["center"]}` exposes a band's center as
`latency.mean`. `path` selects a nested result object, so multiple inputs can view
one shared joint statistic; its paired/vector observation is still updated once.
All views use the same snapshot. Correlations are not used to tighten the interval
bounds in this version.

For a fixed scalar input, select its output with `value`:

```json
{
  "statistics":{"latency":{"ewma":{"alpha":0.1}}},
  "inputs":{"latency":{"statistic":"latency","value":"mean"}}
}
```

The snippet above supplies fields to a model with a decision space. Explicit
projections can also be named objectives, such as `"minimize":"latency.mean"`.
Missing, nonfinite, or inverted interval outputs are errors. Integer expressions
require exactly representable 32-bit integer projections; values are never rounded.
Fractional projections work with native `floatLinear` constraints and the real DSL.

The Kotlin handles `StatisticalInt("latency")` and `StatisticalReal("latency")`
implement Klause's existing term interfaces. Their `upper`, `lower`, `mean`,
`median`, and `projection(name)` members produce ordinary Klause references.
They introduce no serialized expression nodes. For example, using Klause's
existing operators:

```kotlin
val latency = StatisticalReal("latency")
val constraint = latency lt 100.0
```

The binding must be declared in `ModelDefinition.inputs`. Statistical inputs
support feasibility, known objectives, and learned objectives as described below.
Candidate-dependent statistical predictions and sampling statistical input
distributions are not implemented. Native bands retain Kumulant's own meaning; the
integration does not interpret a scale multiplier as a calibrated confidence level.
Before solving, each referenced statistic needs a positive-weight observation
(`409 insufficient_evidence` otherwise).

## Learning with statistical context

A learned objective can use statistics as context. Declare the context's native
domain and bind a scalar projection to it:

```json
{
  "space": {
    "variables": {"workers":{"int":[1,8]}},
    "context": {"load":{"int":[1,8]}},
    "constraints": {
      "capacity":{"ge":[{"ref":"workers"},{"ref":"load"}]}
    },
    "interactions": [{
      "name":"workers_load",
      "lhs":{"kind":"IntContext","path":["context","load"]},
      "rhs":{"kind":"IntDecision","path":["workers"]}
    }]
  },
  "statistics": {"demand":"mean"},
  "inputs": {"load":{"statistic":"demand","value":"mean"}},
  "outcome":"reward",
  "objective":{"maximize":"reward"},
  "learning": {
    "regression":{"bayesianRegression":{"featureSize":3}},
    "posterior":"multivariateGaussian"
  }
}
```

Here the features are workers, load, and their interaction. The regression and
posterior use Kumulant's existing specifications and canonical serialization.
The regression contains its prior; `posterior` independently specifies how to draw
coefficients. This initial linear option supports Bayesian regression with the
multivariate Gaussian sampler. The declared feature count must match the native
projection, including contexts and interactions. `exploration` defaults to `1.0`.
This trial adapter currently requires linear numeric scales.
Omitting `learning` retains the default history-based optimizer.

Feed demand with `{"statistic":"demand","observation":{"value":4}}`, then
call `/propose` with `{}`. The statistic supplies load; callers must omit bound
contexts from `given`. Other contexts still need to be supplied. The selected
value appears as `"inputs":{"load.mean":4}` in the result.

Each request reads one snapshot per statistic, and every proposal in its batch
uses the same resolved context. Linear proposals draw a coefficient vector once
per proposal and optimize under that draw. Proposals within one batch are distinct;
when earlier batch members are excluded, selection ranks a bounded pool of feasible
candidates. Separate requests may repeat a proposal.
Recommendations optimize the posterior mean. Both use the existing native linear
feature projection, including context interactions.

Feedback trains on the proposal's own context, even if statistics changed
before the reward arrived: the default learner retains it, and linear feedback echoes
the proposal's `inputs`, which must bind every statistical input. Reading or updating a statistic does not reset the
learner or add a reward observation. Statistical input values are never sampled by
the coefficient policy. They remain pinned in constraints as well as predictions.

Learned bindings require a scalar `value` inside a declared numeric context
domain. Integer contexts require exact integers. Native float declarations are
continuous reals and accept any value within their bounds. Values outside the
domain return `400` without issuing a proposal; retained real coordinates accept
fractional values unchanged. Linear feedback accepts weights
but rejects per-observation `noiseVariance`, which the native linear update API
does not support.

## Solver settings

A definition may set `solver` to size the search for one model. Absent fields use
the server defaults:

```json
{"space": {...}, "objective": {"minimize": "workers"},
 "solver": {"decisions": 500000, "forestTrees": 20}}
```

| Field | Default | Limit | Bounds |
| --- | --- | --- | --- |
| `decisions` | 100,000 | 1,000,000 | Backtracking decisions per static solve and per learned candidate minimization |
| `searchDecisions` | 10,000 | 100,000 | Backtracking decisions per round of learned candidate search |
| `searchFlips` | 2,000 | 20,000 | Local search flips per round of learned candidate search |
| `candidateBatch` | 64 | 256 | Candidates generated per learned search round |
| `candidatePool` | 256 | 2,048 | Candidates retained across rounds; at least `candidateBatch` |
| `forestTrees` | 10 | 100 | Trees in the default learner's forest surrogate |

A value above its limit returns `400` and creates no model. Settings are stored
with the definition. Limits apply when a model is created, so models stored
earlier keep their settings after a limit is lowered. A smaller budget can turn an
`optimal` answer into `best_found` or `unknown`.

## Configuration

The server reads its limits from environment variables:

| Variable | Default |
| --- | --- |
| `EIGNEX_SERVER_HOST` | `127.0.0.1` (`0.0.0.0` in the image) |
| `EIGNEX_SERVER_PORT` | `8080` |
| `EIGNEX_SERVER_MAX_MODELS` | `1000` |
| `EIGNEX_SERVER_WORKERS` | `2` |
| `EIGNEX_SERVER_QUEUE_CAPACITY` | `64` |
| `EIGNEX_SERVER_DEFAULT_TIMEOUT_MILLIS` | `30000` |
| `EIGNEX_SERVER_MAX_TIMEOUT_MILLIS` | `300000` |
| `EIGNEX_SERVER_MAX_BODY_BYTES` | `2097152` |
| `EIGNEX_SERVER_CHECKPOINT_INTERVAL_MILLIS` | `60000` |

Each solver setting has a default and a limit: `EIGNEX_SOLVER_DECISIONS` and
`EIGNEX_SOLVER_DECISIONS_LIMIT`, and likewise `SEARCH_DECISIONS`,
`SEARCH_FLIPS`, `CANDIDATE_BATCH`, `CANDIDATE_POOL` and `FOREST_TREES`, with the
values in the table above. The server refuses to start on a malformed value, a
default above its limit, or a default timeout above the maximum.

## Initial scope and operation limits

The public contract is the server's `ModelDefinition`. Its `space` is the existing
`DecisionSpaceDef`: native Klause `VarSpec` declarations and `BoolExpr` constraints,
including structured arithmetic, logical expressions, global constraints, and
nested spaces. The server has no separate variable or constraint DTO. Statistics
use Kumulant's canonical JSON, including native expression bindings.

The current HTTP runtime supports scalar decisions: `"bool"`, `{"int":[min,max]}`,
`{"float":{"min":0.0,"max":1.0}}`, and `{"nominal":["a","b"]}`.
Nested assignments use qualified names, such as `child.workers`. Context supports
bounded integers, Booleans, and native floats declared at the root. Every context must be supplied;
optional context is not yet supported. Real values are pinned with native equality rows before solving or validating
an assignment, so constraints are checked against the requested real values.
Real-valued context interactions use the same native feature projection as
integer context interactions. The Kotlin DSL exposes `realVar` / `contextReal`
and `floatVar` / `contextFloat` for continuous declarations; both retain Klause's
canonical float JSON. An observed objective is one finite real outcome;
constraints cannot depend on it. Attached outcome statistics must accept scalar
observations. These runtime limits do not introduce another serialization format.

Statistical bindings are owned by the server and lower into native Klause declarations.
Klause and Kumulant are consumed unchanged; the server defines no binding DTO or
expression vocabulary.

Malformed input and unsupported operations return `400`; unknown models and
proposals return `404`. Saturation returns `503` with `Retry-After`.
Errors have the shape `{code, message}`. Infeasibility is a normal result (`200`).

Calls on one model are serialized. By default two CPU workers serve independent
models, with at most 66 admitted calls across execution and waiting. The server
retains up to 1,000 models; delete unused ones to release capacity. Bodies are
limited to 2 MiB (`413` on overflow). [Configuration](#configuration) changes
these limits.

Operations have a default deadline of 30 seconds, including admission waiting.
Decision `/recommend`, `/evaluate`, and `/propose` accept `timeoutMillis` from
1 to the configured maximum, 300,000 by default. Cooperative deadlines return `408`; disconnected requests cancel
active searches. A deadline or disconnect does not roll back committed updates;
inspect model state before retrying feedback.

Every checkpoint interval, and on shutdown, the server saves the state of each model's
statistics, bandits and learned optimizer that changed since the last checkpoint. A restored
model continues from that state up to floating-point rounding, with fresh randomness. Updates
after the last checkpoint are lost on a crash. For the default learner the saved state holds
the pending proposals with their decisions and context, the next proposal ID, the outcome
statistic and every observation, since it refits from them. Saved pending proposals can still
be observed or cancelled after a restart, and new proposals continue from the saved next ID. A
proposal issued after the last checkpoint is lost on a crash, and its ID can be issued again.
Linear learning saves only its regression posterior, an observation count and the outcome
statistic, so its state does not grow with feedback, and any proposal can be observed after a
restart. Exact real coordinates and contexts are
saved as their nearest `Double`. Closed proposals are not saved. The
only storage so far keeps everything in memory, so state is still lost on restart until a
durable backend lands. The server has no authentication
layer and binds to loopback by default. The earlier experimental `/v1/problems`,
`/v1/optimizers`, and `/v1/stats` collections are replaced by `/v1/models`.
